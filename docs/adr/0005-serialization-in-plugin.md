# 0005. `kotlinx.serialization` inside the plugin

## Question

An IDEA plugin may not bring its own copies of the Kotlin standard library and coroutines. The `protocol` module is shared by the core and the plugin and uses `kotlinx.serialization`. Will it conflict with the IDE?

## Check

- IDEA 2026.1 has its own copy of the library (`lib/intellij.libraries.kotlinx.serialization.json.jar`).
- The plugin ships its own: `kotlinx-serialization-core` and `-json` 1.11.0 in the plugin's `lib` directory. The standard library and coroutines are excluded from the distribution.
- The `protocol` and `plugin` modules are built with Kotlin language and API level 2.3 — the version bundled in IDEA 2026.1.
- A run in a real IDEA 2026.1 (`runIde`): the plugin read `core.json`, started the core and parsed the `/health` response. No class loading errors in the IDE log.

## Decision

Keep our own copy of `kotlinx.serialization` in the plugin. Coroutines come only from the IDE; the HTTP client is `java.net.http`.

## Not verified

Live runs in IDEA 2026.2 and 2026.3 (see [0001](0001-ide-versions.md)).
