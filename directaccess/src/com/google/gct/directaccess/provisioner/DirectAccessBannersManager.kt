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
package com.google.gct.directaccess.provisioner

import com.android.annotations.concurrency.UiThread
import com.android.tools.idea.deviceprovisioner.NotificationBanner
import com.android.tools.idea.flags.StudioFlags
import com.android.tools.idea.gservices.DevServicesDeprecationData
import com.google.common.annotations.VisibleForTesting
import com.google.gct.directaccess.DirectAccessDeprecationState
import com.google.gct.directaccess.ui.DirectAccessDeprecationBanner
import com.google.gct.directaccess.ui.DirectAccessIncidentBanner
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.ui.EditorNotificationPanel
import java.io.IOException
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

val outageUrl = "https://${StudioFlags.DIRECT_ACCESS_SHOW_OUTAGE_NOTIFICATIONS_URL.get()}"
val serviceKey = StudioFlags.DIRECT_ACCESS_SHOW_OUTAGE_NOTIFICATIONS_SERVICE_KEY.get() ?: ""
private val incidentUrl = "$outageUrl/incidents.json"
@VisibleForTesting val FETCH_INTERVAL_MILLIS = TimeUnit.MINUTES.toMillis(20)

class DirectAccessBannersManager(
  project: Project,
  scope: CoroutineScope,
  enableBanner: Flow<Boolean>,
  outageJsonText: () -> String = { URL(incidentUrl).readText() },
) {

  val banners = MutableStateFlow(listOf<NotificationBanner>())
  private val mutex = Mutex(false)
  private var deprecationBanner: NotificationBanner? = null
  private var incidentBanner: NotificationBanner? = null

  init {
    scope.launch {
      enableBanner.distinctUntilChanged().collectLatest { enabled ->
        if (enabled) {
          // Update banners from deprecation data.
          launch {
            service<DirectAccessDeprecationState>().serviceDeprecationData.collect { data ->
              mutex.withLock {
                deprecationBanner = if (data.isSupported()) null else DeprecationBanner(project, data)
                banners.value = listOfNotNull(deprecationBanner, incidentBanner.takeIf { !data.isUnsupported() })
              }
            }
          }
          // Update banners from incidentUrl. Outage notifications come from the Firebase Test Lab
          // status dashboard, so disable them under the Google Cloud branding.
          if (StudioFlags.DIRECT_ACCESS_SHOW_OUTAGE_NOTIFICATIONS.get() && !StudioFlags.DIRECT_ACCESS_CLOUD_BRANDING.get()) {
            launch {
              while (coroutineContext.isActive) {
                try {
                  val incidents =
                    Gson().fromJson(outageJsonText(), JsonArray::class.java).filter { json ->
                      json is JsonObject && json["service_key"]?.asString == serviceKey && !json.has("end")
                    }
                  mutex.withLock {
                    incidentBanner = if (incidents.isEmpty()) null else IncidentBanner(incidents)
                    banners.value = listOfNotNull(deprecationBanner, incidentBanner)
                  }
                } catch (e: IOException) {
                  thisLogger().warn(e)
                }
                delay(FETCH_INTERVAL_MILLIS)
              }
            }
          }
        } else {
          mutex.withLock {
            deprecationBanner = null
            incidentBanner = null
            banners.value = listOf()
          }
        }
      }
    }
  }

  private data class DeprecationBanner(private val project: Project, private val data: DevServicesDeprecationData) : NotificationBanner {
    @UiThread override fun createPanel(): EditorNotificationPanel = DirectAccessDeprecationBanner(project, data)
  }

  private data class IncidentBanner(private val incidents: List<JsonElement>) : NotificationBanner {
    @UiThread override fun createPanel(): EditorNotificationPanel = DirectAccessIncidentBanner(incidents)
  }
}
