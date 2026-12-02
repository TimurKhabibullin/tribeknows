# Contributing to TribeKnows

Thanks for taking a look. TribeKnows is a young project, so issues with ideas, bug reports and measurements on your own code bases are as welcome as pull requests.

## Building and testing

```bash
./gradlew build                      # everything
./gradlew :core:engine:test          # the engine alone, the fastest feedback loop
./gradlew :plugin:runIde             # a sandbox IDE with the plugin
```

JDK 21 is required; Gradle downloads one if needed. Some tests use Spring PetClinic Microservices and are skipped until you run `testdata/fetch-external.sh`.

## Guidelines

- **Measure changes to search, chunking or generation.** The benches in `eval/` exist for this; put the before and after numbers in the pull request. A decision that changes behaviour noticeably deserves a short ADR in `docs/adr/`.
- **Keep the plugin thin.** Logic goes into `core/engine`; the plugin depends only on `protocol` and may not bundle its own Kotlin coroutines.
- **Nothing leaves the machine by surprise.** Anything that sends code or documents to a cloud provider must respect the project's "local models only" mode.
- **Tests come with the change.** Engine code has unit tests with deterministic LLM and embedding stubs (`TestSupport.kt`); follow the existing ones.
- Kotlin code follows the official Kotlin style (`kotlin.code.style=official`).

## Reporting a security issue

Please do not open a public issue for a vulnerability. Use GitHub's private vulnerability reporting for this repository instead.

## License

By contributing you agree that your contributions are licensed under the [Apache License 2.0](LICENSE).
