/*
 * Copyright (C) 2025 The Android Open Source Project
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
@file:OptIn(ExperimentalJewelApi::class)

package com.google.gct.directaccess.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import com.android.tools.adtui.compose.IntUiPaletteDefaults
import com.android.tools.adtui.compose.StudioComposePanel
import com.android.tools.adtui.compose.rememberColor
import com.android.tools.adtui.stdui.StandardColors
import com.android.tools.idea.concurrency.createCoroutineScope
import com.android.tools.idea.flags.StudioFlags
import com.google.common.annotations.VisibleForTesting
import com.google.gct.directaccess.CloudProjectEntry
import com.google.gct.directaccess.DirectAccessService
import com.google.gct.directaccess.analytics.DirectAccessUsageTracker
import com.google.gct.directaccess.checkPermissions
import com.google.gct.directaccess.provisioner.BLAZE_PRICE_LINK
import com.google.gct.directaccess.provisioner.CLOUD_PRICE_LINK
import com.google.gct.directaccess.provisioner.OemLabsAssetsRegistry
import com.google.wireless.android.sdk.stats.DirectAccessUsageEvent
import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.Disposer
import com.intellij.platform.ide.progress.ModalTaskOwner
import com.intellij.platform.ide.progress.TaskCancellation
import com.intellij.platform.ide.progress.runWithModalProgressBlocking
import com.intellij.util.ui.JBUI
import java.net.URI
import javax.servlet.http.HttpServletRequest
import javax.servlet.http.HttpServletResponse
import javax.swing.Action
import javax.swing.JComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.eclipse.jetty.ee8.nested.AbstractHandler
import org.eclipse.jetty.ee8.nested.ContextHandler
import org.eclipse.jetty.ee8.nested.Request
import org.eclipse.jetty.server.Server
import org.eclipse.jetty.server.ServerConnector
import org.jetbrains.jewel.bridge.icon.fromPlatformIcon
import org.jetbrains.jewel.bridge.toComposeColor
import org.jetbrains.jewel.foundation.ExperimentalJewelApi
import org.jetbrains.jewel.foundation.LocalComponent
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.ui.component.CircularProgressIndicator
import org.jetbrains.jewel.ui.component.ExternalLink
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.OutlinedButton
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.icon.IntelliJIconKey
import org.jetbrains.jewel.ui.theme.defaultButtonStyle
import org.jetbrains.jewel.ui.typography

@Suppress("FunctionName")
fun OemEulaDialog(labs: List<String>, project: Project): DialogWrapper =
  object : DialogWrapper(project, true) {
    init {
      init()
      myCancelAction.putValue(Action.NAME, "Close")
    }

    override fun createActions() = arrayOf(myCancelAction)

    override fun createCenterPanel(): JComponent {
      return StudioComposePanel {
        val content = OemEulaContent(labs, disposable, project)
        content.ComposeContent()
      }
        .apply {
          preferredSize = JBUI.size(510, 280)
          minimumSize = JBUI.size(510, 280)
        }
    }
  }

@Suppress("RedundantSuspendModifier") // "suspend" is needed in tests
private suspend fun permissionCheck(project: CloudProjectEntry) =
  !checkPermissions(setOf("resourcemanager.projects.update"), project).isNullOrEmpty()

class OemEulaContent(
  private val labs: List<String>,
  private val disposable: Disposable,
  private val project: Project,
  @get:VisibleForTesting internal val permissionChecker: suspend (CloudProjectEntry) -> Boolean = ::permissionCheck, // test only
) {

  private enum class PermissionCheckResult {
    LOADING,
    ACCESS,
    NO_ACCESS,
    NO_PROJECT,
    ERROR,
  }

  private var metricsReceivedCallback = false
  private var metricsClickedConsoleButton = false

  private var hasPermission: PermissionCheckResult by mutableStateOf(PermissionCheckResult.LOADING)

  init {
    Disposer.register(disposable) {
      DirectAccessUsageTracker.getInstance()
        .trackOemEulaDialog(
          metricsReceivedCallback,
          metricsClickedConsoleButton,
          when (hasPermission) {
            PermissionCheckResult.ACCESS -> DirectAccessUsageEvent.OemLabDialogDetails.AccessCheckResult.ACCESS
            PermissionCheckResult.NO_ACCESS -> DirectAccessUsageEvent.OemLabDialogDetails.AccessCheckResult.NO_ACCESS
            PermissionCheckResult.ERROR -> DirectAccessUsageEvent.OemLabDialogDetails.AccessCheckResult.CHECK_FAILED
            else -> DirectAccessUsageEvent.OemLabDialogDetails.AccessCheckResult.UNKNOWN
          },
        )
    }
  }

  val key = Any()

  @Composable
  internal fun ComposeContent() {
    LaunchedEffect(key) {
      withContext(Dispatchers.IO) {
        val cloudProject = project.service<DirectAccessService>().cloudProjectManager.value?.cloudProject
        hasPermission =
          if (cloudProject == null) {
            PermissionCheckResult.NO_PROJECT
          } else {
            try {
              if (permissionChecker(cloudProject)) {
                PermissionCheckResult.ACCESS
              } else {
                PermissionCheckResult.NO_ACCESS
              }
            } catch (_: Exception) {
              PermissionCheckResult.ERROR
            }
          }
      }
    }
    Column(modifier = Modifier.padding(start = 3.dp)) {
      val plural = if (labs.size > 1) "s" else ""
      val isCloudBranding = StudioFlags.DIRECT_ACCESS_CLOUD_BRANDING.get()
      val branding = if (isCloudBranding) "Google Cloud" else "Firebase"
      Text("Enable Partner OEM Device Labs", style = JewelTheme.typography.h2TextStyle, modifier = Modifier.padding(vertical = 10.dp))
      Text(
        "One or more of the selected devices is hosted by a Partner OEM Device Lab. An Owner or Editor of " +
          "your $branding project needs to enable the partner device lab$plural in Google Cloud Console."
      )
      Spacer(Modifier.size(20.dp))

      Row(verticalAlignment = Alignment.CenterVertically) {
        val owner = ModalTaskOwner.component(LocalComponent.current)
        OutlinedButton(
          // allow access if we failed to check permissions--maybe the redirect will still work?
          enabled = hasPermission == PermissionCheckResult.ACCESS || hasPermission == PermissionCheckResult.ERROR,
          style = JewelTheme.defaultButtonStyle,
          onClick = {
            metricsClickedConsoleButton = true
            runWithModalProgressBlocking(owner, "Continue in Cloud Console...", TaskCancellation.cancellable()) {
              startServerAndAwaitFirstCallback()
            }
          },
        ) {
          Text("Enable in Google Cloud Console...")
        }
        if (hasPermission == PermissionCheckResult.LOADING) {
          CircularProgressIndicator(modifier = Modifier.padding(horizontal = 5.dp))
          Text("Checking permissions...", color = StandardColors.DISABLED_TEXT_COLOR.toComposeColor())
        } else if (hasPermission == PermissionCheckResult.NO_ACCESS) {
          Icon(IntelliJIconKey.fromPlatformIcon(AllIcons.General.Warning), "Lab inaccessible", Modifier.padding(horizontal = 4.dp))
          Text("Contact project administrator for access.")
        } else if (hasPermission == PermissionCheckResult.NO_PROJECT) {
          Icon(IntelliJIconKey.fromPlatformIcon(AllIcons.General.Warning), "Lab inaccessible", Modifier.padding(horizontal = 4.dp))
          Text("Select a project before adding OEM Lab devices.")
        }
      }
      Spacer(Modifier.size(15.dp))
      val labNames = labs.map { OemLabsAssetsRegistry.getInstance().retrieveName(it) }.distinct()
      Text("Required partner lab$plural: ${labNames.joinToString(", ")}")
      Spacer(Modifier.size(10.dp))

      Column(
        modifier =
          Modifier.background(
              rememberColor(
                key = "DeviceStreaming.OemLabsEula.quota.background",
                darkFallbackKey = "ColorPalette.Gray3",
                darkDefault = Color(IntUiPaletteDefaults.Dark.Gray3),
                lightFallbackKey = "ColorPalette.Gray12",
                lightDefault = Color(IntUiPaletteDefaults.Light.Gray12),
              )
            )
            .border(
              width = 1.dp,
              color =
                rememberColor(
                  key = "DeviceStreaming.OemLabsEula.quota.border",
                  darkFallbackKey = "ColorPalette.Gray4",
                  darkDefault = Color(IntUiPaletteDefaults.Dark.Gray4),
                  lightFallbackKey = "ColorPalette.Gray11",
                  lightDefault = Color(IntUiPaletteDefaults.Light.Gray11),
                ),
            )
            .padding(12.dp, 18.dp)
      ) {
        val contentId = "contentId"
        val inlineContent =
          mapOf(
            contentId to
              InlineTextContent(Placeholder(width = 12.em, height = 1.2.em, placeholderVerticalAlign = PlaceholderVerticalAlign.TextTop)) {
                ExternalLink("Learn more", uri = if (isCloudBranding) CLOUD_PRICE_LINK else BLAZE_PRICE_LINK)
              }
          )

        Text(
          buildAnnotatedString {
            append("Standard quota and pricing for Android Device Streaming also apply when using devices from a partner device lab. ")
            appendInlineContent(contentId, "Learn more")
          },
          inlineContent = inlineContent,
        )
      }
    }
  }

  suspend fun startServerAndAwaitFirstCallback() {
    var server: Server? = null

    var disposed = false
    val serverDisposeLock = Any()
    var lock: Mutex? = Mutex(true)
    Disposer.register(disposable) {
      synchronized(serverDisposeLock) {
        disposed = true
        server?.stop()
        lock?.unlock()
        lock = null
      }
    }

    val handler =
      object : AbstractHandler() {
        override fun handle(
          target: String?,
          baseRequest: Request,
          request: HttpServletRequest,
          response: HttpServletResponse,
        ) {
          if (target == "/CALLBACK_Cloud_PartnerLab") {
            baseRequest.isHandled = true
            metricsReceivedCallback = true
            disposable.createCoroutineScope().launch {
              project.service<DirectAccessService>().cloudProjectManager.value?.accessibleDeviceInfoListFlow?.refresh()
            }

            synchronized(serverDisposeLock) {
              lock?.unlock()
              lock = null
            }
            response.status = 200
            response.flushBuffer()
          }
        }
      }

    var port = 0
    synchronized(serverDisposeLock) {
      if (disposed) return // should probably only happen in tests
      server =
        Server().apply {
          val connector = ServerConnector(this)
          connector.host = "localhost"
          connector.port = 0
          addConnector(connector)
          setHandler(ContextHandler("/", handler).coreContextHandler)
          start()
          port = connector.localPort
        }
    }
    BrowserUtil.browse(
      // If we're getting here the project should always be set, since otherwise you won't be seeing
      // unselected OEM lab devices.
      URI(
        "https://console.cloud.google.com/omnilab/partner-lab;localPort=$port;dlAction=AndroidStudioPartnerLabEnablement" +
          "?project=${project.service<DirectAccessService>().cloudProjectManager.value?.cloudProject?.name}"
      )
    )
    lock?.lock()
  }
}
