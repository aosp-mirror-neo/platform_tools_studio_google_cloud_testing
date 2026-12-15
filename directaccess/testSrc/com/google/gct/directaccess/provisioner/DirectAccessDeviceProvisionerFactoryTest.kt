/*
 * Copyright (C) 2026 The Android Open Source Project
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

import com.android.adblib.testingutils.CoroutineTestUtils.runBlockingWithTimeout
import com.google.common.truth.Truth.assertThat
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoMoreInteractions
import org.mockito.kotlin.whenever

class DirectAccessDeviceProvisionerFactoryTest {

  @Test
  fun defaultProjectReturnsNoOpPluginWithoutAccessingServices() = runBlockingWithTimeout {
    val defaultProject = mock<Project>()
    doReturn(true).whenever(defaultProject).isDefault
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    try {
      val plugin = DirectAccessDeviceProvisionerFactory().create(scope, defaultProject)

      assertThat(plugin).isNotInstanceOf(DirectAccessDeviceProvisionerPlugin::class.java)
      assertThat(plugin.devices.value).isEmpty()
      assertThat(plugin.templates.value).isEmpty()
      assertThat(plugin.createDeviceAction).isNull()
      assertThat(plugin.createDeviceTemplateAction).isNull()
      assertThat(plugin.claim(mock())).isNull()
      verify(defaultProject).isDefault
      verifyNoMoreInteractions(defaultProject)
    } finally {
      scope.cancel()
    }
  }
}
