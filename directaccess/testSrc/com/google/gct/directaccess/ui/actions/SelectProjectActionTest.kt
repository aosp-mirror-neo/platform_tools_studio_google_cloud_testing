/*
 * Copyright (C) 2023 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.google.gct.directaccess.ui.actions

import com.android.adblib.testingutils.CoroutineTestUtils
import com.android.adblib.testingutils.CoroutineTestUtils.yieldUntil
import com.android.flags.junit.FlagRule
import com.android.sdklib.deviceprovisioner.DeviceError
import com.android.sdklib.deviceprovisioner.DeviceHandle
import com.android.sdklib.deviceprovisioner.DeviceProvisioner
import com.android.sdklib.deviceprovisioner.DeviceState
import com.android.sdklib.deviceprovisioner.DeviceTemplate
import com.android.sdklib.deviceprovisioner.DeviceType
import com.android.sdklib.deviceprovisioner.TemplateState
import com.android.testutils.waitForCondition
import com.android.tools.adtui.swing.HeadlessDialogRule
import com.android.tools.adtui.swing.createModalDialogAndInteractWithIt
import com.android.tools.adtui.swing.findAllDescendants
import com.android.tools.adtui.swing.popup.JBPopupRule
import com.android.tools.idea.adddevicedialog.FormFactors
import com.android.tools.idea.concurrency.createChildScope
import com.android.tools.idea.deviceprovisioner.DeviceProvisionerService
import com.android.tools.idea.flags.StudioFlags
import com.android.tools.idea.testing.disposable
import com.android.tools.idea.testing.flags.overrideForTest
import com.google.cloud.devicestreaming.v1.DeviceSession
import com.google.common.truth.Truth.assertThat
import com.google.gct.directaccess.CloudClientService
import com.google.gct.directaccess.CloudProjectEntry
import com.google.gct.directaccess.DirectAccessApplicationService
import com.google.gct.directaccess.DirectAccessCloudProjectManager
import com.google.gct.directaccess.DirectAccessDeprecationState
import com.google.gct.directaccess.DirectAccessOnboardingService
import com.google.gct.directaccess.DirectAccessPermissionStatus
import com.google.gct.directaccess.DirectAccessPersistentStateComponent
import com.google.gct.directaccess.DirectAccessService
import com.google.gct.directaccess.DirectAccessServiceSetup
import com.google.gct.directaccess.FULL_PERMISSIONS_SET
import com.google.gct.directaccess.RefreshableStateFlow
import com.google.gct.directaccess.SERVICES_USE
import com.google.gct.directaccess.TestUtils
import com.google.gct.directaccess.VIEWER_PERMISSIONS_SET
import com.google.gct.directaccess.provisioner.DeviceInfo
import com.google.gct.directaccess.provisioner.DeviceSelection
import com.google.gct.directaccess.provisioner.DirectAccessDeviceHandle
import com.google.gct.directaccess.provisioner.DirectAccessDeviceProvisionerPlugin
import com.google.gct.directaccess.provisioner.DirectAccessDeviceTemplate
import com.google.gct.directaccess.ui.DirectAccessProjectSelectorImpl
import com.google.gct.directaccess.ui.ERROR_FETCHING_CLOUD_PROJECTS
import com.google.gct.directaccess.ui.ERROR_FETCHING_FIREBASE_PROJECT
import com.google.gct.directaccess.ui.NO_PROJECTS_AVAILABLE
import com.google.gct.directaccess.ui.SelectProjectDialog
import com.google.gct.directaccess.ui.UsageProgressBar
import com.google.gct.login2.LoginFeature
import com.google.gct.login2.LoginUsersRule
import com.google.services.firebase.FirebaseLoginFeature
import com.google.services.firebase.FirebaseProjectClientRule
import com.google.services.firebase.directaccess.client.CloudClient
import com.google.services.firebase.directaccess.client.FakeDirectAccessReservationManager
import com.intellij.icons.AllIcons
import com.intellij.ide.HelpTooltip
import com.intellij.ide.ui.customization.CustomActionsSchema
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.testFramework.ProjectRule
import com.intellij.testFramework.RunsInEdt
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.replaceService
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.components.JBLabel
import icons.FirebaseIcons
import icons.StudioIcons
import io.grpc.Status
import io.grpc.StatusRuntimeException
import java.awt.event.MouseEvent
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.mockingDetails
import org.mockito.kotlin.whenever

private const val SELECT_PROJECT_ID = "SelectProjectAction"
private val TIMEOUT = 100.seconds

private fun waitForCondition(condition: () -> Boolean) = waitForCondition(TIMEOUT, condition)

private fun JBLabel.getHelpToolTipText(): String {
  if (!isVisible) return ""
  val tooltip = HelpTooltip.getTooltipFor(this) ?: return ""
  val tooltipPanel = tooltip.createTipPanel()
  val text = buildString { tooltipPanel.findAllDescendants<JLabel>().forEach { append(it.text) } }
  return text.replace(Regex("<[^>]*>"), "").replace("\n", "").replace(Regex(" +"), " ").trim()
}

class SelectProjectActionTest {
  private val apiDisabledProject = "apiDisabledProject"
  private val unsupportedTestProjectWithServiceUse = "unsupportedTestProjectWithServiceUse"
  private val unsupportedTestProjectWithoutServiceUse = "unsupportedTestProjectWithoutServiceUse"
  private val viewerTestProject = "viewerTestProject"
  private val unknownPermissionTestProject = "unknownPermissionTestProject"
  private val supportedProjectName = "supportedTestProject"
  private val noQuotaProjectName = "noQuotaTestProject"
  private val blazeProjectName = "blazeTestProject"
  private val createdProject = "createdProject"
  private val invalidProject = "invalidProject"

  private val projectRule = ProjectRule()
  private val popupRule = JBPopupRule()
  private val loginUsersRule = LoginUsersRule()
  private val firebaseProjectClientRule = FirebaseProjectClientRule()

  // Simulate the fake properties component using a map
  private val fakePropertiesComponent = mutableMapOf<Project, String>()
  @get:Rule
  val ruleChain =
    RuleChain.outerRule(projectRule)
      .around(HeadlessDialogRule())
      .around(popupRule)
      .around(loginUsersRule)
      .around(FlagRule(StudioFlags.SHOW_MARKETING_DIALOG, false))
      // Tests assert the Firebase branding unless they override this flag to test the Google Cloud branding.
      .around(FlagRule(StudioFlags.DIRECT_ACCESS_CLOUD_BRANDING, false))
      .around(firebaseProjectClientRule)!!

  private val scope = CoroutineScope(Dispatchers.IO)
  private val cloudProjectManagerFlow = MutableStateFlow<DirectAccessCloudProjectManager?>(null)
  private val permissionFlow =
    RefreshableStateFlow(scope, Long.MAX_VALUE) {
      when (cloudProjectManagerFlow.value?.cloudProject?.name) {
        unsupportedTestProjectWithServiceUse -> DirectAccessPermissionStatus.parseFrom(setOf(SERVICES_USE))
        unsupportedTestProjectWithoutServiceUse -> DirectAccessPermissionStatus.parseFrom(FULL_PERMISSIONS_SET - SERVICES_USE)
        supportedProjectName,
        noQuotaProjectName,
        blazeProjectName,
        createdProject -> DirectAccessPermissionStatus.parseFrom(FULL_PERMISSIONS_SET)
        viewerTestProject -> DirectAccessPermissionStatus.parseFrom(VIEWER_PERMISSIONS_SET)
        unknownPermissionTestProject -> DirectAccessPermissionStatus.parseFrom(FULL_PERMISSIONS_SET - VIEWER_PERMISSIONS_SET + SERVICES_USE)
        else -> DirectAccessPermissionStatus.parseFrom(emptySet())
      }
    }
  private var exceptionToThrow: StatusRuntimeException? = null

  private val preselectedDeviceInfo =
    DeviceInfo(
      id = "shiba",
      brand = "google",
      name = "Pixel 8",
      labId = "google",
      manufacturer = "Google",
      codename = "shiba",
      api = 34,
      type = DeviceType.HANDHELD,
      formFactor = FormFactors.PHONE,
      screenX = 1080,
      screenY = 2400,
      screenDensity = 420,
      deviceAvailabilityEstimateSeconds = 30,
      isDefault = true,
    )

  @Before
  fun setUp() {
    val mockDirectAccessServiceSetup = mock<DirectAccessServiceSetup>()
    Mockito.doReturn(TestUtils.deviceInfoListProvider()).whenever(mockDirectAccessServiceSetup).getAccessibleDeviceInfoList(null)
    whenever(mockDirectAccessServiceSetup.channel(any())).thenReturn(mock())
    ApplicationManager.getApplication()
      .replaceService(DirectAccessServiceSetup::class.java, mockDirectAccessServiceSetup, projectRule.disposable)
    val mockClientService = mock<CloudClientService>()
    val mockClient = mock<CloudClient>()
    doReturn(mockClient).whenever(mockClientService).client
    doReturn(true).whenever(mockClient).isDeviceStreamingServiceEnabled(any(), any())
    ApplicationManager.getApplication().replaceService(CloudClientService::class.java, mockClientService, projectRule.disposable)
  }

  @After
  fun tearDown() {
    scope.cancel()
  }

  @RunsInEdt
  @Test
  fun testSelectProjectAction() = CoroutineTestUtils.runBlockingWithTimeout {
    val devices = MutableStateFlow(listOf<DeviceHandle>())
    val mockProvisioner = mock<DeviceProvisioner>()
    val mockDeviceProvisionerService = mock<DeviceProvisionerService>()
    Mockito.doReturn(devices).whenever(mockProvisioner).devices
    Mockito.doReturn(MutableStateFlow(listOf<DeviceTemplate>())).whenever(mockProvisioner).templates
    Mockito.doReturn(mockProvisioner).whenever(mockDeviceProvisionerService).deviceProvisioner
    projectRule.project.replaceService(DeviceProvisionerService::class.java, mockDeviceProvisionerService, projectRule.disposable)

    val mockDirectAccessApplicationService = mock<DirectAccessApplicationService>()
    doAnswer {
        val cloudProjectName = (it.arguments[0] as? CloudProjectEntry?)?.name
        cloudProjectName?.let { name -> fakePropertiesComponent[projectRule.project] = name }
        if (cloudProjectName == null || cloudProjectName == invalidProject) {
          cloudProjectManagerFlow.value = null
          return@doAnswer null
        }
        cloudProjectManagerFlow.value =
          createCloudProjectManager(
            scope,
            cloudProjectName,
            cloudProjectName == supportedProjectName || cloudProjectName == noQuotaProjectName,
            cloudProjectName == noQuotaProjectName,
          )
        runBlocking { permissionFlow.refresh() }
        cloudProjectManagerFlow.value
      }
      .whenever(mockDirectAccessApplicationService)
      .getCloudProjectManager(anyOrNull())
    ApplicationManager.getApplication()
      .replaceService(DirectAccessApplicationService::class.java, mockDirectAccessApplicationService, projectRule.disposable)

    val mockDirectAccessService = mock<DirectAccessService>()
    Mockito.doReturn(cloudProjectManagerFlow).whenever(mockDirectAccessService).cloudProjectManager
    Mockito.doReturn(scope).whenever(mockDirectAccessService).scope
    Mockito.doReturn(MutableStateFlow(DirectAccessPermissionStatus.Full())).whenever(mockDirectAccessService).permissionFlow

    val selectedCloudProject = MutableStateFlow<String?>(null)
    Mockito.doAnswer {
        val cloudProjectName = it.arguments[0] as? String
        cloudProjectName?.let { name -> fakePropertiesComponent[projectRule.project] = name }
        assertThat(cloudProjectName).isEqualTo(cloudProjectManagerFlow.value?.cloudProject?.name)
        selectedCloudProject.value = cloudProjectName
        Unit
      }
      .whenever(mockDirectAccessService)
      .selectCloudProject(anyOrNull())

    projectRule.project.replaceService(DirectAccessService::class.java, mockDirectAccessService, projectRule.disposable)

    assertThat(CustomActionsSchema.getInstance().getCorrectedAction(SELECT_PROJECT_ID)).isInstanceOf(SelectProjectAction::class.java)

    // Check if DirectAccessProjectSelector2 chooses the preferred project.
    firebaseProjectClientRule.setupFirebaseClient(
      throwErrorOnExecute = false,
      returnMalformedJson = false,
      projectList = listOf(apiDisabledProject, supportedProjectName),
    )
    val testSelector = DirectAccessProjectSelectorImpl(projectRule.project, supportedProjectName, true, scope)
    testSelector.isReady.takeWhile { !it }.collect()
    assertThat(testSelector.selectedProject.value).isEqualTo(supportedProjectName)

    firebaseProjectClientRule.setupFirebaseClient(
      throwErrorOnExecute = false,
      returnMalformedJson = false,
      projectList =
        listOf(
          apiDisabledProject,
          unknownPermissionTestProject,
          unsupportedTestProjectWithoutServiceUse,
          viewerTestProject,
          unknownPermissionTestProject,
          supportedProjectName,
          noQuotaProjectName,
          invalidProject,
        ),
    )
    val selectProjectAction = SelectProjectAction()

    // Click the device selection button.
    val mouseEvent = MouseEvent(JPanel(), MouseEvent.MOUSE_CLICKED, 0, 0, 0, 0, 1, true, 0)
    val event =
      TestActionEvent.createTestEvent(
        selectProjectAction,
        {
          when (it) {
            CommonDataKeys.PROJECT.name -> projectRule.project
            else -> null
          }
        },
        mouseEvent,
      )

    withContext(Dispatchers.EDT) {
      createModalDialogAndInteractWithIt({ selectProjectAction.actionPerformed(event) }) {
        // Start select action before login.
        val dialog = it as SelectProjectDialog

        assertThat(dialog.isOKActionEnabled).isFalse()
        val button = dialog.rootPane.findAllDescendants<JButton>().first()
        button.doClick()

        waitForCondition { loginUsersRule.loginService.isLoggedIn() }
        waitForCondition { dialog.rootPane.findAllDescendants<ComboBox<String>>().iterator().hasNext() }
        val comboBox = dialog.rootPane.findAllDescendants<ComboBox<String>>().first()
        waitForCondition { comboBox.model.size > 1 }

        // Select a project that does not support direct access.
        exceptionToThrow = Status.PERMISSION_DENIED.withDescription("Not authorized for project").asRuntimeException()
        comboBox.model.selectedItem = unsupportedTestProjectWithServiceUse
        waitForCondition { cloudProjectManagerFlow.value?.cloudProject?.name == unsupportedTestProjectWithServiceUse }
        waitForCondition { !dialog.isOKActionEnabled }
        var firstIconWithError: JBLabel? = null
        waitForCondition {
          firstIconWithError = dialog.rootPane.findAllDescendants<JBLabel>().firstOrNull { label -> label.icon == StudioIcons.Common.ERROR }
          firstIconWithError != null
        }
        val label = firstIconWithError!!
        waitForCondition {
          label
            .getHelpToolTipText()
            .contains("You do not have access to Device Streaming in project $unsupportedTestProjectWithServiceUse.")
        }

        // Select a project with disabled Cloud Testing API
        exceptionToThrow =
          Status.PERMISSION_DENIED.withDescription(
              "Cloud Testing API has not been used in project $apiDisabledProject before or it is disabled."
            )
            .asRuntimeException()
        comboBox.model.selectedItem = apiDisabledProject
        waitForCondition { cloudProjectManagerFlow.value?.cloudProject?.name == apiDisabledProject }
        waitForCondition {
          label
            .getHelpToolTipText()
            .contains("Cloud Testing API is not enabled in your project $apiDisabledProject. Enable it by visiting Google Cloud console.")
        }
        waitForCondition { !dialog.isOKActionEnabled }

        // Select a project without service use permission
        exceptionToThrow =
          Status.PERMISSION_DENIED.withDescription(
              "Grant the caller the roles/serviceusage.serviceUsageConsumer role, or a custom role with the serviceusage.services.use permission"
            )
            .asRuntimeException()
        comboBox.model.selectedItem = unsupportedTestProjectWithoutServiceUse
        waitForCondition { cloudProjectManagerFlow.value?.cloudProject?.name == unsupportedTestProjectWithoutServiceUse }
        waitForCondition {
          label
            .getHelpToolTipText()
            .contains(
              "You do not have full access to Device Streaming in project $unsupportedTestProjectWithoutServiceUse. You are missing the following permissions:serviceusage.services.use"
            )
        }
        assertThat(HelpTooltip.getTooltipFor(label)?.link?.text).isEqualTo("Google Cloud console")
        waitForCondition { !dialog.isOKActionEnabled }
        dialog.doCancelAction()
      }

      createModalDialogAndInteractWithIt({ selectProjectAction.actionPerformed(event) }) { dialogWrapper ->
        val dialog = dialogWrapper as SelectProjectDialog
        waitForCondition { dialog.rootPane.findAllDescendants<ComboBox<String>>().iterator().hasNext() }
        val comboBox = dialog.rootPane.findAllDescendants<ComboBox<String>>().first()
        val errorLabel =
          dialog.rootPane.findAllDescendants<JBLabel>().first { label ->
            label.icon == StudioIcons.Common.ERROR || label.icon is AnimatedIcon
          }
        val planTooltipLabel = dialog.rootPane.findAllDescendants<JBLabel>().last { label -> label.icon == AllIcons.General.ContextHelp }
        val planLabel = dialog.rootPane.findAllDescendants<JBLabel>().first { label -> label.text?.startsWith("Plan:") == true }

        // Select a project with viewer permission
        exceptionToThrow = null
        comboBox.model.selectedItem = viewerTestProject
        waitForCondition { cloudProjectManagerFlow.value?.cloudProject?.name == viewerTestProject }
        waitForCondition {
          errorLabel
            .getHelpToolTipText()
            .contains(
              "You do not have full access to Device Streaming in project $viewerTestProject. You are missing the following permissions:" +
                permissionFlow.value.missingPermissions.joinToString("")
            )
        }
        assertThat(HelpTooltip.getTooltipFor(errorLabel)?.link?.text).isEqualTo("Google Cloud console")
        assertThat(errorLabel.icon).isEqualTo(StudioIcons.Common.ERROR)
        waitForCondition { !dialog.isOKActionEnabled }

        // Select a project with a mix of permission
        comboBox.model.selectedItem = unknownPermissionTestProject
        waitForCondition { cloudProjectManagerFlow.value?.cloudProject?.name == unknownPermissionTestProject }
        waitForCondition {
          errorLabel
            .getHelpToolTipText()
            .contains(
              "You do not have full access to Device Streaming in project $unknownPermissionTestProject. You are missing the following permissions:" +
                permissionFlow.value.missingPermissions.joinToString("")
            )
        }
        assertThat(HelpTooltip.getTooltipFor(errorLabel)?.link?.text).isEqualTo("Google Cloud console")
        waitForCondition { !dialog.isOKActionEnabled }

        val sparkUsedMinutesLabel =
          dialog.rootPane.findAllDescendants<JBLabel>().first { usedLabel -> usedLabel.text?.endsWith(" mins used") == true }

        val remainingMinutesLabel =
          dialog.rootPane.findAllDescendants<JBLabel>().first { usedLabel -> usedLabel.text?.endsWith("mins remaining") == true }

        val blazeUsedMinutesUnitLabel = dialog.rootPane.findAllDescendants<JBLabel>().first { usedLabel -> usedLabel.text == "mins used" }
        assertThat(blazeUsedMinutesUnitLabel).isNotNull()
        val blazeUsedMinutesLabel = blazeUsedMinutesUnitLabel.parent.components[0] as JBLabel
        val blazePricingInfoLabel = blazeUsedMinutesUnitLabel.parent.components[2] as JBLabel

        val usageProgressBar = dialog.rootPane.findAllDescendants<UsageProgressBar>().first()

        val instructionLabel = dialog.rootPane.findAllDescendants<JBLabel>().first { usedLabel -> usedLabel.text == "Click " }
        val instructionsPanel = instructionLabel.parent
        val instructionLabelWithIcon = instructionsPanel.components[1] as JBLabel
        assertThat(instructionLabelWithIcon.icon).isEqualTo(StudioIcons.Common.ADD)
        assertThat(instructionLabelWithIcon.text).isEqualTo("dropdown in device manager to add new devices.")

        assertThat(usageProgressBar.percentage.value).isNull()
        assertThat(sparkUsedMinutesLabel.text).isEqualTo("-- mins used")
        assertThat(remainingMinutesLabel.text).isEqualTo("-- mins remaining")
        assertThat(fakePropertiesComponent[projectRule.project]).isEqualTo(unknownPermissionTestProject)

        comboBox.model.selectedItem = ERROR_FETCHING_FIREBASE_PROJECT
        assertThat(fakePropertiesComponent[projectRule.project]).isNotEqualTo(ERROR_FETCHING_FIREBASE_PROJECT)
        assertThat(fakePropertiesComponent[projectRule.project]).isEqualTo(unknownPermissionTestProject)
        waitForCondition { !dialog.isOKActionEnabled }

        comboBox.model.selectedItem = ERROR_FETCHING_CLOUD_PROJECTS
        assertThat(fakePropertiesComponent[projectRule.project]).isNotEqualTo(ERROR_FETCHING_CLOUD_PROJECTS)
        assertThat(fakePropertiesComponent[projectRule.project]).isEqualTo(unknownPermissionTestProject)
        waitForCondition { !dialog.isOKActionEnabled }

        comboBox.model.selectedItem = NO_PROJECTS_AVAILABLE
        waitForCondition { !errorLabel.isVisible }
        assertThat(fakePropertiesComponent[projectRule.project]).isEqualTo(unknownPermissionTestProject)
        waitForCondition { !dialog.isOKActionEnabled }

        // Select an invalid project that fails to fetch permissions.
        comboBox.model.selectedItem = invalidProject
        waitForCondition { errorLabel.getHelpToolTipText().contains("Unable to retrieve permission") }
        waitForCondition { !dialog.isOKActionEnabled }

        // Select a blaze project that supports direct access.
        comboBox.model.selectedItem = blazeProjectName
        waitForCondition { cloudProjectManagerFlow.value?.cloudProject?.name == blazeProjectName }
        waitForCondition { dialog.isOKActionEnabled }
        waitForCondition { planLabel.text == "Blaze Plan" }
        waitForCondition { planTooltipLabel.getHelpToolTipText().contains("Blaze plans allow extended usage and is billed monthly.") }

        // Select error fetching projects after a valid project to verify OK action gets disabled.
        comboBox.model.selectedItem = ERROR_FETCHING_FIREBASE_PROJECT
        waitForCondition { !dialog.isOKActionEnabled }

        comboBox.model.selectedItem = ERROR_FETCHING_CLOUD_PROJECTS
        waitForCondition { !dialog.isOKActionEnabled }

        // Select a spark project that supports direct access.
        comboBox.model.selectedItem = supportedProjectName
        waitForCondition { cloudProjectManagerFlow.value?.cloudProject?.name == supportedProjectName }
        waitForCondition { planLabel.text == "Spark Plan" }
        waitForCondition { planTooltipLabel.getHelpToolTipText().contains("Spark plans provide limited usage at no cost.") }
        assertThat(fakePropertiesComponent[projectRule.project]).isEqualTo(supportedProjectName)
        waitForCondition { errorLabel.getHelpToolTipText().isEmpty() }
        waitForCondition { sparkUsedMinutesLabel.text == "60 mins used" }
        waitForCondition { remainingMinutesLabel.text == "less than 15 mins remaining" }
        assertThat(usageProgressBar.percentage.value).isEqualTo(60.0 / 70)

        // Select a spark project that's out of quota
        comboBox.model.selectedItem = noQuotaProjectName
        waitForCondition { cloudProjectManagerFlow.value?.cloudProject?.name == noQuotaProjectName }
        waitForCondition { sparkUsedMinutesLabel.text == "70 mins used" }
        waitForCondition { remainingMinutesLabel.text == "0 mins remaining" }
        assertThat(usageProgressBar.percentage.value).isEqualTo(1.0)

        // Select a blaze project that supports direct access with monthly quota.
        comboBox.model.selectedItem = blazeProjectName
        waitForCondition { cloudProjectManagerFlow.value?.cloudProject?.name == blazeProjectName }
        waitForCondition { planLabel.text == "Blaze Plan" }
        waitForCondition { planTooltipLabel.getHelpToolTipText().contains("Blaze plans allow extended usage and is billed monthly.") }
        waitForCondition { blazeUsedMinutesLabel.text == "60" }
        waitForCondition { blazePricingInfoLabel.text == "Blaze Plan may incur charges" }

        // Select a spark project that supports direct access with monthly quota.
        comboBox.model.selectedItem = supportedProjectName
        waitForCondition { cloudProjectManagerFlow.value?.cloudProject?.name == supportedProjectName }
        assertThat(errorLabel.getHelpToolTipText()).isEmpty()
        waitForCondition { planLabel.text == "Spark Plan" }
        waitForCondition {
          planTooltipLabel
            .getHelpToolTipText()
            .contains(
              "Spark plans provide limited usage at no cost. " +
                "Switch to a Blaze plan with monthly billing to keep using the service after Spark minutes run out."
            )
        }
        assertThat(fakePropertiesComponent[projectRule.project]).isEqualTo(supportedProjectName)
        waitForCondition { !errorLabel.isVisible }

        waitForCondition { sparkUsedMinutesLabel.text == "60 mins used" }
        waitForCondition { remainingMinutesLabel.text == "less than 15 mins remaining" }
        assertThat(usageProgressBar.percentage.value).isEqualTo(60.0 / 70)
        dialog.clickDefaultButton()
      }
    }

    // Cancel selection
    yieldUntil { selectedCloudProject.value == supportedProjectName }
    withContext(Dispatchers.EDT) {
      createModalDialogAndInteractWithIt({ selectProjectAction.actionPerformed(event) }) { dialog ->
        val selector = dialog.rootPane.findAllDescendants<ComboBox<String>>().first()
        waitForCondition { selector.model.selectedItem == NO_PROJECTS_AVAILABLE }
        selector.model.selectedItem = blazeProjectName
        waitForCondition { cloudProjectManagerFlow.value?.cloudProject?.name == blazeProjectName }
        dialog.doCancelAction()
      }
    }
    assertThat(selectedCloudProject.value).isEqualTo(supportedProjectName)

    // Start a device and the selector will be disabled with connecting state.
    val mockConnectingDeviceHandle = mock<DirectAccessDeviceHandle>()
    val mockState = mock<DeviceState.Disconnected>()
    Mockito.doReturn(true).whenever(mockState).isTransitioning
    Mockito.doReturn(mockState).whenever(mockConnectingDeviceHandle).state
    devices.value = listOf(mockConnectingDeviceHandle)

    // Start a device and the selector will be disabled with connected state.
    val mockDeviceHandle = mock<DirectAccessDeviceHandle>()
    Mockito.doReturn(mock<DeviceState.Connected>()).whenever(mockDeviceHandle).state
    devices.value = listOf(mockDeviceHandle)

    withContext(Dispatchers.EDT) {
      createModalDialogAndInteractWithIt({ selectProjectAction.actionPerformed(event) }) { dialog ->
        val selector = dialog.rootPane.findAllDescendants<ComboBox<String>>().first()
        assertThat(selector.isEnabled).isFalse()
        assertThat(selector.toolTipText).isEqualTo("Return all devices to change projects")
        dialog.clickDefaultButton()
      }
    }

    selectProjectAction.update(event)
    assertThat(event.presentation.icon).isEqualTo(FirebaseIcons.ACTION_ICON)

    // Do not trigger project creation when closing the dialog.
    var invocationCountBeforeClosing = 0
    val invocationCount: () -> Int = {
      mockingDetails(mockDirectAccessApplicationService).invocations.count { it.method.name == "getCloudProjectManager" }
    }
    withContext(Dispatchers.EDT) {
      createModalDialogAndInteractWithIt({ selectProjectAction.actionPerformed(event) }) { dialog ->
        invocationCountBeforeClosing = invocationCount()
        dialog.clickDefaultButton()
      }
    }
    assertThat(invocationCountBeforeClosing).isEqualTo(invocationCount())
  }

  @RunsInEdt
  @Test
  fun testProjectCreation() = CoroutineTestUtils.runBlockingWithTimeout {
    // Make sure the [DirectAccessOnboardingService] is initialized after login service
    // replacement.
    ApplicationManager.getApplication()
      .replaceService(DirectAccessOnboardingService::class.java, DirectAccessOnboardingService(scope), projectRule.disposable)

    val mockDirectAccessServiceSetup = mock<DirectAccessServiceSetup>()
    whenever(mockDirectAccessServiceSetup.channel(any())).thenReturn(mock())
    Mockito.doReturn(TestUtils.deviceInfoListProvider() + preselectedDeviceInfo)
      .whenever(mockDirectAccessServiceSetup)
      .getAccessibleDeviceInfoList(null)
    ApplicationManager.getApplication()
      .replaceService(DirectAccessServiceSetup::class.java, mockDirectAccessServiceSetup, projectRule.disposable)
    val devices = MutableStateFlow(listOf<DeviceHandle>())
    val mockProvisioner = mock<DeviceProvisioner>()
    val mockDeviceProvisionerService = mock<DeviceProvisionerService>()
    Mockito.doReturn(devices).whenever(mockProvisioner).devices
    Mockito.doReturn(MutableStateFlow(listOf<DeviceTemplate>())).whenever(mockProvisioner).templates
    Mockito.doReturn(mockProvisioner).whenever(mockDeviceProvisionerService).deviceProvisioner
    projectRule.project.replaceService(DeviceProvisionerService::class.java, mockDeviceProvisionerService, projectRule.disposable)

    val mockDirectAccessService = mock<DirectAccessService>()
    Mockito.doReturn(cloudProjectManagerFlow).whenever(mockDirectAccessService).cloudProjectManager
    Mockito.doReturn(scope).whenever(mockDirectAccessService).scope
    Mockito.doReturn(MutableStateFlow(DirectAccessPermissionStatus.Full())).whenever(mockDirectAccessService).permissionFlow
    val mockDeviceSelectionListFlow = MutableStateFlow(listOf<DeviceSelection>())
    doAnswer {
        mockDeviceSelectionListFlow.update {
          it.map { selection -> selection.copy(isSelected = selection.isSelected || selection.deviceInfo.isDefault) }
        }
      }
      .whenever(mockDirectAccessService)
      .maybeApplyDefaultDevices()
    Mockito.doReturn(mockDeviceSelectionListFlow).whenever(mockDirectAccessService).deviceSelectionListFlow
    Mockito.doAnswer {
        val cloudProjectName = it.arguments[0] as? String
        cloudProjectName?.let { name -> fakePropertiesComponent[projectRule.project] = name }
        cloudProjectManagerFlow.value = createCloudProjectManager(scope, cloudProjectName, isAuthorized = true, outOfQuota = false)
        runBlocking { permissionFlow.refresh() }
        Unit
      }
      .whenever(mockDirectAccessService)
      .selectCloudProject(any())

    projectRule.project.replaceService(DirectAccessService::class.java, mockDirectAccessService, projectRule.disposable)

    assertThat(CustomActionsSchema.getInstance().getCorrectedAction(SELECT_PROJECT_ID)).isInstanceOf(SelectProjectAction::class.java)

    firebaseProjectClientRule.setupFirebaseClient(throwErrorOnExecute = false, returnMalformedJson = false, projectList = listOf())
    val selectDeviceAction = SelectProjectAction()

    // Click the device selection button.
    val mouseEvent = MouseEvent(JPanel(), MouseEvent.MOUSE_CLICKED, 0, 0, 0, 0, 1, true, 0)
    val event =
      TestActionEvent.createTestEvent(
        selectDeviceAction,
        {
          when (it) {
            CommonDataKeys.PROJECT.name -> projectRule.project
            else -> null
          }
        },
        mouseEvent,
      )

    loginUsersRule.setActiveUser("test@google.com")
    (service<DirectAccessOnboardingService>().taskFlow as MutableStateFlow<DirectAccessOnboardingService.Task?>).update {
      DirectAccessOnboardingService.Task(
        CloudProjectEntry("test@google.com", createdProject),
        DirectAccessOnboardingService.State.STARTED,
      )
    }

    val plugin = DirectAccessDeviceProvisionerPlugin(scope.createChildScope(true), projectRule.project)
    yieldUntil { mockDeviceSelectionListFlow.value.count { it.isSelected } > 0 }
    assertThat(mockDeviceSelectionListFlow.value.filter { it.isSelected }.map { it.deviceInfo.key }).isEqualTo(listOf("shiba/34"))

    // Verify the created template before cloud project gets ready.
    yieldUntil { plugin.templates.value.size == 1 }
    val template = plugin.templates.value.first()
    yieldUntil { template.state.error?.severity == DeviceError.Severity.INFO }
    assertThat(template.state.error?.message).isEqualTo("Ready in a few minutes")
    selectDeviceAction.update(event)
    assertThat(event.presentation.icon).isEqualTo(FirebaseIcons.ACTION_ICON)
    yieldUntil {
      template.activationAction.presentation.value.detail == "Android Device Streaming is setting up and will be ready in a few minutes."
    }
    withContext(Dispatchers.EDT) {
      createModalDialogAndInteractWithIt({ selectDeviceAction.actionPerformed(event) }) {
        // Start select action before login.
        val dialog = it as SelectProjectDialog
        var projectCreatedLabel: JBLabel? = null

        waitForCondition {
          projectCreatedLabel =
            dialog.rootPane.findAllDescendants<JBLabel>().firstOrNull { label -> label.text?.startsWith("Creating project") == true }
          projectCreatedLabel != null
        }
        assertThat(projectCreatedLabel!!.text).isEqualTo("Creating project $createdProject")

        // Set up the created project.
        firebaseProjectClientRule.setupFirebaseClient(
          throwErrorOnExecute = false,
          returnMalformedJson = false,
          projectList = listOf(createdProject),
        )
        (service<DirectAccessOnboardingService>().taskFlow as MutableStateFlow<DirectAccessOnboardingService.Task?>).update { task ->
          task?.copy(state = DirectAccessOnboardingService.State.API_ENABLED)
        }

        // The created project should be selected.
        waitForCondition { cloudProjectManagerFlow.value?.cloudProject?.name == createdProject }
        waitForCondition { dialog.rootPane.findAllDescendants<ComboBox<String>>().iterator().hasNext() }
        val comboBox = dialog.rootPane.findAllDescendants<ComboBox<String>>().first()
        waitForCondition { comboBox.model.selectedItem == createdProject }
        dialog.clickDefaultButton()
      }
    }

    // Verify the created template after cloud project gets ready.
    yieldUntil { template.state.error?.severity == null }
    yieldUntil { template.activationAction.presentation.value.detail == null }
  }

  @RunsInEdt
  @Test
  fun testLoginPanel() = CoroutineTestUtils.runBlockingWithTimeout {
    val selectDeviceAction = SelectProjectAction()
    projectRule.project.service<DirectAccessPersistentStateComponent>().state.selectedCloudProject = supportedProjectName

    firebaseProjectClientRule.setupFirebaseClient(
      throwErrorOnExecute = false,
      returnMalformedJson = false,
      projectList = listOf(apiDisabledProject, supportedProjectName),
    )

    // Click the device selection button.
    val mouseEvent = MouseEvent(JPanel(), MouseEvent.MOUSE_CLICKED, 0, 0, 0, 0, 1, true, 0)
    val event =
      TestActionEvent.createTestEvent(
        selectDeviceAction,
        {
          when (it) {
            CommonDataKeys.PROJECT.name -> projectRule.project
            else -> null
          }
        },
        mouseEvent,
      )

    withContext(Dispatchers.EDT) {
      createModalDialogAndInteractWithIt({ selectDeviceAction.actionPerformed(event) }) {
        val dialog = it as SelectProjectDialog
        val action = dialog.rootPane.findAllDescendants<JButton>().first()
        assertThat(action.text).isEqualTo("Login and enable Device Streaming")
        action.doClick()

        waitForCondition { LoginFeature.feature<FirebaseLoginFeature>().isLoggedIn() }

        waitForCondition {
          val comboBox = dialog.rootPane.findAllDescendants<ComboBox<String>>().firstOrNull()
          comboBox?.model?.selectedItem == supportedProjectName
        }
      }
    }

    projectRule.project.service<DirectAccessPersistentStateComponent>().state.selectedCloudProject = null
  }

  @RunsInEdt
  @Test
  fun testLoginPanel_authorize() = CoroutineTestUtils.runBlockingWithTimeout {
    // Log in as a user without the firebase feature
    loginUsersRule.setActiveUser("test@google.com", features = setOf())
    val selectDeviceAction = SelectProjectAction()
    projectRule.project.service<DirectAccessPersistentStateComponent>().state.selectedCloudProject = supportedProjectName

    firebaseProjectClientRule.setupFirebaseClient(
      throwErrorOnExecute = false,
      returnMalformedJson = false,
      projectList = listOf(apiDisabledProject, supportedProjectName),
    )

    // Click the device selection button.
    val mouseEvent = MouseEvent(JPanel(), MouseEvent.MOUSE_CLICKED, 0, 0, 0, 0, 1, true, 0)
    val event =
      TestActionEvent.createTestEvent(
        selectDeviceAction,
        {
          when (it) {
            CommonDataKeys.PROJECT.name -> projectRule.project
            else -> null
          }
        },
        mouseEvent,
      )

    withContext(Dispatchers.EDT) {
      createModalDialogAndInteractWithIt({ selectDeviceAction.actionPerformed(event) }) {
        val dialog = it as SelectProjectDialog
        val action = dialog.rootPane.findAllDescendants<JButton>().first()
        assertThat(action.text).isEqualTo("Authorize Device Streaming")
        action.doClick()

        waitForCondition { LoginFeature.feature<FirebaseLoginFeature>().isLoggedIn() }

        waitForCondition {
          val comboBox = dialog.rootPane.findAllDescendants<ComboBox<String>>().firstOrNull()
          comboBox?.model?.selectedItem == supportedProjectName
        }
      }
    }

    projectRule.project.service<DirectAccessPersistentStateComponent>().state.selectedCloudProject = null
  }

  @RunsInEdt
  @Test
  fun testDialogHeightFitsProjectSelectionPanelWhenBrandingIsUpdated() = CoroutineTestUtils.runBlockingWithTimeout {
    StudioFlags.DIRECT_ACCESS_CLOUD_BRANDING.overrideForTest(true, projectRule.disposable)
    // Log in up front so that the dialog opens on the project selection panel.
    loginUsersRule.setActiveUser("test@google.com")
    val selectDeviceAction = SelectProjectAction()
    firebaseProjectClientRule.setupFirebaseClient(
      throwErrorOnExecute = false,
      returnMalformedJson = false,
      projectList = listOf(supportedProjectName),
    )

    val event =
      TestActionEvent.createTestEvent(
        selectDeviceAction,
        {
          when (it) {
            CommonDataKeys.PROJECT.name -> projectRule.project
            else -> null
          }
        },
        MouseEvent(JPanel(), MouseEvent.MOUSE_CLICKED, 0, 0, 0, 0, 1, true, 0),
      )

    withContext(Dispatchers.EDT) {
      createModalDialogAndInteractWithIt({ selectDeviceAction.actionPerformed(event) }) { dialog ->
        val cardPanel =
          dialog.rootPane.findAllDescendants<JPanel> { it.getClientProperty(DialogWrapper.DIALOG_CONTENT_PANEL_PROPERTY) == true }.first()
        val (visibleCards, hiddenCards) = cardPanel.components.partition { it.isVisible }
        val projectSelectionPanel = visibleCards.single()
        val loginPanel = hiddenCards.single()
        assertThat(projectSelectionPanel.findAllDescendants<ComboBox<String>>().toList()).hasSize(1)
        // Without the plan information, the project selection panel is shorter than the login panel. The dialog should be sized to
        // the visible panel rather than the tallest one, which would otherwise leave empty space below the project selection panel.
        assertThat(loginPanel.preferredSize.height).isGreaterThan(projectSelectionPanel.preferredSize.height)
        assertThat(cardPanel.preferredSize.height).isEqualTo(projectSelectionPanel.preferredSize.height)
        assertThat(cardPanel.minimumSize.height).isEqualTo(projectSelectionPanel.minimumSize.height)
        dialog.doCancelAction()
      }
    }
  }

  @RunsInEdt
  @Test
  fun testCoroutinesAreCancelledWhenDialogIsClosed() = CoroutineTestUtils.runBlockingWithTimeout {
    // Log in up front so that the dialog opens on the project selection panel, which starts coroutines for the project selector.
    loginUsersRule.setActiveUser("test@google.com")
    val selectDeviceAction = SelectProjectAction()
    firebaseProjectClientRule.setupFirebaseClient(
      throwErrorOnExecute = false,
      returnMalformedJson = false,
      projectList = listOf(supportedProjectName),
    )

    val event =
      TestActionEvent.createTestEvent(
        selectDeviceAction,
        {
          when (it) {
            CommonDataKeys.PROJECT.name -> projectRule.project
            else -> null
          }
        },
        MouseEvent(JPanel(), MouseEvent.MOUSE_CLICKED, 0, 0, 0, 0, 1, true, 0),
      )

    lateinit var dialog: SelectProjectDialog
    withContext(Dispatchers.EDT) {
      createModalDialogAndInteractWithIt({ selectDeviceAction.actionPerformed(event) }) {
        dialog = it as SelectProjectDialog
        assertThat(dialog.scope.isActive).isTrue()
        dialog.doCancelAction()
      }
    }

    // The coroutines must not outlive the dialog, as its scope is a child of the long-lived DirectAccessService scope.
    assertThat(dialog.scope.isActive).isFalse()
  }

  @RunsInEdt
  @Test
  fun testOkActionRunsModalTaskSynchronouslyBeforeDialogIsDisposed() = CoroutineTestUtils.runBlockingWithTimeout {
    loginUsersRule.setActiveUser("test@google.com")
    val selectDeviceAction = SelectProjectAction()
    firebaseProjectClientRule.setupFirebaseClient(
      throwErrorOnExecute = false,
      returnMalformedJson = false,
      projectList = listOf(supportedProjectName),
    )

    val mockDirectAccessService = mock<DirectAccessService>()
    val selectedCloudProject = MutableStateFlow<String?>(null)
    whenever(mockDirectAccessService.cloudProjectManager).thenReturn(MutableStateFlow(null))
    whenever(mockDirectAccessService.scope).thenReturn(scope)
    whenever(mockDirectAccessService.permissionFlow).thenReturn(MutableStateFlow(DirectAccessPermissionStatus.Full()))
    whenever(mockDirectAccessService.selectCloudProject(anyOrNull())).thenAnswer {
      selectedCloudProject.value = it.arguments[0] as? String
      Unit
    }
    projectRule.project.replaceService(DirectAccessService::class.java, mockDirectAccessService, projectRule.disposable)

    val event =
      TestActionEvent.createTestEvent(
        selectDeviceAction,
        {
          when (it) {
            CommonDataKeys.PROJECT.name -> projectRule.project
            else -> null
          }
        },
        MouseEvent(JPanel(), MouseEvent.MOUSE_CLICKED, 0, 0, 0, 0, 1, true, 0),
      )

    lateinit var dialog: SelectProjectDialog
    withContext(Dispatchers.EDT) {
      createModalDialogAndInteractWithIt({ selectDeviceAction.actionPerformed(event) }) {
        dialog = it as SelectProjectDialog
        waitForCondition { dialog.rootPane.findAllDescendants<ComboBox<String>>().iterator().hasNext() }
        val comboBox = dialog.rootPane.findAllDescendants<ComboBox<String>>().first()
        waitForCondition { comboBox.model.selectedItem == supportedProjectName }
        dialog.performOKAction()
      }
    }

    assertThat(selectedCloudProject.value).isEqualTo(supportedProjectName)
    assertThat(dialog.scope.isActive).isFalse()
  }

  @Test
  fun testIconWhenCloudProjectManagerNull() = CoroutineTestUtils.runBlockingWithTimeout {
    val selectDeviceAction = SelectProjectAction()
    val event = TestActionEvent.createTestEvent {
      when (it) {
        CommonDataKeys.PROJECT.name -> projectRule.project
        else -> null
      }
    }
    selectDeviceAction.update(event)
    assertThat(event.presentation.icon).isEqualTo(FirebaseIcons.ACTION_ICON)
  }

  @Test
  fun testActionNotVisibleWhenProjectIsNull() = CoroutineTestUtils.runBlockingWithTimeout {
    val selectDeviceAction = SelectProjectAction()
    val event = TestActionEvent.createTestEvent { null }
    selectDeviceAction.update(event)
    assertThat(event.presentation.isEnabled).isFalse()
    assertThat(event.presentation.isVisible).isFalse()
  }

  @Test
  fun testActionNotVisibleWhenProjectIsDefault() = CoroutineTestUtils.runBlockingWithTimeout {
    val defaultProject = mock<Project>()
    doReturn(true).whenever(defaultProject).isDefault
    val selectDeviceAction = SelectProjectAction()
    val event = TestActionEvent.createTestEvent {
      when (it) {
        CommonDataKeys.PROJECT.name -> defaultProject
        else -> null
      }
    }
    selectDeviceAction.update(event)
    assertThat(event.presentation.isEnabled).isFalse()
    assertThat(event.presentation.isVisible).isFalse()
  }

  @Test(expected = IllegalArgumentException::class)
  fun testActionPerformedThrowsExceptionWhenProjectIsNull() = CoroutineTestUtils.runBlockingWithTimeout {
    val selectDeviceAction = SelectProjectAction()
    val event = TestActionEvent.createTestEvent { null }
    selectDeviceAction.update(event)
    selectDeviceAction.actionPerformed(event)
  }

  @Test
  fun testDescription() = CoroutineTestUtils.runBlockingWithTimeout {
    val selectDeviceAction = SelectProjectAction()
    val event = TestActionEvent.createTestEvent {
      when (it) {
        CommonDataKeys.PROJECT.name -> projectRule.project
        else -> null
      }
    }
    selectDeviceAction.update(event)
    assertThat(event.presentation.description).isEqualTo("Open the Device Streaming dialog to select Firebase project and devices")
  }

  @Test
  fun testDescriptionWhenBrandingIsUpdated() = CoroutineTestUtils.runBlockingWithTimeout {
    StudioFlags.DIRECT_ACCESS_CLOUD_BRANDING.overrideForTest(true, projectRule.disposable)
    val selectDeviceAction = SelectProjectAction()
    val event = TestActionEvent.createTestEvent {
      when (it) {
        CommonDataKeys.PROJECT.name -> projectRule.project
        else -> null
      }
    }
    selectDeviceAction.update(event)
    assertThat(event.presentation.description).isEqualTo("Open the Device Streaming dialog to select Google Cloud project and devices")
  }

  @Test
  fun testIconWhenTemplateHasWarningError() = CoroutineTestUtils.runBlockingWithTimeout {
    val mockTemplate = mock<DirectAccessDeviceTemplate>()
    val templateState =
      TemplateState(
        error =
          object : DeviceError {
            override val severity = DeviceError.Severity.WARNING
            override val message = "less than 15 minutes"
          }
      )
    whenever(mockTemplate.stateFlow).thenReturn(MutableStateFlow(templateState))
    val deviceInfo = mock<DeviceInfo>()
    whenever(deviceInfo.key).thenReturn("shiba/34")
    whenever(mockTemplate.deviceInfo).thenReturn(deviceInfo)

    val mockProvisioner = mock<DeviceProvisioner>()
    whenever(mockProvisioner.templates).thenReturn(MutableStateFlow(listOf(mockTemplate)))
    val mockDeviceProvisionerService = mock<DeviceProvisionerService>()
    whenever(mockDeviceProvisionerService.deviceProvisioner).thenReturn(mockProvisioner)
    projectRule.project.replaceService(DeviceProvisionerService::class.java, mockDeviceProvisionerService, projectRule.disposable)

    val mockCloudProjectManager = mock<DirectAccessCloudProjectManager>()
    val accessibleDeviceInfoListFlow = RefreshableStateFlow(scope, Long.MAX_VALUE) { listOf(deviceInfo) }
    whenever(mockCloudProjectManager.accessibleDeviceInfoListFlow).thenReturn(accessibleDeviceInfoListFlow)

    val mockDirectAccessService = mock<DirectAccessService>()
    whenever(mockDirectAccessService.cloudProjectManager).thenReturn(MutableStateFlow(mockCloudProjectManager))
    whenever(mockDirectAccessService.permissionFlow).thenReturn(MutableStateFlow(DirectAccessPermissionStatus.Full()))
    projectRule.project.replaceService(DirectAccessService::class.java, mockDirectAccessService, projectRule.disposable)

    val selectDeviceAction = SelectProjectAction()
    val event = TestActionEvent.createTestEvent {
      when (it) {
        CommonDataKeys.PROJECT.name -> projectRule.project
        else -> null
      }
    }

    selectDeviceAction.update(event)
    assertThat(event.presentation.icon).isEqualTo(FirebaseIcons.ACTION_ICON)
  }

  @Test
  fun testIconWhenTemplateHasCriticalError() = CoroutineTestUtils.runBlockingWithTimeout {
    val mockTemplate = mock<DirectAccessDeviceTemplate>()
    val templateState =
      TemplateState(
        error =
          object : DeviceError {
            override val severity = DeviceError.Severity.ERROR
            override val message = "Critical failure"
          }
      )
    whenever(mockTemplate.stateFlow).thenReturn(MutableStateFlow(templateState))
    val deviceInfo = mock<DeviceInfo>()
    whenever(deviceInfo.key).thenReturn("shiba/34")
    whenever(mockTemplate.deviceInfo).thenReturn(deviceInfo)

    val mockProvisioner = mock<DeviceProvisioner>()
    whenever(mockProvisioner.templates).thenReturn(MutableStateFlow(listOf(mockTemplate)))
    val mockDeviceProvisionerService = mock<DeviceProvisionerService>()
    whenever(mockDeviceProvisionerService.deviceProvisioner).thenReturn(mockProvisioner)
    projectRule.project.replaceService(DeviceProvisionerService::class.java, mockDeviceProvisionerService, projectRule.disposable)

    val mockCloudProjectManager = mock<DirectAccessCloudProjectManager>()
    val accessibleDeviceInfoListFlow = RefreshableStateFlow(scope, Long.MAX_VALUE) { listOf(deviceInfo) }
    whenever(mockCloudProjectManager.accessibleDeviceInfoListFlow).thenReturn(accessibleDeviceInfoListFlow)

    val mockDirectAccessService = mock<DirectAccessService>()
    whenever(mockDirectAccessService.cloudProjectManager).thenReturn(MutableStateFlow(mockCloudProjectManager))
    whenever(mockDirectAccessService.permissionFlow).thenReturn(MutableStateFlow(DirectAccessPermissionStatus.Full()))
    projectRule.project.replaceService(DirectAccessService::class.java, mockDirectAccessService, projectRule.disposable)

    val selectDeviceAction = SelectProjectAction()
    val event = TestActionEvent.createTestEvent {
      when (it) {
        CommonDataKeys.PROJECT.name -> projectRule.project
        else -> null
      }
    }

    selectDeviceAction.update(event)
    assertThat(event.presentation.icon).isEqualTo(firebaseIconWithErrors)
  }

  @Test
  fun testIconWhenBrandingIsUpdated() = CoroutineTestUtils.runBlockingWithTimeout {
    StudioFlags.DIRECT_ACCESS_CLOUD_BRANDING.overrideForTest(true, projectRule.disposable)
    val selectDeviceAction = SelectProjectAction()
    val event = TestActionEvent.createTestEvent {
      when (it) {
        CommonDataKeys.PROJECT.name -> projectRule.project
        else -> null
      }
    }
    selectDeviceAction.update(event)
    assertThat(event.presentation.icon).isEqualTo(StudioIcons.DeviceExplorer.DEVICE_LAB_SETTINGS)
    assertThat(event.presentation.description).isEqualTo("Open the Device Streaming dialog to select Google Cloud project and devices")
  }

  @Test
  fun testErrorIconWhenBrandingIsUpdated() = CoroutineTestUtils.runBlockingWithTimeout {
    StudioFlags.DIRECT_ACCESS_CLOUD_BRANDING.overrideForTest(true, projectRule.disposable)
    val mockTemplate = mock<DirectAccessDeviceTemplate>()
    val templateState =
      TemplateState(
        error =
          object : DeviceError {
            override val severity = DeviceError.Severity.ERROR
            override val message = "Critical failure"
          }
      )
    whenever(mockTemplate.stateFlow).thenReturn(MutableStateFlow(templateState))
    val deviceInfo = mock<DeviceInfo>()
    whenever(deviceInfo.key).thenReturn("shiba/34")
    whenever(mockTemplate.deviceInfo).thenReturn(deviceInfo)

    val mockProvisioner = mock<DeviceProvisioner>()
    whenever(mockProvisioner.templates).thenReturn(MutableStateFlow(listOf(mockTemplate)))
    val mockDeviceProvisionerService = mock<DeviceProvisionerService>()
    whenever(mockDeviceProvisionerService.deviceProvisioner).thenReturn(mockProvisioner)
    projectRule.project.replaceService(DeviceProvisionerService::class.java, mockDeviceProvisionerService, projectRule.disposable)

    val mockCloudProjectManager = mock<DirectAccessCloudProjectManager>()
    val accessibleDeviceInfoListFlow = RefreshableStateFlow(scope, Long.MAX_VALUE) { listOf(deviceInfo) }
    whenever(mockCloudProjectManager.accessibleDeviceInfoListFlow).thenReturn(accessibleDeviceInfoListFlow)

    val mockDirectAccessService = mock<DirectAccessService>()
    whenever(mockDirectAccessService.cloudProjectManager).thenReturn(MutableStateFlow(mockCloudProjectManager))
    whenever(mockDirectAccessService.permissionFlow).thenReturn(MutableStateFlow(DirectAccessPermissionStatus.Full()))
    projectRule.project.replaceService(DirectAccessService::class.java, mockDirectAccessService, projectRule.disposable)

    val selectDeviceAction = SelectProjectAction()
    val event = TestActionEvent.createTestEvent {
      when (it) {
        CommonDataKeys.PROJECT.name -> projectRule.project
        else -> null
      }
    }

    selectDeviceAction.update(event)
    assertThat(event.presentation.icon).isEqualTo(googleCloudIconWithErrors)
  }

  @Test
  fun testDeprecationTextWhenTemplatesEmptyAndBrandingNotUpdated() = CoroutineTestUtils.runBlockingWithTimeout {
    val mockDeprecationService = mock<DirectAccessDeprecationState>()
    whenever(mockDeprecationService.isServiceEnabledFlow).thenReturn(MutableStateFlow(false))
    ApplicationManager.getApplication()
      .replaceService(DirectAccessDeprecationState::class.java, mockDeprecationService, projectRule.disposable)

    val selectDeviceAction = SelectProjectAction()
    val event = TestActionEvent.createTestEvent {
      when (it) {
        CommonDataKeys.PROJECT.name -> projectRule.project
        else -> null
      }
    }
    selectDeviceAction.update(event)
    assertThat(event.presentation.isEnabled).isFalse()
    assertThat(event.presentation.text).isEqualTo("Firebase Device Streaming is no longer compatible with this version of Android Studio.")
    assertThat(event.presentation.icon).isEqualTo(FirebaseIcons.ACTION_ICON)
    assertThat(event.presentation.description).isEqualTo("Open the Device Streaming dialog to select Firebase project and devices")
    assertThat(event.presentation.isVisible).isTrue()
  }

  @Test
  fun testDeprecationTextWhenTemplatesEmptyAndBrandingUpdated() = CoroutineTestUtils.runBlockingWithTimeout {
    StudioFlags.DIRECT_ACCESS_CLOUD_BRANDING.overrideForTest(true, projectRule.disposable)
    val mockDeprecationService = mock<DirectAccessDeprecationState>()
    whenever(mockDeprecationService.isServiceEnabledFlow).thenReturn(MutableStateFlow(false))
    ApplicationManager.getApplication()
      .replaceService(DirectAccessDeprecationState::class.java, mockDeprecationService, projectRule.disposable)

    val selectDeviceAction = SelectProjectAction()
    val event = TestActionEvent.createTestEvent {
      when (it) {
        CommonDataKeys.PROJECT.name -> projectRule.project
        else -> null
      }
    }
    selectDeviceAction.update(event)
    assertThat(event.presentation.isEnabled).isFalse()
    assertThat(event.presentation.text).isEqualTo("Device Streaming is no longer compatible with this version of Android Studio.")
    assertThat(event.presentation.icon).isEqualTo(StudioIcons.DeviceExplorer.DEVICE_LAB_SETTINGS)
    assertThat(event.presentation.description).isEqualTo("Open the Device Streaming dialog to select Google Cloud project and devices")
    assertThat(event.presentation.isVisible).isTrue()
  }

  @Test
  fun testDeprecationVisibilityWhenDirectAccessFlagDisabled() = CoroutineTestUtils.runBlockingWithTimeout {
    StudioFlags.DIRECT_ACCESS.overrideForTest(false, projectRule.disposable)
    val mockDeprecationService = mock<DirectAccessDeprecationState>()
    whenever(mockDeprecationService.isServiceEnabledFlow).thenReturn(MutableStateFlow(false))
    ApplicationManager.getApplication()
      .replaceService(DirectAccessDeprecationState::class.java, mockDeprecationService, projectRule.disposable)

    val selectDeviceAction = SelectProjectAction()
    val event = TestActionEvent.createTestEvent {
      when (it) {
        CommonDataKeys.PROJECT.name -> projectRule.project
        else -> null
      }
    }
    selectDeviceAction.update(event)
    assertThat(event.presentation.isEnabled).isFalse()
    assertThat(event.presentation.isVisible).isFalse()
  }

  @Test
  fun testDeprecationTextWhenTemplatesNotEmpty() = CoroutineTestUtils.runBlockingWithTimeout {
    val mockDeprecationService = mock<DirectAccessDeprecationState>()
    whenever(mockDeprecationService.isServiceEnabledFlow).thenReturn(MutableStateFlow(false))
    ApplicationManager.getApplication()
      .replaceService(DirectAccessDeprecationState::class.java, mockDeprecationService, projectRule.disposable)

    val mockTemplate = mock<DirectAccessDeviceTemplate>()
    val mockProvisioner = mock<DeviceProvisioner>()
    whenever(mockProvisioner.templates).thenReturn(MutableStateFlow(listOf(mockTemplate)))
    val mockDeviceProvisionerService = mock<DeviceProvisionerService>()
    whenever(mockDeviceProvisionerService.deviceProvisioner).thenReturn(mockProvisioner)
    projectRule.project.replaceService(DeviceProvisionerService::class.java, mockDeviceProvisionerService, projectRule.disposable)

    val selectDeviceAction = SelectProjectAction()
    val event = TestActionEvent.createTestEvent {
      when (it) {
        CommonDataKeys.PROJECT.name -> projectRule.project
        else -> null
      }
    }
    selectDeviceAction.update(event)
    assertThat(event.presentation.isEnabled).isFalse()
    assertThat(event.presentation.text).isEqualTo("Unsupported version: update required")
  }

  @Test
  fun testDynamicStateTransitionBetweenDeprecatedAndActive() = CoroutineTestUtils.runBlockingWithTimeout {
    val isServiceEnabledFlow = MutableStateFlow(false)
    val mockDeprecationService = mock<DirectAccessDeprecationState>()
    whenever(mockDeprecationService.isServiceEnabledFlow).thenReturn(isServiceEnabledFlow)
    ApplicationManager.getApplication()
      .replaceService(DirectAccessDeprecationState::class.java, mockDeprecationService, projectRule.disposable)

    val selectDeviceAction = SelectProjectAction()
    val event = TestActionEvent.createTestEvent {
      when (it) {
        CommonDataKeys.PROJECT.name -> projectRule.project
        else -> null
      }
    }

    selectDeviceAction.update(event)
    assertThat(event.presentation.isEnabled).isFalse()
    assertThat(event.presentation.text).isEqualTo("Firebase Device Streaming is no longer compatible with this version of Android Studio.")

    isServiceEnabledFlow.value = true
    selectDeviceAction.update(event)
    assertThat(event.presentation.isEnabled).isTrue()
    assertThat(event.presentation.text).isEqualTo("Configure Device Streaming Project")
  }

  private fun createCloudProjectManager(
    scope: CoroutineScope,
    name: String?,
    isAuthorized: Boolean,
    outOfQuota: Boolean,
  ): DirectAccessCloudProjectManager? {
    if (name == null) {
      return null
    }
    val mockCloudProjectManager = mock<DirectAccessCloudProjectManager>()
    Mockito.doReturn(CloudProjectEntry("", name)).whenever(mockCloudProjectManager).cloudProject
    val directAccessReservationManager =
      object : FakeDirectAccessReservationManager() {
        override fun listReservations(): List<DeviceSession> {
          if (isAuthorized) return listOf()
          throw RuntimeException("unauthorized")
        }
      }
    Mockito.doReturn(directAccessReservationManager).whenever(mockCloudProjectManager).reservationManager

    val reservationListFlow =
      RefreshableStateFlow(scope, Long.MAX_VALUE) {
        if (isAuthorized) Pair(directAccessReservationManager.listReservations(), null) else Pair(null, exceptionToThrow)
      }
    Mockito.doReturn(reservationListFlow).whenever(mockCloudProjectManager).reservationListFlowWithException
    Mockito.doAnswer { if (permissionFlow.value.missingPermissions.isEmpty()) Pair(if (outOfQuota) 70L else 60L, 70L) else null }
      .whenever(mockCloudProjectManager)
      .usageQuota

    val accessibleDeviceInfoListFlow =
      RefreshableStateFlow(scope, Long.MAX_VALUE) {
        if (isAuthorized) TestUtils.deviceInfoListProvider() + preselectedDeviceInfo else listOf()
      }
    Mockito.doReturn(accessibleDeviceInfoListFlow).whenever(mockCloudProjectManager).accessibleDeviceInfoListFlow

    Mockito.doReturn(permissionFlow.stateFlow).whenever(mockCloudProjectManager).permissionFlow

    val isBillingEnabledFlow =
      RefreshableStateFlow(scope, Long.MAX_VALUE) {
        when (name) {
          supportedProjectName,
          noQuotaProjectName -> false
          blazeProjectName -> true
          else -> null
        }
      }
    Mockito.doReturn(isBillingEnabledFlow).whenever(mockCloudProjectManager).isBillingEnabledFlow
    val isDeviceStreamingApiEnabledFlow = RefreshableStateFlow(scope, Long.MAX_VALUE) { true }
    Mockito.doReturn(isDeviceStreamingApiEnabledFlow).whenever(mockCloudProjectManager).isDeviceStreamingApiEnabledFlow
    return mockCloudProjectManager
  }
}
