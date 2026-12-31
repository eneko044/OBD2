plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.eneko.toledoobd"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.eneko.toledoobd"
        minSdk = 26
        targetSdk = 35
        versionCode = 28
        versionName = "3.0.1"
    }

    signingConfigs {
        // Clave de firma propia de la app (uso personal). Mantenerla hace que
        // futuras versiones se instalen encima sin desinstalar.
        create("release") {
            storeFile = file("toledo-release.jks")
            storePassword = "toledo1.9tdi"
            keyAlias = "toledo"
            keyPassword = "toledo1.9tdi"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            applicationIdSuffix = ".debug"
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
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    // Tarjeta de "lo que suena" en Android Auto con el consumo
    implementation("androidx.media:media:1.7.0")
    // Saber si el móvil está conectado a Android Auto
    implementation("androidx.car.app:app:1.4.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
}
