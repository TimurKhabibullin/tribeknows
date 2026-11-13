plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(libs.kotlin.stdlib)
    api(project(":protocol"))
    api(project(":core:llm"))
    api(libs.coroutines.core)
    implementation(libs.kaml)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.coroutines.test)
    testRuntimeOnly(libs.junit.launcher)
}
