plugins {
    id("com.android.application")
    // Kotlin: built-in AGP 9 (KGP 2.5.0 dari classpath root).
}

android {
    namespace = "com.reactivesticker.live"
    // SDK 36 = Android 16, sesuai HP target user; platform 37
    // belum tersedia di kanal stabil SDK manager (2026-12-23).
    compileSdk = 36

    defaultConfig {
        applicationId = "com.reactivesticker.live"
        // Full Tracking 2.0: MediaPipe terbaru mensyaratkan minSdk 28
        // (Android 9+). HP target user Android 16 / Dimensity 8400 /
        // RAM 12 GB, jadi jalur full dipilih atas izin user
        // 2026-12-23 (ukuran APK tidak dipermasalahkan).
        minSdk = 28
        targetSdk = 36
        versionCode = 34
        versionName = "2.6.7-voxora-mic-paksa-mati"
    }

    signingConfigs {
        getByName("debug") {
            // Kunci tetap di proyek: jangan sampai keganti saat
            // VM restart, Android menolak update beda tanda tangan.
            storeFile = file("../voxora-debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        jniLibs {
            // Native lib MediaPipe/CameraX tidak di-strip ulang;
            // useLegacyPackaging false = .so diekstrak modern dan
            // selaras 16 KB page size di Android 15/16.
            useLegacyPackaging = false
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    // MediaPipe Face Landmarker terbaru (478 landmark + 52
    // blendshape, model assets/face_landmarker.task 3,76 MB
    // FaceMesh-V2, on-device, offline).
    implementation("com.google.mediapipe:tasks-vision:1.5.0")

    // CameraX terbaru: ImageAnalysis RGBA_8888 + rotasi resmi +
    // backpressure KEEP_ONLY_LATEST menggantikan Camera2 manual
    // (sumber bug rotasi/stride/buffer di pipeline lama).
    val camerax = "1.6.2"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
}
