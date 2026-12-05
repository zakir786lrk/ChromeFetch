plugins {
  id("com.android.application")
  id("org.jetbrains.kotlin.plugin.compose")
}

android {
  compileSdk {
    version = release(37)
  }
  namespace = "com.zakir.chromefetch"

  defaultConfig {
    applicationId = "com.zakir.chromefetch"
    minSdk = 28
    targetSdk = 35
    versionCode = 3
    versionName = "1.0.2"

    ndk { abiFilters += "arm64-v8a" }
  }

  buildFeatures {
    buildConfig = true
    compose = true
  }

  buildTypes {
    release {
      isShrinkResources = true
      isMinifyEnabled = true
      proguardFiles("proguard-rules.pro")
    }
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
  }

  lint {
    disable +=
        listOf(
            "Internationalization",
            "UnsafeIntentLaunch",
            "UnspecifiedRegisterReceiverFlag",
            "Usability:Icons",
        )
  }

  testOptions {
    unitTests {
      isReturnDefaultValues = true
    }
  }
}

dependencies {
  compileOnly("io.github.libxposed:api:102.0.0")

  val composeBom = platform("androidx.compose:compose-bom:2025.06.01")
  implementation(composeBom)
  implementation("androidx.compose.ui:ui")
  implementation("androidx.compose.foundation:foundation")
  implementation("androidx.compose.material3:material3")
  implementation("androidx.compose.material:material-icons-core")
  implementation("androidx.activity:activity-compose:1.10.1")
  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
  implementation("com.squareup.okhttp3:okhttp:5.1.0")

  // Tug open-source multi-connection HTTP engine & SQLite store (Apache-2.0)
  implementation("cc.nanio:tug-engine-core:1.0.1")
  implementation("cc.nanio:tug-http:1.0.1")
  implementation("cc.nanio:tug-http-okhttp:1.0.1")
  implementation("cc.nanio:tug-store-sqlite:1.0.1")

  testImplementation("junit:junit:4.13.2")
  testImplementation("org.json:json:20240303")
  testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}
