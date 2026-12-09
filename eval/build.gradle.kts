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

// Анализ сервиса на настоящей модели: ./gradlew :eval:analyzeBench --args="<папка> ollama:gemma3:4b [папка для заметок]"
tasks.register<JavaExec>("analyzeBench") {
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("dev.tribeknows.eval.AnalyzeBenchKt")
    jvmArgs("-Xmx3g")
    workingDir = rootProject.projectDir
}

// Поиск по коду: ./gradlew :eval:codeEval --args="<папка> <файл вопросов>"
tasks.register<JavaExec>("codeEval") {
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("dev.tribeknows.eval.CodeEvalKt")
    jvmArgs("-Xmx3g")
    workingDir = rootProject.projectDir
}

// Генерация на настоящей модели: ./gradlew :eval:genBench --args="<папка> TESTS <файл> ollama:gemma3:4b"
tasks.register<JavaExec>("genBench") {
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("dev.tribeknows.eval.GenBenchKt")
    jvmArgs("-Xmx3g")
    workingDir = rootProject.projectDir
}

// Компиляция и прохождение сгенерированных тестов (задача 3.10):
// ./gradlew :eval:genEval --args="<копия Maven-проекта> testdata/eval/petclinic-gen-classes.txt ollama:gemma3:4b <JAVA_HOME>"
tasks.register<JavaExec>("genEval") {
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("dev.tribeknows.eval.GenEvalKt")
    jvmArgs("-Xmx3g")
    workingDir = rootProject.projectDir
}

// Вопрос или просьба изменить код (задача 5.2): ./gradlew :eval:intentEval --args="ollama:qwen2.5-coder:7b"
tasks.register<JavaExec>("intentEval") {
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("dev.tribeknows.eval.IntentEvalKt")
    workingDir = rootProject.projectDir
}

// Одна просьба агенту на настоящей модели: ./gradlew :eval:agentBench --args="<папка> <просьба> ollama:qwen2.5-coder:7b"
tasks.register<JavaExec>("agentBench") {
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("dev.tribeknows.eval.AgentBenchKt")
    jvmArgs("-Xmx3g")
    workingDir = rootProject.projectDir
}
