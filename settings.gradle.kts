pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "tribeknows"

include(
    "protocol",
    "core:engine",
    "core:llm",
    "core:server",
    "plugin",
    "eval",
    "spikes",
)
