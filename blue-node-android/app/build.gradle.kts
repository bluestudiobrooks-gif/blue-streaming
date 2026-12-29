// build.gradle.kts (App) — Armadura de compilación de Blue Node.
//
// Empaqueta el asalto móvil: Jetpack Compose (HUD del Reportero y UI Táctica),
// CameraX (lente → encoder y escáner), ML Kit (lectura del QR del Hub),
// Coroutines (StateBus reactivo) y el motor nativo libsrtla_node.so vía
// externalNativeBuild → CMakeLists.txt.
//
// Autocontenido a propósito: las versiones van inline (sin version-catalog)
// para que este archivo + el AndroidManifest basten, sumando solo el
// settings.gradle.kts raíz y el wrapper estándar. Kotlin 2.0 trae el
// compilador de Compose como plugin, así que no se fija a mano.

plugins {
    id("com.android.application") version "8.5.2"
    id("org.jetbrains.kotlin.android") version "2.0.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21"
}

android {
    namespace = "com.bluestudio.bluenode"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.bluestudio.bluenode"
        minSdk = 26          // NotificationChannel + foregroundServiceType estables.
        targetSdk = 34       // FOREGROUND_SERVICE_CAMERA (Android 14) es API 34.
        versionCode = 1
        versionName = "1.0"

        // Solo las ABIs reales de teléfono: el bonding nativo no corre en x86.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }

        // El motor SRTLA es C++17; pasa la flag al toolchain del NDK.
        externalNativeBuild {
            cmake { cppFlags += "-std=c++17" }
        }
    }

    // El puente JNI: compila app/src/main/cpp/CMakeLists.txt → libsrtla_node.so,
    // que SrtlaNative.kt carga con System.loadLibrary("srtla_node").
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    // ── Núcleo Android + ciclo de vida (StateBus se colecta con lifecycle) ──
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")

    // ── Jetpack Compose vía BOM: una sola versión gobierna todo el stack ──
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")

    // ── CameraX: lente del Reportero + visor del escáner QR ──
    implementation("androidx.camera:camera-core:1.4.0")
    implementation("androidx.camera:camera-camera2:1.4.0")
    implementation("androidx.camera:camera-lifecycle:1.4.0")
    implementation("androidx.camera:camera-view:1.4.0")

    // ── ML Kit on-device: lectura de QR sin red ──
    implementation("com.google.mlkit:barcode-scanning:17.3.0")

    // ── Coroutines: flows del StateBus y bucles de control ──
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // ── Cliente ICE: WSS al Rendezvous. OkHttp trae WebSocket sobre TLS con
    //    reconexión barata; Android no expone java.net.http, así que es la
    //    elección pragmática para la señalización del túnel soberano.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    debugImplementation("androidx.compose.ui:ui-tooling")
}
