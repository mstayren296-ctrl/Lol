plugins {
  id("com.android.application")
  id("org.jetbrains.kotlin.android")
}

android {
  namespace = "com.example"
  compileSdk = 34

  defaultConfig {
    applicationId = "com.aistudio.apkextractor.qkxmvz"
    minSdk = 24
    targetSdk = 34
    versionCode = 2
    versionName = "2.0"

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
  }

  lint {
    abortOnError = false
    checkReleaseBuilds = false
  }

  // Do not remove or modify these signingConfigs. They are necessary for building, installing,
  // and updating Android apps in AI Studio.
  signingConfigs {
    create("release") {
      val keystorePath = System.getenv("KEYSTORE_PATH")
        ?: (project.findProperty("KEYSTORE_PATH") as? String)
        ?: "${rootDir}/my-upload-key.jks"
      val keystoreFile = file(keystorePath)
      val storePass = System.getenv("STORE_PASSWORD")
        ?: (project.findProperty("STORE_PASSWORD") as? String)
        ?: System.getenv("KEYSTORE_PASSWORD")
        ?: "android"
      val keyPass = System.getenv("KEY_PASSWORD")
        ?: (project.findProperty("KEY_PASSWORD") as? String)
        ?: System.getenv("KEY_STORE_PASSWORD")
        ?: storePass
      val alias = System.getenv("KEY_ALIAS")
        ?: (project.findProperty("KEY_ALIAS") as? String)
        ?: "upload"

      if (keystoreFile.exists()) {
        storeFile = keystoreFile
        storePassword = storePass
        keyAlias = alias
        keyPassword = keyPass
      } else {
        storeFile = file("${rootDir}/debug.keystore")
        storePassword = "android"
        keyAlias = "androiddebugkey"
        keyPassword = "android"
      }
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
      isShrinkResources = false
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
    isCoreLibraryDesugaringEnabled = true
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }

  kotlinOptions {
    jvmTarget = "17"
  }

  packaging {
    resources {
      excludes += setOf(
        "META-INF/INDEX.LIST",
        "META-INF/DEPENDENCIES",
        "META-INF/LICENSE",
        "META-INF/LICENSE.txt",
        "META-INF/NOTICE",
        "META-INF/NOTICE.txt",
        "META-INF/*.SF",
        "META-INF/*.DSA",
        "META-INF/*.RSA",
        "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
      )
    }
  }

  buildFeatures {
    compose = false
    viewBinding = true
    buildConfig = true
    aidl = true
  }

  testOptions {
    unitTests {
      isIncludeAndroidResources = true
    }
  }

  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
}

configurations.configureEach {
  resolutionStrategy.eachDependency {
    if (requested.group == "org.jetbrains.kotlin" && requested.name.startsWith("kotlin-stdlib")) {
      useVersion("1.9.24")
      because("Keep Kotlin stdlib aligned with Kotlin 1.9.24 compiler and AGP 8.5.2")
    }
  }
}

dependencies {
  implementation(platform("org.jetbrains.kotlin:kotlin-bom:1.9.24"))
  coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")

  implementation("androidx.core:core-ktx:1.13.1")
  implementation("androidx.appcompat:appcompat:1.7.0")
  implementation("androidx.activity:activity-ktx:1.9.2")
  implementation("androidx.constraintlayout:constraintlayout:2.1.4")
  implementation("androidx.coordinatorlayout:coordinatorlayout:1.2.0")
  implementation("androidx.recyclerview:recyclerview:1.3.2")
  implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
  implementation("com.google.android.material:material:1.12.0")

  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")

  implementation("io.github.Rosemoe.sora-editor:editor:0.23.4")
  implementation("com.android.tools.build:apksig:8.5.2")
  implementation("com.android.tools.smali:smali-dexlib2:3.0.10")
  implementation("com.android.tools.smali:smali-baksmali:3.0.10")
  implementation("com.android.tools.smali:smali:3.0.10")
  implementation("io.github.reandroid:ARSCLib:1.4.0")
  implementation("org.bouncycastle:bcpkix-jdk18on:1.78.1")
  implementation("org.benf:cfr:0.152")
  implementation("de.femtopedia.dex2jar:dex-translator:2.4.39")

  // V2.0 VIP-grade open-source libraries
  implementation("dev.rikka.shizuku:api:13.1.5")
  implementation("dev.rikka.shizuku:provider:13.1.5")
  implementation("com.github.topjohnwu.libsu:core:5.2.2")
  implementation("com.google.mlkit:translate:17.0.3")
  implementation("com.squareup.okhttp3:okhttp:4.12.0")
  implementation("org.nanohttpd:nanohttpd:2.3.1")
  implementation("androidx.biometric:biometric:1.2.0-alpha05")

  testImplementation("junit:junit:4.13.2")
}
