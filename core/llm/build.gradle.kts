plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    api(libs.kotlin.stdlib)
    api(project(":protocol"))
    api(libs.coroutines.core)
    implementation(platform(libs.langchain4j.bom))
    implementation(libs.langchain4j.core)
    implementation(libs.langchain4j.anthropic)
    implementation(libs.langchain4j.openai)
    implementation(libs.langchain4j.gemini)
    implementation(libs.langchain4j.ollama)
    implementation(libs.langchain4j.embeddings)
    implementation(libs.slf4j)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.coroutines.test)
    testRuntimeOnly(libs.junit.launcher)
}
