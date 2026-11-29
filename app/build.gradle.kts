plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The CI workflow passes -PppSdk=37 (or 36 if 37 isn't installable on the runner).
val ppSdk = (project.findProperty("ppSdk") as String?)?.toIntOrNull() ?: 36
// Every CI run gets a higher versionCode, so each APK installs over the previous one.
val runNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
val ppVersion = (project.findProperty("ppVersion") as String?) ?: "0.0"

android {
    namespace = "com.nickvm.pocketparrot"
    compileSdk = ppSdk

    defaultConfig {
        applicationId = "com.nickvm.pocketparrot"
        minSdk = 31
        targetSdk = ppSdk
        versionCode = runNumber
        versionName = "$ppVersion.$runNumber"
    }

    signingConfigs {
        // App-only key, committed on purpose (see README). Same key every build,
        // so Android accepts each new APK as an update.
        create("release") {
            storeFile = file("release.keystore")
            storePassword = "pocketparrot-public"
            keyAlias = "pocketparrot"
            keyPassword = "pocketparrot-public"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
