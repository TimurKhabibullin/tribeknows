plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

// Стенд оценки качества поиска (задача 1.10). Запуск:
//   ./gradlew :eval:run --args="multilingual-e5-small multilingual-e5-base"
// Встроенные модели скачиваются в ~/.tribe/models (тот же каталог, что у ядра).
dependencies {
    implementation(project(":core:engine"))
    implementation(libs.logback)
}

application {
    mainClass.set("dev.tribeknows.eval.EvalKt")
    applicationDefaultJvmArgs = listOf("-Xmx3g")
}

tasks.named<JavaExec>("run") {
    workingDir = rootProject.projectDir
    systemProperty("tribe.eval.data", rootProject.file("testdata/eval").absolutePath)
    systemProperty("tribe.eval.out", layout.buildDirectory.dir("eval").get().asFile.absolutePath)
}

// Замер индекса кода: ./gradlew :eval:codeBench --args="<папка> [запрос…]"
tasks.register<JavaExec>("codeBench") {
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("dev.tribeknows.eval.CodeBenchKt")
    jvmArgs("-Xmx3g")
    workingDir = rootProject.projectDir
}
