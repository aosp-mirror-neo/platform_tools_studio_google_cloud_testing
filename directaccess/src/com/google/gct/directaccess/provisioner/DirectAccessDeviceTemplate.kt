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
package com.google.gct.directaccess.provisioner

import com.android.sdklib.AndroidVersion
import com.android.sdklib.deviceprovisioner.DeleteAction
import com.android.sdklib.deviceprovisioner.DeviceAction
import com.android.sdklib.deviceprovisioner.DeviceActionDisabledException
import com.android.sdklib.deviceprovisioner.DeviceActionException
import com.android.sdklib.deviceprovisioner.DeviceError
import com.android.sdklib.deviceprovisioner.DeviceHandle
import com.android.sdklib.deviceprovisioner.DeviceId
import com.android.sdklib.deviceprovisioner.DeviceProperties
import com.android.sdklib.deviceprovisioner.DeviceState
import com.android.sdklib.deviceprovisioner.DeviceTemplate
import com.android.sdklib.deviceprovisioner.Resolution
import com.android.sdklib.deviceprovisioner.TemplateActivationAction
import com.android.sdklib.deviceprovisioner.TemplateState
import com.android.tools.idea.concurrency.createChildScope
import com.android.tools.idea.deviceprovisioner.StudioDefaultDeviceActionPresentation
import com.android.tools.idea.flags.StudioFlags
import com.google.cloud.devicestreaming.v1.DeviceSession as Reservation
import com.google.gct.directaccess.DirectAccessDeprecationState
import com.google.gct.directaccess.DirectAccessOnboardingService
import com.google.gct.directaccess.DirectAccessService
import com.google.gct.directaccess.analytics.DirectAccessUsageTracker
import com.google.gct.directaccess.directAccessCloudProjectManager
import com.google.gct.directaccess.ui.actions.CONFIGURE_PROJECT_ACTION_TEXT
import com.google.services.firebase.directaccess.client.DirectAccessReservationManager
import com.google.services.firebase.directaccess.client.findOrCreateReservation
import com.google.services.firebase.directaccess.client.waitUntilActive
import com.google.wireless.android.sdk.stats.DirectAccessUsageEvent.FailureReason
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.blockingContext
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DoNotAskOption
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.messages.MessageDialog
import com.intellij.platform.ide.progress.withBackgroundProgress
import com.intellij.platform.util.progress.reportProgress
import com.intellij.platform.util.progress.withProgressText
import com.intellij.util.concurrency.annotations.RequiresBlockingContext
import icons.StudioIcons
import io.grpc.Status.Code.RESOURCE_EXHAUSTED
import io.grpc.StatusRuntimeException
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.TimeUnit
import javax.swing.Icon
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

val SHORT_AWAITING_RESERVATION_READY_TIME_LIMIT: Duration = Duration.ofMinutes(1)
val LONG_AWAITING_RESERVATION_READY_TIME_LIMIT: Duration = Duration.ofMinutes(15)

internal const val UNKNOWN_DEVICE_DO_NOT_ASK = "device.streaming.unknown.do.not.ask"
internal const val SPARK_SINGLE_DEVICE_DO_NOT_ASK = "device.streaming.spark.single.device.do.not.ask"
internal const val SPARK_MULTI_DEVICE_DO_NOT_ASK = "device.streaming.spark.multi.device.do.not.ask"
internal const val BLAZE_SINGLE_DEVICE_DO_NOT_ASK = "device.streaming.blaze.single.device.do.not.ask"
internal const val BLAZE_MULTI_DEVICE_DO_NOT_ASK = "device.streaming.blaze.multi.device.do.not.ask"
internal const val CLOUD_SINGLE_DEVICE_DO_NOT_ASK = "device.streaming.cloud.single.device.do.not.ask"
internal const val CLOUD_MULTI_DEVICE_DO_NOT_ASK = "device.streaming.cloud.multi.device.do.not.ask"

private const val BLAZE_PRICE_LINK = "https://d.android.com/r/studio-ui/device-streaming/pricing"
private const val BLAZE_PRICE_LEARN_MORE_LINK = "<a href=$BLAZE_PRICE_LINK>Learn more↗</a>"
// TODO(b/587099573): Update pricing link for Google Cloud branding.
private const val CLOUD_PRICE_LINK = "https://d.android.com/r/studio-ui/device-streaming/pricing"
private const val CLOUD_PRICE_LEARN_MORE_LINK = "<a href=$CLOUD_PRICE_LINK>Learn more↗</a>"

class DirectAccessDeviceTemplate(
  private val project: Project,
  private val deviceInfoFlow: StateFlow<DeviceInfo>,
  private val devices: MutableStateFlow<List<DeviceHandle>>,
  private val scope: CoroutineScope,
  private val isReservable: Flow<Boolean>,
) : DeviceTemplate {
  val deviceInfo: DeviceInfo
    get() = deviceInfoFlow.value

  override val id = DeviceId(PLUGIN_ID, true, "model_id=${deviceInfo.key}")

  override val properties = deviceInfo.toDeviceProperties()

  private val isActivationStarted = MutableStateFlow(false)

  /** Emits true if a cloud project is created but not ready. */
  private val isCloudProjectBeingCreatedFlow = MutableStateFlow(false)

  /** Emits true if the template is available with or without an active device. */
  private val isAvailableFlow: StateFlow<Boolean> =
    isReservable
      .combine(deviceInfoFlow) { reservable, deviceInfo ->
        if (reservable && deviceInfo.isInCatalog) {
          true
        } else {
          activeDevice = null
          false
        }
      }
      .stateIn(scope, SharingStarted.Eagerly, false)

  /** Update state of the template from multiple sources. */
  override val stateFlow =
    combine(
        isActivationStarted,
        isReservable,
        deviceInfoFlow,
        service<DirectAccessOnboardingService>().taskFlow,
        service<DirectAccessDeprecationState>().isServiceEnabledFlow,
      ) { isStarted, reservationAvailable, deviceInfo, task, isServiceEnabled ->
        val waitTimeText = deviceInfo.deviceAvailabilityEstimateSeconds?.let { waitTimeText(it, "min") }

        if (reservationAvailable) {
          isCloudProjectBeingCreatedFlow.value = false
        } else {
          if (task?.state?.isPending() == true) {
            isCloudProjectBeingCreatedFlow.value = true
          }
        }

        TemplateState(
          isActivating = isStarted,
          error =
            when {
              !isServiceEnabled -> DirectAccessDeviceError(DeviceError.Severity.WARNING, "No longer available")
              reservationAvailable && deviceInfo.isInCatalog && waitTimeText != null ->
                DirectAccessDeviceError(DeviceError.Severity.WARNING, "$waitTimeText")
              reservationAvailable && !deviceInfo.isInCatalog ->
                DirectAccessDeviceError(DeviceError.Severity.WARNING, "No longer available")
              isCloudProjectBeingCreatedFlow.value -> DirectAccessDeviceError(DeviceError.Severity.INFO, "Ready in a few minutes")
              else -> null
            },
        )
      }
      .combine(project.service<DirectAccessService>().permissionFlow) { templateState, permission ->
        val permErrorMsg = permission?.templateErrorMessage
        if (permErrorMsg != null) {
          templateState.copy(error = DirectAccessDeviceError(DeviceError.Severity.WARNING, permErrorMsg))
        } else {
          templateState
        }
      }
      .stateIn(scope, SharingStarted.Eagerly, TemplateState())

  /** Icon to show for the template and handle */
  val icon: Icon
    get() = properties.icon

  /**
   * Last device handle activated by the template.
   *
   * TODO (b/246171065): resolve potential race condition to support activating multiple devices
   */
  var activeDevice: DirectAccessDeviceHandle? = null
    private set(device) {
      field?.let {
        devices.update { list -> list - it }
        it.scope.cancel()
        isActivationStarted.value = false
      }
      field = device
      if (device != null) {
        devices.update { list -> list + device }
        device.scope.launch {
          device.stateFlow.collect {
            if (it.reservation?.state?.isClosed() == true) {
              field = null
              isActivationStarted.value = false
              devices.update { list -> list - device }
              device.scope.cancel()
            }
          }
        }
      }
    }

  override val activationAction: TemplateActivationAction =
    object : TemplateActivationAction {
      // TODO: Pass duration through to the DirectAccessConnectionManager.
      override val durationUsed = false

      /**
       * Creates a [DirectAccessDeviceHandle] and starts a connection to it.
       *
       * The returned device handle prioritizes connecting to an existing reservation over requesting a new one. This method is disabled
       * when a device handle is active or being created. At most one device is available for each template.
       *
       * TODO (b/246171065): activating multiple devices.
       */
      override suspend fun activate(duration: Duration?): DeviceHandle {
        val permission = project.service<DirectAccessService>().permissionFlow.value
        val cloudProjectName = project.directAccessCloudProjectManager?.cloudProject?.name ?: ""
        val errorMsg = permission?.getDetailedErrorMessage(cloudProjectName)
        if (errorMsg != null) {
          throw DeviceActionException(errorMsg)
        }
        // Disable further activate actions to avoid multiple devices.
        if (!isActivationStarted.compareAndSet(expect = false, update = true)) {
          throw DeviceActionDisabledException(this)
        }
        confirmWaitingTime()
        if (!confirmUsageMinutes()) {
          isActivationStarted.value = false
          throw CancellationException("User declined quota usage")
        }

        return withBackgroundProgress(project, "Reserving a ${deviceInfo.name}...", true) {
          reportProgress { progressReporter ->
            val isDefaultApiEnabled = project.directAccessCloudProjectManager?.isDefaultApiEnabled == true
            val reservationName = progressReporter.indeterminateStep {
              try {
                findOrCreateReservation()
              } catch (e: CancellationException) {
                isActivationStarted.value = false
                throw e
              } catch (e: Exception) {
                isActivationStarted.value = false
                if (e is StatusRuntimeException && e.status.code == RESOURCE_EXHAUSTED) {
                  trackReserveDevice(false, failureReason = FailureReason.RESOURCE_EXHAUSTED, isDefaultApiApplied = isDefaultApiEnabled)
                  throw DeviceActionException(resourceExhaustedErrorMessage(), e)
                }
                trackReserveDevice(false, failureReason = FailureReason.UNKNOWN_FAILURE, isDefaultApiApplied = isDefaultApiEnabled)
                throw DeviceActionException("Failed to reserve a device. Please try again.", e)
              }
            }
            progressReporter.indeterminateStep {
              var deviceHandle: DirectAccessDeviceHandle? = null
              try {
                deviceHandle = createDeviceHandle(reservationName, isTransitioning = true)
                deviceHandle.activationAction.activate()
                return@indeterminateStep deviceHandle
              } catch (e: Exception) {
                withContext(NonCancellable) {
                  // Shut down the connection attempt cleanly if possible.
                  deviceHandle?.connection?.endReservation(false)
                  // In case the connection wasn't created yet, cancel the reservation directly.
                  project.directAccessCloudProjectManager?.reservationManager?.cancelReservation(reservationName, false)
                  isActivationStarted.value = false
                }
                if (e is CancellationException || e is DeviceActionException) {
                  throw e
                }
                throw DeviceActionException("Failed to connect to device. Please try again.", e)
              }
            }
          }
        }
      }

      private suspend fun confirmUsageMinutes(): Boolean {
        val isMultiDevice = devices.value.filterIsInstance<DirectAccessDeviceHandle>().isNotEmpty()
        val isCloudBranding = StudioFlags.DIRECT_ACCESS_CLOUD_BRANDING.get()
        val billingStatus = if (isCloudBranding) null else project.directAccessCloudProjectManager?.isBillingEnabledFlow?.value
        val persistenceKey = getPersistenceKeyForDoNoAsk(billingStatus, isMultiDevice, isCloudBranding)
        if (PropertiesComponent.getInstance(project).getBoolean(persistenceKey, false)) {
          return true
        }
        val (title, message) = getDialogTitleAndMessage(billingStatus, isMultiDevice, isCloudBranding)

        return withContext(Dispatchers.EDT) {
          MessageDialogBuilder.yesNo(title, message)
            .doNotAsk(
              object : DoNotAskOption.Adapter() {
                override fun rememberChoice(isSelected: Boolean, exitCode: Int) {
                  if (exitCode == MessageDialog.OK_EXIT_CODE) {
                    PropertiesComponent.getInstance(project).setValue(persistenceKey, isSelected)
                  }
                }
              }
            )
            .ask(project)
        }
      }

      private fun getPersistenceKeyForDoNoAsk(
        billingStatus: Boolean?,
        isMultiDevice: Boolean,
        isCloudBranding: Boolean,
      ) =
        if (isCloudBranding) {
          if (isMultiDevice) CLOUD_MULTI_DEVICE_DO_NOT_ASK else CLOUD_SINGLE_DEVICE_DO_NOT_ASK
        } else {
          when (billingStatus) {
            null -> UNKNOWN_DEVICE_DO_NOT_ASK
            false -> if (isMultiDevice) SPARK_MULTI_DEVICE_DO_NOT_ASK else SPARK_SINGLE_DEVICE_DO_NOT_ASK
            true -> if (isMultiDevice) BLAZE_MULTI_DEVICE_DO_NOT_ASK else BLAZE_SINGLE_DEVICE_DO_NOT_ASK
          }
        }

      private fun getDialogTitleAndMessage(
        billingStatus: Boolean?,
        isMultiDevice: Boolean,
        isCloudBranding: Boolean,
      ): Pair<String, String> {
        if (isCloudBranding) {
          return if (!isMultiDevice) {
            Pair(
              "Connect to ${properties.title}",
              "Devices are reserved for 15 minutes. Unused minutes will be returned. " +
                "If your Google Cloud project has billing enabled, this session may incur billed usage.\n$CLOUD_PRICE_LEARN_MORE_LINK",
            )
          } else {
            Pair(
              "Reserving Multiple Streaming Devices",
              "You have another device streaming session. Devices are reserved for 15 minutes. " +
                "Unused minutes will be returned. If your Google Cloud project has billing enabled, " +
                "this session may incur billed usage.\n$CLOUD_PRICE_LEARN_MORE_LINK",
            )
          }
        }

        return if (!isMultiDevice) {
          when (billingStatus) {
            null ->
              Pair(
                "Connect to ${properties.title}",
                "Devices are reserved for 15 minutes. Unused minutes will be returned. " +
                  "If your project is a Blaze plan you may incur charges. $BLAZE_PRICE_LEARN_MORE_LINK",
              )
            false ->
              Pair(
                "Connect to ${properties.title}",
                "Devices are reserved for 15 minutes and count toward your Spark Plan free minutes. When you end your session unused time is refunded.",
              )
            true ->
              Pair(
                "Connect to ${properties.title}",
                "You are currently using a Firebase project on the Blaze plan. " +
                  "This session may incur billed usage. $BLAZE_PRICE_LEARN_MORE_LINK",
              )
          }
        } else {
          when (billingStatus) {
            null ->
              Pair(
                "Reserving Multiple Streaming Devices",
                "Devices are reserved for 15 minutes. Unused minutes will be returned. " +
                  "If your project is a Blaze plan you may incur charges. $BLAZE_PRICE_LEARN_MORE_LINK",
              )
            false ->
              Pair(
                "Reserving Multiple Streaming Devices",
                "You have another streaming device reserved. The new device will be reserved and count towards your Spark Plan free minutes.",
              )
            true ->
              Pair(
                "Reserving Multiple Streaming Devices",
                "You have another device streaming session. You are currently using a Firebase project on the Blaze plan. " +
                  "This session may incur billed usage. $BLAZE_PRICE_LEARN_MORE_LINK",
              )
          }
        }
      }

      private suspend fun confirmWaitingTime() {
        deviceInfo.deviceAvailabilityEstimateSeconds
          ?.let { seconds -> waitTimeText(seconds, "minutes") }
          ?.let { waitingTimeText ->
            val title = "Reserve ${properties.title}"
            val learnMoreLink =
              if (StudioFlags.DIRECT_ACCESS_CLOUD_BRANDING.get()) CLOUD_PRICE_LEARN_MORE_LINK else BLAZE_PRICE_LEARN_MORE_LINK
            val message =
              "The ${properties.title} will be available in $waitingTimeText.\n" +
                "You will not be billed for this duration. $learnMoreLink"
            val result =
              withContext(Dispatchers.EDT) { Messages.showOkCancelDialog(message, title, "Reserve", "Cancel", Messages.getQuestionIcon()) }
            if (result != Messages.OK) {
              isActivationStarted.value = false
              throw CancellationException("Device reservation cancelled.")
            }
          }
      }

      private suspend fun findOrCreateReservation(): String {
        val reservationManager =
          project.directAccessCloudProjectManager?.reservationManager ?: throw RuntimeException("Unable to access ReservationManager.")

        val (reservationName, startTime) =
          withProgressText("Creating reservation...") {
            @Suppress("UnstableApiUsage")
            blockingContext { findOrCreateReservation(reservationManager, deviceInfo.codename, deviceInfo.api.toString()) }
          }
        if (startTime != 0L) {
          scope.logReserveMetricWhenReservationActive(
            reservationManager.fetchReservationFlow(reservationName),
            startTime,
            project.directAccessCloudProjectManager?.isDefaultApiEnabled == true,
          )
        }
        scope.launch { project.directAccessCloudProjectManager?.reservationListFlowWithException?.refresh() }
        return reservationName
      }

      @RequiresBlockingContext
      private fun findOrCreateReservation(
        reservationManager: DirectAccessReservationManager,
        codename: String,
        api: String,
      ): Pair<String, Long> {
        val result =
          ApplicationManager.getApplication()
            .executeOnPooledThread(Callable { runCatching { reservationManager.findOrCreateReservation(codename, api) } })
        try {
          while (!result.isDone) {
            ProgressManager.checkCanceled()
            Thread.sleep(200)
          }
        } catch (e: ProcessCanceledException) {
          // We have to wait for the session to be created, so we can cancel it, but only wait for
          // so long.
          val (session, _) =
            try {
                result.get(15, TimeUnit.SECONDS)
              } catch (inner: Exception) {
                // can't cancel, rethrow the outer exception.
                throw e
              }
              .getOrThrow()

          reservationManager.cancelReservation(session, false)
          throw e
        }
        return result.get().getOrThrow()
      }

      private val defaultPresentation = DeviceAction.Presentation("Acquire", StudioIcons.Avd.RUN, false)

      override val presentation: StateFlow<DeviceAction.Presentation> =
        combine(
            isActivationStarted,
            isReservable,
            deviceInfoFlow,
            isCloudProjectBeingCreatedFlow,
            service<DirectAccessDeprecationState>().isServiceEnabledFlow,
          ) { started, reservationAvailable, deviceInfo, isCloudProjectBeingCreated, isServiceEnabled ->
            val enabled = !started && reservationAvailable && deviceInfo.isInCatalog && isServiceEnabled
            // TODO(b/314857500): Improve user experience with null
            // deviceAvailabilityEstimateSeconds.
            val icon =
              if (deviceInfo.deviceAvailabilityEstimateSeconds?.let { it >= SHORT_AWAITING_RESERVATION_READY_TIME_LIMIT.seconds } == true)
                StudioIcons.Avd.START_RESERVATION
              else StudioIcons.Avd.RUN
            val isUpdatedBranding = StudioFlags.DIRECT_ACCESS_CLOUD_BRANDING.get()
            val actionName = if (isUpdatedBranding) "'$CONFIGURE_PROJECT_ACTION_TEXT'" else "Firebase"
            val catalog = if (isUpdatedBranding) "Google Cloud" else "Firebase Test Lab"
            defaultPresentation.copy(
              icon = icon,
              enabled = enabled,
              detail =
                when {
                  enabled -> null
                  started -> "Activation already in progress."
                  !isServiceEnabled -> "Unsupported version: update required"
                  isCloudProjectBeingCreated -> "Android Device Streaming is setting up and will be ready in a few minutes."
                  !reservationAvailable -> "Device unavailable: click the $actionName action to address issues."
                  reservationAvailable && !deviceInfo.isInCatalog -> "${properties.title} removed from the $catalog catalog."
                  else -> throw RuntimeException("Conditions exhausted")
                },
            )
          }
          .stateIn(scope, SharingStarted.Eagerly, defaultPresentation)
    }

  override val editAction = null

  override val deleteAction: DeleteAction =
    object : DeleteAction {
      override suspend fun delete() {
        project.service<DirectAccessService>().deviceSelectionListFlow.update { devices ->
          devices.map { if (it.deviceInfo.key == deviceInfo.key) it.copy(isSelected = false) else it }
        }
      }

      override val presentation: StateFlow<DeviceAction.Presentation> =
        MutableStateFlow(StudioDefaultDeviceActionPresentation.fromContext()).asStateFlow()
    }

  /**
   * Creates a [DirectAccessDeviceHandle] with Disconnected state for [reservationName] if one is not present already.
   *
   * The returned device handle prioritizes connecting to an existing reservation over requesting a new one. This method is disabled when a
   * device handle is active or being created. At most one device is available for each template.
   *
   * TODO (b/246171065): activating multiple devices.
   */
  suspend fun createDeviceHandleIfAbsent(reservationName: String): DeviceHandle? {
    if (isActivationStarted.compareAndSet(expect = false, update = true)) {
      withTimeoutOrNull(2.seconds) { isAvailableFlow.takeWhile { !it }.collect() }
        ?: throw DeviceActionException("${deviceInfo.name} not available for reserving with reservation $reservationName.")
      try {
        return createDeviceHandle(reservationName)
      } catch (e: Exception) {
        isActivationStarted.value = false
        throw e
      }
    }
    return null
  }

  /**
   * Creates a [DirectAccessDeviceHandle] for the given [reservationName].
   *
   * Reservation corresponding to [reservationName] can be a new reservation requested by the user that is inactive, or it can be an active
   * reservation created elsewhere.
   */
  private fun createDeviceHandle(reservationName: String, isTransitioning: Boolean = false): DirectAccessDeviceHandle {
    val deviceScope = scope.createChildScope(isSupervisor = true)
    // Notify provisioner plugin of the new device.
    return DirectAccessDeviceHandle(
        project,
        deviceScope,
        this@DirectAccessDeviceTemplate,
        DeviceState.Disconnected(properties, isTransitioning = isTransitioning),
        reservationName,
      )
      .also { activeDevice = it }
  }

  private fun CoroutineScope.logReserveMetricWhenReservationActive(
    reservationFlow: StateFlow<Reservation>,
    reserveStartTime: Long,
    isDefaultApiEnabled: Boolean,
  ) = launch {
    reservationFlow.waitUntilActive()
    trackReserveDevice(
      true,
      System.currentTimeMillis() - reserveStartTime,
      reservationFlow.value.name,
      isDefaultApiApplied = isDefaultApiEnabled,
    )
  }

  private fun trackReserveDevice(
    wasSuccessful: Boolean,
    timeToReserve: Long? = null,
    reservationName: String? = null,
    failureReason: FailureReason? = null,
    isDefaultApiApplied: Boolean = false,
  ) {
    DirectAccessUsageTracker.getInstance()
      .trackReserveDevice(wasSuccessful, timeToReserve, reservationName, properties.deviceInfoProto, failureReason, isDefaultApiApplied)
  }

  private fun waitTimeText(seconds: Long, minuteSuffix: String): String? =
    "${LONG_AWAITING_RESERVATION_READY_TIME_LIMIT.toMinutes()} $minuteSuffix"
      .let { suffix ->
        when {
          seconds < SHORT_AWAITING_RESERVATION_READY_TIME_LIMIT.seconds -> null
          seconds < LONG_AWAITING_RESERVATION_READY_TIME_LIMIT.seconds -> "less than $suffix"
          else -> "more than $suffix"
        }
      }

  private data class DirectAccessDeviceError(
    override val severity: DeviceError.Severity = DeviceError.Severity.WARNING,
    override val message: String,
  ) : DeviceError
}

internal fun resourceExhaustedErrorMessage(): String =
  if (StudioFlags.DIRECT_ACCESS_CLOUD_BRANDING.get()) {
    "Your Google Cloud project has reached its Android Device Streaming quota limit. " +
      "Check your project's quota and billing settings in the Google Cloud console."
  } else {
    "All Spark plan minutes for the current period have been used. " + "Upgrade to a Blaze plan to immediately continue using this service."
  }

internal fun DeviceInfo.toDeviceProperties(connectionCount: Int = 0): DeviceProperties {
  val info = this
  return buildDirectAccessDeviceProperties {
    manufacturer = info.manufacturer
    model = info.name
    androidVersion = AndroidVersion(info.api)
    deviceType = info.type
    resolution = Resolution(info.screenX, info.screenY)
    density = info.screenDensity
    icon = info.icon
    populateDeviceInfoProto(PLUGIN_ID, null, emptyMap(), connectionCount.toString())
    deviceInfoProto.oemLabName = labId
  }
}
