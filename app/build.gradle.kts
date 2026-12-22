import com.google.gms.googleservices.GoogleServicesPlugin.MissingGoogleServicesStrategy

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.secrets)
  alias(libs.plugins.google.services)
}

android {
  namespace = "com.example"
  compileSdk { version = release(37) { minorApiLevel = 0 } }

  defaultConfig {
    applicationId = "com.custom.autolink"
    minSdk = 26
    targetSdk = 28
    versionCode = 2
    versionName = "1.0"

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

    val authAssetsDir = (project.findProperty("DIPLAY_AUTH_ASSETS_DIR") as String?) ?: ""
    buildConfigField("String", "DIPLAY_AUTH_ASSETS_DIR", "\"${authAssetsDir.replace("\\", "\\\\").replace("\"", "\\\"")}\"")
    buildConfigField("boolean", "ENABLE_HOT_LOGS", "false")
    buildConfigField("String", "TARGET_BOARD", "\"Topway TS7 / Unisoc UIS8141E\"")
    buildConfigField("String", "MILESTONE_LABEL", "\"Release\"")

    // Portable ABIs for Unisoc UIS8141E / Topway TS7 (32-bit) and 64-bit boards/emulators.
    ndk {
      abiFilters += listOf("armeabi-v7a", "arm64-v8a")
    }

    val sdkRoot = System.getenv("ANDROID_SDK_ROOT") ?: System.getenv("ANDROID_HOME") ?: ""
    val hasLocalNdk = sdkRoot.isNotBlank() &&
      file("$sdkRoot/ndk").listFiles()?.isNotEmpty() == true &&
      file("$sdkRoot/cmake").listFiles()?.isNotEmpty() == true
    val enableNative = (project.findProperty("ENABLE_NATIVE_BUILD") as String?)?.toBoolean() ?: hasLocalNdk
    if (enableNative) {
      externalNativeBuild {
        cmake {
          cppFlags += listOf("-std=c++17")
          arguments += listOf("-DANDROID_STL=c++_shared", "-DANDROID_PLATFORM=android-26")
        }
      }
    }
  }

  // Do not remove or modify these signingConfigs. They are necessary for building, installing,
  // and updating Android apps in AI Studio.
  signingConfigs {
    create("release") {
      val keystorePath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks"
      storeFile = file(keystorePath)
      storePassword = System.getenv("STORE_PASSWORD")
      keyAlias = "upload"
      keyPassword = System.getenv("KEY_PASSWORD")
    }
    create("debugConfig") {
      storeFile = file("${rootDir}/debug.keystore")
      storePassword = "android"
      keyAlias = "androiddebugkey"
      keyPassword = "android"
    }
  }

  buildTypes {
    release {
      isCrunchPngs = false
      isMinifyEnabled = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("debugConfig")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  buildFeatures {
    compose = false
    buildConfig = true
  }
  val sdkRootGlobal = System.getenv("ANDROID_SDK_ROOT") ?: System.getenv("ANDROID_HOME") ?: ""
  val hasLocalNdkGlobal = sdkRootGlobal.isNotBlank() &&
    file("$sdkRootGlobal/ndk").listFiles()?.isNotEmpty() == true &&
    file("$sdkRootGlobal/cmake").listFiles()?.isNotEmpty() == true
  val enableNativeGlobal =
    (project.findProperty("ENABLE_NATIVE_BUILD") as String?)?.toBoolean() ?: hasLocalNdkGlobal
  if (enableNativeGlobal) {
    externalNativeBuild {
      cmake {
        path = file("src/main/cpp/CMakeLists.txt")
        version = "3.22.1"
      }
    }
  }
  testOptions { unitTests { isIncludeAndroidResources = true } }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
  packaging {
    resources {
      excludes += setOf(
        "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
        "META-INF/DEPENDENCIES",
        "META-INF/LICENSE*",
        "META-INF/NOTICE*"
      )
    }
  }
}

configurations.configureEach {
  if (name.endsWith("UnitTestRuntimeClasspath")) {
    exclude(group = "org.conscrypt", module = "conscrypt-android")
  }
}

// Configure the Secrets Gradle Plugin to use .env and .env.example files
// to match the convention used in Web projects.
secrets {
  propertiesFileName = ".env"
  defaultPropertiesFileName = ".env.example"
  ignoreList.add("FIREBASE_APPCHECK_DEBUG_TOKEN")
}

googleServices { missingGoogleServicesStrategy = MissingGoogleServicesStrategy.WARN }

// Some unused dependencies are commented out below instead of being removed.
// This makes it easy to add them back in the future if needed.
dependencies {
  implementation(libs.bouncycastle.prov)
  implementation(libs.bouncycastle.pkix)
  implementation(libs.jmdns)
  implementation(libs.dd.plist)
  implementation(libs.protobuf.java)
  implementation(libs.conscrypt.android)
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  testImplementation(libs.junit)
  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)
  androidTestImplementation(libs.androidx.espresso.core)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.runner)
}
