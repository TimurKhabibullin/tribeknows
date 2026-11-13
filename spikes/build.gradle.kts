plugins {
    alias(libs.plugins.kotlin.jvm)
}

// Прототипы для проверки технических рисков (задача 0.7 плана). В поставку не входят.
// Результаты записаны в docs/adr/. В CI выполняются на трёх ОС — так проверяется
// загрузка нативных библиотек (ONNX Runtime, tree-sitter, SQLite).
dependencies {
    testImplementation(libs.kotlin.stdlib)
    testImplementation(libs.kotlin.test)
    testRuntimeOnly(libs.junit.launcher)

    testImplementation("org.apache.lucene:lucene-core:10.6.0")
    testImplementation("org.apache.lucene:lucene-analysis-common:10.6.0")
    testImplementation("org.apache.lucene:lucene-queryparser:10.6.0")
    testImplementation("dev.langchain4j:langchain4j-embeddings-e5-small-v2-q:1.23.0-beta33")
    testImplementation("io.github.bonede:tree-sitter:0.26.6")
    testImplementation("io.github.bonede:tree-sitter-java:0.23.5")
    testImplementation("io.github.bonede:tree-sitter-kotlin:0.3.8.1")
    testImplementation("org.xerial:sqlite-jdbc:3.54.1.0")
}

tasks.test {
    // Замеры печатаются в отчёт и в консоль
    testLogging {
        showStandardStreams = true
    }
    maxHeapSize = "2g"
    // Lucene использует векторные инструкции через инкубационный модуль, если он доступен
    jvmArgs("--add-modules", "jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED")
}
