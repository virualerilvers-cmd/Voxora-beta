// Toolchain paling mutakhir (2026-12-23, atas perintah user):
// AGP 9.5.3 + built-in Kotlin 2.5.0 (classpath di bawah; plugin
// org.jetbrains.kotlin.android tidak lagi dipakai sejak AGP 9.0).
buildscript {
    dependencies {
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.5.0")
    }
}

plugins {
    id("com.android.application") version "9.5.3" apply false
}
