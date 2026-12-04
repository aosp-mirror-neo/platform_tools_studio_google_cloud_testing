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
package com.google.gct.directaccess

import com.android.tools.idea.flags.StudioFlags
import com.google.gct.login2.LoginFeature
import com.google.gct.login2.OAuthScope

// This login feature is only meant for showing integration in the Settings page.
class DeviceStreamingLoginFeature : LoginFeature {
  override val key: String = "Android Device Streaming"

  override val title: String = "Android Device Streaming"

  override val description: String = "Stream and test your app on real Android devices using Google Cloud."

  override val infoUrl: String = "https://console.cloud.google.com"

  override val infoUrlDisplayText: String = "Go to Google Cloud Console"

  override val permissionInfoUrl: String = "https://d.android.com/r/studio-ui/sign-in/permissions"

  override val oAuthScopes: Collection<OAuthScope> = listOf(OAuthScope.Flexible)

  override val isAvailable: Boolean
    get() = StudioFlags.DIRECT_ACCESS_CLOUD_BRANDING.get()
}
