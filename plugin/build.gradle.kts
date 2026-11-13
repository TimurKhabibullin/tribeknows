import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.intellij.platform.gradle.tasks.PrepareSandboxTask
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.intellij.platform)
}

repositories {
    intellijPlatform {
        defaultRepositories()
    }
}

// JAR-файлы ядра. Ядро — отдельный процесс со своими библиотеками,
// в путь классов плагина они не попадают.
val coreDist: Configuration = configurations.create("coreDist") {
    isCanBeConsumed = false
    isCanBeResolved = true
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
        attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
    }
}

// Стандартная библиотека Kotlin и корутины берутся из IDE: свои копии плагину запрещены
configurations.matching { it.name == "runtimeClasspath" || it.name == "implementation" }.configureEach {
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core")
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-core-jvm")
}

dependencies {
    intellijPlatform {
        intellijIdea(providers.gradleProperty("tribe.ideVersion").orElse("2026.1"))
        testFramework(TestFrameworkType.Platform)
    }
    implementation(project(":protocol"))
    coreDist(project(":core:server"))

    testImplementation(libs.kotlin.test)
    testRuntimeOnly(libs.junit.launcher)
    testRuntimeOnly("junit:junit:4.13.2")
}

kotlin {
    compilerOptions {
        // В IDEA 2026.1 встроен Kotlin 2.3
        apiVersion.set(KotlinVersion.KOTLIN_2_3)
        languageVersion.set(KotlinVersion.KOTLIN_2_3)
    }
}

intellijPlatform {
    // Имя каталога плагина в IDE и имя архива
    projectName = "TribeKnows"
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "261"
            untilBuild = "263.*"
        }
    }
    pluginVerification {
        ides {
            // Края поддерживаемого диапазона. Значение можно переопределить: -Ptribe.verifyIde=2026.2
            create(org.jetbrains.intellij.platform.gradle.IntelliJPlatformType.IntellijIdea, providers.gradleProperty("tribe.verifyIde").orElse("2026.3"))
        }
    }
}

val coreLibDir = layout.buildDirectory.dir("core-lib")

// Каталог с JAR-файлами ядра: без объединения в один файл, иначе ломаются META-INF/services
val assembleCore = tasks.register<Sync>("assembleCore") {
    from(coreDist)
    into(coreLibDir)
}

tasks {
    runIde {
        // Для ручной и автоматической проверки: отдельный каталог данных и проект без вопроса о доверии
        providers.gradleProperty("tribe.runHome").orNull?.let { jvmArgs("-Dtribe.home=$it", "-Didea.trust.all.projects=true") }
    }

    // У каждой задачи запуска (runIde, test, buildPlugin) своя песочница — ядро нужно во всех
    withType<PrepareSandboxTask>().configureEach {
        from(assembleCore) {
            into(pluginName.map { "$it/core/lib" })
        }
    }

    test {
        dependsOn(assembleCore)
        systemProperty("tribe.test.coreLib", coreLibDir.get().asFile.absolutePath)
        systemProperty("tribe.test.version", project.version.toString())
    }
}
