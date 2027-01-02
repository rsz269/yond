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
        // Goes up with every commit, so that one can tell on the phone which build it has.
        versionCode = providers.exec { commandLine("git", "rev-list", "--count", "HEAD") }.standardOutput.asText.get().trim().toInt()
        versionName = "0.1.$versionCode"
        androidResources.localeFilters += listOf("en", "pl", "de", "fr", "es")
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug" // installs next to a release build
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "rules.pro")
            // Sideloading for now: signed with the debug key.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    testOptions.unitTests.isIncludeAndroidResources = true

    packaging.resources.excludes += listOf("DebugProbesKt.bin", "META-INF/*.version", "META-INF/**/*.kotlin_module", "kotlin/**")

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// app-release-123.apk: a new name each time, so that a phone that downloads it cannot mix it up with an older one.
androidComponents.onVariants { variant ->
    variant.outputs.forEach { it.outputFileName.set(it.versionCode.map { code -> "app-${variant.name}-$code.apk" }) }
}

// Every dependency here costs APK size and startup time; see README.md before adding one.
dependencies {
    implementation("androidx.core:core:1.20.0")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.2.0")
    implementation(project(":core"))
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0") // the scanner itself is part of Google Play services

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18") // the screens, without a device
}

tasks.withType<Test>().configureEach {
    // The tests run the real daemon, with a fake agent.
    inputs.dir(rootProject.file("backend/src")).withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("backend", rootProject.file("backend").path)
    maxHeapSize = "1g"
}
