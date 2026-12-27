plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The release workflow passes the commit SHA and run number. Local builds use
// the defaults and never ask for an update.
val snapbridgeBuildId = providers.gradleProperty("snapbridgeBuildId")
    .orNull?.trim().orEmpty().ifEmpty { "dev" }
val snapbridgeVersionCode = providers.gradleProperty("snapbridgeVersionCode")
    .orNull?.toIntOrNull() ?: 5
val snapbridgeVersionName = "1.6"

android {
    namespace = "com.snapbridge.shutter"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.snapbridge.shutter"
        minSdk = 26
        targetSdk = 35
        versionCode = maxOf(5, snapbridgeVersionCode)
        versionName = snapbridgeVersionName
        resValue("string", "build_id", snapbridgeBuildId)
        resValue("string", "app_version", snapbridgeVersionName)
    }

    signingConfigs {
        create("release") {
            val store = rootProject.file("signing/snapbridge.p12")
            if (store.exists()) {
                storeFile = store
                storePassword = "snapbridge"
                keyAlias = "snapbridge"
                keyPassword = "snapbridge"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // All release APKs use the same key, so an update installs over the
            // old app. The workflow builds signing/snapbridge.p12 from the key
            // and certificate in signing/ before the build.
            if (rootProject.file("signing/snapbridge.p12").exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-ktx:1.9.3")

    val cameraXVersion = "1.4.1"
    implementation("androidx.camera:camera-camera2:$cameraXVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraXVersion")
    implementation("androidx.camera:camera-view:$cameraXVersion")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
