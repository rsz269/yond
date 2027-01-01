plugins {
    id("org.jetbrains.kotlin.multiplatform")
}

kotlin {
    linuxX64 {
        binaries.all { linkerOpts(rootProject.extra["opensslLinkerOpts"] as List<String>) }
        binaries.executable {
            baseName = "yond"
            entryPoint = "app.yond.cli.main"
        }
    }

    sourceSets {
        linuxX64Main.dependencies {
            implementation(project(":core"))
        }
        linuxX64Test.dependencies {
            implementation(kotlin("test"))
        }
    }
}
