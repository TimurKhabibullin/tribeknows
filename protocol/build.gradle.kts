import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

// Модуль попадает внутрь плагина IDEA и работает со стандартной библиотекой Kotlin из IDE
// (в IDEA 2026.1 — версия 2.3), поэтому уровень языка и API ограничен.
kotlin {
    compilerOptions {
        apiVersion.set(KotlinVersion.KOTLIN_2_3)
        languageVersion.set(KotlinVersion.KOTLIN_2_3)
    }
}

dependencies {
    compileOnly(libs.kotlin.stdlib)
    api(libs.serialization.json)
    testImplementation(libs.kotlin.stdlib)
    testImplementation(libs.kotlin.test)
    testRuntimeOnly(libs.junit.launcher)
}
