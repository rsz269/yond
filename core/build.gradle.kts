import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.multiplatform")
}

kotlin {
    jvm { // for Android
        compilerOptions.jvmTarget = JvmTarget.JVM_17
    }
    linuxX64 {
        compilations["main"].cinterops.create("openssl")
        binaries.all { linkerOpts(rootProject.extra["opensslLinkerOpts"] as List<String>) }
    }

    sourceSets {
        // The Android app carries whatever is added here.
        commonMain.dependencies {
            api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
            api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

tasks.named<Test>("jvmTest") {
    // DaemonTest runs the real daemon.
    inputs.dir(rootProject.file("backend/src")).withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("backend", rootProject.file("backend").path)
}
