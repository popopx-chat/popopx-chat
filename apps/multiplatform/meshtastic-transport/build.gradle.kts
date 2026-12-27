plugins {
  kotlin("multiplatform")
  id("com.android.library")
}

group = "chat.popopx"
version = extra["android.version_name"] as String

kotlin {
  androidTarget()
  jvm("desktop")
  applyDefaultHierarchyTemplate()
  sourceSets {
    val commonMain by getting {
      dependencies {
        api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.0")
        api("org.bouncycastle:bcprov-jdk18on:1.79")
      }
    }
    val commonTest by getting {
      dependencies {
        implementation(kotlin("test"))
        implementation(kotlin("test-junit"))
      }
    }
  }
}

android {
  namespace = "chat.popopx.meshtastic"
  compileSdk = 36
  sourceSets["main"].manifest.srcFile("src/androidMain/AndroidManifest.xml")
  defaultConfig {
    minSdk = 26
  }
  testOptions.targetSdk = 36
  lint.targetSdk = 36
}
