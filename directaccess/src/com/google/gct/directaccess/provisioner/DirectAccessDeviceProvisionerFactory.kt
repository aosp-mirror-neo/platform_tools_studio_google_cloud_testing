/*
 * Copyright (C) 2022 The Android Open Source Project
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

import com.android.adblib.ConnectedDevice
import com.android.sdklib.deviceprovisioner.DeviceHandle
import com.android.sdklib.deviceprovisioner.DeviceProvisionerPlugin
import com.android.sdklib.deviceprovisioner.DeviceTemplate
import com.android.tools.idea.deviceprovisioner.DeviceProvisionerFactory
import com.android.tools.idea.flags.StudioFlags
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class DirectAccessDeviceProvisionerFactory : DeviceProvisionerFactory {
  override val isEnabled: Boolean
    get() = StudioFlags.DIRECT_ACCESS.get()

  override fun create(coroutineScope: CoroutineScope, project: Project): DeviceProvisionerPlugin =
    if (project.isDefault) {
      // DeviceProvisionerFactory.isEnabled takes no Project and create() is non-null, so return a
      // no-op plugin for DefaultProject instead of instantiating DirectAccessDeviceProvisionerPlugin.
      NoOpDeviceProvisionerPlugin
    } else {
      DirectAccessDeviceProvisionerPlugin(coroutineScope, project)
    }
}

private object NoOpDeviceProvisionerPlugin : DeviceProvisionerPlugin {
  override val priority: Int = Int.MIN_VALUE
  override val devices: StateFlow<List<DeviceHandle>> = MutableStateFlow(emptyList<DeviceHandle>()).asStateFlow()
  override val templates: StateFlow<List<DeviceTemplate>> = MutableStateFlow(emptyList<DeviceTemplate>()).asStateFlow()

  override suspend fun claim(device: ConnectedDevice): DeviceHandle? = null
}
