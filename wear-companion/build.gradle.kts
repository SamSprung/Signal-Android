import java.util.Properties

/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

plugins {
  id("signal-sample-app")
  alias(libs.plugins.compose.compiler)
}

android {
  namespace = "org.thoughtcrime.securesms.wear"

  defaultConfig {
    // The companion is installed on a separate device, where it can share Signal's package name.
    // A shared package and signing certificate let the phone and watch use the Wear Data Layer.
    applicationId = "org.thoughtcrime.securesms"
  }

  // Keep debug signatures aligned with the phone app so paired debug builds can exchange messages.
  val debugKeyFile = rootProject.file("keystore.debug.properties")
  if (debugKeyFile.exists()) {
    val debugKeyProperties = Properties().apply { debugKeyFile.inputStream().use(::load) }
    signingConfigs.getByName("debug").apply {
      storeFile = rootProject.file(debugKeyProperties.getProperty("storeFile"))
      storePassword = debugKeyProperties.getProperty("storePassword")
      keyAlias = debugKeyProperties.getProperty("keyAlias")
      keyPassword = debugKeyProperties.getProperty("keyPassword")
    }
  }
}

dependencies {
  implementation(project(":lib:wear-protocol"))
  implementation(platform(libs.androidx.compose.bom))
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.material.icons.extended)
  implementation(libs.androidx.compose.ui)
  implementation(libs.kotlinx.coroutines.play.services)
  implementation("com.google.android.gms:play-services-wearable:20.0.1")
}
