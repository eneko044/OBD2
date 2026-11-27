import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Núcleo de cálculo del banco de potencia: Kotlin puro (sin Android), para poder probarlo
// en el ordenador con datos simulados y reutilizarlo para analizar informes exportados.
plugins {
    id("org.jetbrains.kotlin.jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    testImplementation("junit:junit:4.13.2")
}
