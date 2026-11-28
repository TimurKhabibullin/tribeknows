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
    implementation(libs.sqlite)
    implementation(libs.lucene.core)
    implementation(libs.lucene.analysis.common)
    implementation(libs.lucene.queryparser)
    implementation(libs.tika.core)
    implementation(libs.tika.parsers)
    implementation(libs.jsoup)
    implementation(libs.ddplist)
    implementation(libs.treesitter)
    implementation(libs.treesitter.java)
    implementation(libs.treesitter.kotlin)
    implementation(libs.slf4j)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.coroutines.test)
    testRuntimeOnly(libs.junit.launcher)
    testRuntimeOnly(libs.logback)
}

tasks.test {
    systemProperty("tribe.testdata", rootProject.file("testdata").absolutePath)
}
