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

import com.android.sdklib.deviceprovisioner.DeviceError
import com.android.tools.idea.deviceprovisioner.DeviceProvisionerService
import com.android.tools.idea.flags.StudioFlags
import com.google.gct.directaccess.DirectAccessDeprecationState
import com.google.gct.directaccess.DirectAccessPermissionStatus
import com.google.gct.directaccess.DirectAccessService
import com.google.gct.directaccess.provisioner.DirectAccessDeviceTemplate
import com.google.gct.directaccess.ui.SelectProjectDialog
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.service
import com.intellij.ui.LayeredIcon.Companion.layeredIcon
import icons.FirebaseIcons
import icons.StudioIcons
import org.jetbrains.annotations.VisibleForTesting

internal const val CONFIGURE_PROJECT_ACTION_TEXT = "Configure Device Streaming Project"

@VisibleForTesting val firebaseIconWithErrors = layeredIcon { arrayOf(FirebaseIcons.ACTION_ICON, StudioIcons.Common.ERROR_DECORATOR) }
@VisibleForTesting
val googleCloudIconWithErrors = layeredIcon { arrayOf(StudioIcons.DeviceExplorer.DEVICE_LAB_SETTINGS, StudioIcons.Common.ERROR_DECORATOR) }

class SelectProjectAction : AnAction() {
  override fun getActionUpdateThread() = ActionUpdateThread.EDT

  override fun update(e: AnActionEvent) {
    e.presentation.isEnabled = true
    e.presentation.text = CONFIGURE_PROJECT_ACTION_TEXT
    val project = e.project
    if (project == null || project.isDefault) {
      e.presentation.isEnabledAndVisible = false
      return
    }
    e.presentation.isVisible = StudioFlags.DIRECT_ACCESS.get()
    val isUpdatedBranding = StudioFlags.DIRECT_ACCESS_CLOUD_BRANDING.get()
    val branding = if (isUpdatedBranding) "Google Cloud" else "Firebase"
    val (defaultIcon, errorIcon) =
      if (isUpdatedBranding) {
        StudioIcons.DeviceExplorer.DEVICE_LAB_SETTINGS to googleCloudIconWithErrors
      } else {
        FirebaseIcons.ACTION_ICON to firebaseIconWithErrors
      }
    e.presentation.description = "Open the Device Streaming dialog to select $branding project and devices"
    e.presentation.icon = defaultIcon

    val templates =
      project.service<DeviceProvisionerService>().deviceProvisioner.templates.value.filterIsInstance<DirectAccessDeviceTemplate>()
    if (!service<DirectAccessDeprecationState>().isServiceEnabledFlow.value) {
      e.presentation.isEnabled = false
      e.presentation.text =
        if (templates.isEmpty()) {
          if (isUpdatedBranding) "Device Streaming is no longer compatible with this version of Android Studio."
          else "Firebase Device Streaming is no longer compatible with this version of Android Studio."
        } else {
          "Unsupported version: update required"
        }
      return
    }
    // An exception will be caught only when all selected templates are not disabled.
    val accessibleDevices =
      project
        .service<DirectAccessService>()
        .cloudProjectManager
        .value
        ?.accessibleDeviceInfoListFlow
        ?.stateFlow
        ?.value
        ?.map { it.key }
        ?.toSet() ?: setOf()
    val permission = project.service<DirectAccessService>().permissionFlow.value
    val isError =
      (permission != null && permission !is DirectAccessPermissionStatus.Full) ||
        (templates.isNotEmpty() && templates.none { it.deviceInfo.key in accessibleDevices }) ||
        templates.any { it.stateFlow.value.error?.severity == DeviceError.Severity.ERROR }

    e.presentation.icon = if (isError) errorIcon else defaultIcon
  }

  override fun actionPerformed(e: AnActionEvent) {
    val project = e.project ?: throw IllegalArgumentException("Project required to invoke this action")
    SelectProjectDialog(project).show()
  }
}
