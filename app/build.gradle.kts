plugins {
    id("com.android.application")
}

android {
    namespace = "app.yond"
    compileSdk = 37

    defaultConfig {
        applicationId = "app.yond"
        minSdk = 26
        targetSdk = 36 // 37 adds a runtime permission for reaching servers on the local network
        versionCode = 1
        versionName = "0.1.0"
        androidResources.localeFilters += listOf("en")
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug" // installs next to a release build
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            // Sideloading for now: signed with the debug key.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Every dependency here costs APK size and startup time; see README.md before adding one.
dependencies {
    implementation("androidx.core:core:1.20.0")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("com.squareup.okhttp3:okhttp:5.5.1") // Android has no WebSocket client of its own

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver3:5.5.1")
    testImplementation("org.json:json:20250517") // the SDK's copy is a stub in unit tests
}
