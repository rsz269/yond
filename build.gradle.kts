plugins {
    id("com.android.application") version "9.5.3" apply false // brings its own Kotlin
    id("org.jetbrains.kotlin.multiplatform") version "2.5.0" apply false
}

// For :core and :cli. By path: adding the system's library folder to the search path would mix its libc with Kotlin's own.
extra["opensslLinkerOpts"] = listOf("/usr/lib/x86_64-linux-gnu", "/usr/lib64", "/usr/lib").map(::File)
    .firstOrNull { File(it, "libssl.so.3").exists() }
    ?.let { listOf("$it/libssl.so.3", "$it/libcrypto.so.3", "--allow-shlib-undefined") }
    ?: emptyList<String>() // linking will fail for want of OpenSSL 3; the Android app does not need it
