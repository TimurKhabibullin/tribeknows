plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

dependencies {
    implementation(project(":core:engine"))
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.serialization.json)
    implementation(libs.logback)
    implementation(libs.mcp.server)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.coroutines.test)
    testRuntimeOnly(libs.junit.launcher)
}

application {
    mainClass.set("dev.tribeknows.server.MainKt")
    applicationName = "tribe"
}

// Версия ядра, которую плагин сверяет со своей
val generateVersion = tasks.register("generateVersion") {
    val out = layout.buildDirectory.dir("generated/version")
    val v = project.version.toString()
    inputs.property("version", v)
    outputs.dir(out)
    doLast {
        val f = out.get().file("tribe-version.txt").asFile
        f.parentFile.mkdirs()
        f.writeText(v)
    }
}
sourceSets.main { resources.srcDir(generateVersion) }

tasks.test {
    systemProperty("tribe.testdata", rootProject.file("testdata").absolutePath)
}
