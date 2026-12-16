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
package com.google.gct.directaccess.ui

import com.android.adblib.testingutils.CoroutineTestUtils.yieldUntil
import com.android.flags.junit.FlagRule
import com.android.tools.idea.flags.StudioFlags
import com.android.tools.idea.gservices.DevServicesDeprecationData
import com.android.tools.idea.gservices.DevServicesDeprecationStatus
import com.android.tools.idea.testing.disposable
import com.android.tools.idea.testing.flags.overrideForTest
import com.google.common.truth.Truth.assertThat
import com.google.gct.directaccess.DirectAccessDeprecationState
import com.google.gct.directaccess.provisioner.DirectAccessBannersManager
import com.google.gct.directaccess.provisioner.FETCH_INTERVAL_MILLIS
import com.google.gct.directaccess.provisioner.serviceKey
import com.intellij.openapi.application.EDT
import com.intellij.testFramework.ProjectRule
import com.intellij.testFramework.replaceService
import com.intellij.util.application
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Rule
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock

class DirectAccessBannersManagerTest {
  @get:Rule val projectRule = ProjectRule()
  @get:Rule val flagRule = FlagRule(StudioFlags.DIRECT_ACCESS_SHOW_OUTAGE_NOTIFICATIONS, true)
  @get:Rule val brandingFlagRule = FlagRule(StudioFlags.DIRECT_ACCESS_CLOUD_BRANDING, false)

  private val enableBanner = MutableStateFlow(false)
  private val outageJson = MutableStateFlow("")
  private var fetchCount = 0

  private val ignoredIncident =
    """
    {
      "id" : "myId1",
      "begin" : "2025-09-08T20:00:00+00:00",
      "end" : "2025-07-20T17:50:00+00:00",
      "created" : "2025-09-08T21:02:51+00:00",
      "external_desc" : "Firebase Test Lab is experiencing elevated retry rate and error rate.",
      "severity" : "medium",
      "service_key" : "XAmF3juu1qZ8jNAVhv29",
      "service_name" : "Test Lab",
      "uri" : "incidents/N98oujPhm8JBUfeKyGi8"
    }
    """
      .trimIndent()

  private val incident1 =
    """
      {
        "id" : "myId1",
        "begin" : "2025-09-08T20:00:00+00:00",
        "created" : "2025-09-08T21:02:51+00:00",
        "external_desc" : "Firebase Test Lab is experiencing elevated retry rate and error rate.",
        "severity" : "medium",
        "service_key" : "$serviceKey",
        "service_name" : "Test Lab",
        "uri" : "incidents/uri1"
      }
    """
      .trimIndent()

  private val incident2 =
    """
      {
        "id" : "myId2",
        "begin" : "2025-09-08T20:00:00+00:00",
        "created" : "2025-09-08T21:02:51+00:00",
        "external_desc" : "Firebase test lab is experiencing service disruptions due to issues in downstream services.",
        "severity" : "severe",
        "service_key" : "$serviceKey",
        "service_name" : "Test Lab",
        "uri" : "incidents/uri2"
      }
    """
      .trimIndent()

  @Test
  fun enablesSingleBanner() = runTest {
    val bannersManager = createBannersManager(backgroundScope, "[$ignoredIncident, $incident1]")
    yieldUntil { bannersManager.banners.value.size == 1 }
    val banner = withContext(Dispatchers.EDT) { bannersManager.banners.value.first().createPanel() }
    assertThat(banner.text).contains("Firebase Test Lab is experiencing elevated retry rate and error rate.")
  }

  @Test
  fun enablesBanners() = runTest {
    val bannersManager = createBannersManager(backgroundScope, "[$incident1, $incident2]")
    yieldUntil { bannersManager.banners.value.size == 1 }
    val banner = withContext(Dispatchers.EDT) { bannersManager.banners.value.first().createPanel() }
    assertThat(banner.text).contains("There are 2 incidents affecting Device Streaming.")
  }

  @Test
  fun outageInformationUpdated() = runTest {
    val bannersManager = createBannersManager(backgroundScope, "[$ignoredIncident, $incident1]")
    yieldUntil { bannersManager.banners.value.size == 1 }
    val firstBanner = bannersManager.banners.value.first()
    assertThat(withContext(Dispatchers.EDT) { firstBanner.createPanel() }.text)
      .contains("Firebase Test Lab is experiencing elevated retry rate and error rate.")

    outageJson.value = "[$ignoredIncident, $incident2]"
    delay(FETCH_INTERVAL_MILLIS.milliseconds)
    yieldUntil { bannersManager.banners.value.firstOrNull().let { it != null && it != firstBanner } }
    assertThat(withContext(Dispatchers.EDT) { bannersManager.banners.value.first().createPanel() }.text)
      .contains("Firebase test lab is experiencing service disruptions due to issues in downstream services.")
  }

  @Test
  fun disablesOutageBannerWhenCloudBrandingEnabled() = runTest {
    StudioFlags.DIRECT_ACCESS_CLOUD_BRANDING.overrideForTest(true, projectRule.disposable)
    val bannersManager = createBannersManager(backgroundScope, "[$incident1]")
    delay(FETCH_INTERVAL_MILLIS.milliseconds)

    assertThat(fetchCount).isEqualTo(0)
    assertThat(bannersManager.banners.value).isEmpty()
  }

  @Test
  fun keepsDeprecationBannerWhenCloudBrandingEnabled() = runTest {
    StudioFlags.DIRECT_ACCESS_CLOUD_BRANDING.overrideForTest(true, projectRule.disposable)
    val deprecationData =
      MutableStateFlow(
        DevServicesDeprecationData(
          header = "",
          description = "Service deprecated",
          moreInfoUrl = "",
          showUpdateAction = false,
          status = DevServicesDeprecationStatus.DEPRECATED,
        )
      )
    val mockDeprecationState = mock<DirectAccessDeprecationState> { on { serviceDeprecationData } doReturn deprecationData }
    application.replaceService(DirectAccessDeprecationState::class.java, mockDeprecationState, projectRule.disposable)

    val bannersManager = createBannersManager(backgroundScope, "[$incident1]")
    delay(FETCH_INTERVAL_MILLIS.milliseconds)

    assertThat(fetchCount).isEqualTo(0)
    assertThat(bannersManager.banners.value).hasSize(1)
    val banner = withContext(Dispatchers.EDT) { bannersManager.banners.value.single().createPanel() }
    assertThat(banner).isInstanceOf(DirectAccessDeprecationBanner::class.java)
    assertThat(banner.text).contains("Service deprecated")
  }

  private fun createBannersManager(scope: CoroutineScope, initialOutageJson: String): DirectAccessBannersManager {
    outageJson.value = initialOutageJson
    enableBanner.value = true
    fetchCount = 0
    return DirectAccessBannersManager(projectRule.project, scope, enableBanner) {
      fetchCount++
      outageJson.value
    }
  }
}
