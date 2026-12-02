# 0001. Running on IDEA 2026.1–2026.3

## Question

The plugin declares support for builds 261–263.*. IDEA 2026.1 runs on Java 21 and Kotlin 2.3; 2026.2 and later run on Java 25. Do the plugin and the core start at both ends of the range?

## Check

**IDEA 2026.1 (build 261.22158.277) — verified.**

- The plugin builds and passes its tests on this version.
- Live run (`./gradlew :plugin:runIde`): when a project opened, the plugin started the core on the IDE's own runtime (JBR, `java -cp <plugin>/core/lib/*`), and the core answered `/health`.
- After the IDE exited, the core kept running and answering; on `/shutdown` it exited and removed `core.json`.
- Building the settings index (`buildSearchableOptions`) loads the plugin into the IDE without errors.

**IDEA 2026.3 — not verified.** The plugin verifier (`./gradlew :plugin:verifyPlugin`) downloaded the IDE but did not reach a result: it tried to fetch unrelated plugins from the Marketplace to resolve dependencies and timed out (5 minutes each).

## Bug found

The first live run showed something the tests had not: the core directory did not reach the `runIde` sandbox. Each run task has its own sandbox, and the core was copied into only one of them. Fixed: the core is added to every `PrepareSandboxTask`.

## Decision

- Java 21 bytecode and Kotlin 2.3 API level — the lower bound of the range.
- The core runs on the IDE's runtime and needs no separate Java install.

## To do

- Rerun `verifyPlugin` for 2026.3 with stable Marketplace access, or run it manually: `./gradlew :plugin:runIde -Ptribe.ideVersion=2026.3`.
- Check the chat window, the settings page and the status bar indicator by eye: only the core start-up was checked automatically, not the UI.
