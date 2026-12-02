# 0009. Service analysis and notes

## Question

How to produce seven notes about a service (FR-3.2) where every statement is backed by a code link (FR-3.3), so that it works on a local model with a small context (FR-3.6) and does not overwrite manual edits (FR-3.5)?

## Decision

**Facts without a model.** Before calling the model, the core collects everything that can be computed:
- build files: dependencies with versions from Gradle and the `libs.versions.toml` catalog and from Maven; Java, Kotlin and Spring Boot versions;
- technologies from dependencies and imports;
- packages and types by kind;
- HTTP endpoints with paths, message handlers with topics, scheduled jobs;
- configuration, migrations, test techniques (`@WebMvcTest`, `MockitoExtension`, MockK, etc.).

Classes are ranked by the number of files referring to them, as in Aider's repo map. Samples for the model are chosen by rank. The model gets the facts ready-made and generalizes them rather than searching itself.

**Parts sized for the model's context.** The request budget is derived from the analysis model's context: 16k tokens for a local model, at most 24k input tokens for a cloud one. Class headers (signatures without bodies) are packed into parts, and one or two of the most used files are added to each part in full. The model writes a summary of each part. Then there is one request per note, each with its own material:
- the domain model — entities and migrations;
- tests — a variety of tests;
- integrations — clients, listeners and configuration, and so on.

For Ollama, `num_ctx` is passed explicitly: without it Ollama silently truncates the request to its default.

**Link checks.** The model puts a file path after each item. The core checks every path against the service's file list:
- an incomplete path is completed by file name if the name is unique;
- a line where every link points to a non-existent file is removed;
- existing paths become Markdown links relative to `.tribe/`.

**Protecting edits.** The first line of a note is a service comment with the model, the date and a hash of the text. If the text does not match the hash, or there is no header, a person edited the note. The new version then goes to `.tribe/.proposed/`, and the plugin shows a diff with "Accept" and "Keep mine" buttons. The service folder is not indexed.

**Security.** Values of parameters with `password`, `secret`, `token` or `key` in the name are replaced with `***` before they reach the model. Before the run the user sees the volume, the model and a warning if code will go to a cloud provider. A project can be switched to "local models only": cloud chat, analysis and embeddings are then forbidden for it.

## Check on a real service

`./gradlew :eval:analyzeBench --args="<folder> ollama:gemma3:4b"`, MacBook Pro M1 Pro, 16 GB.

| Service | Files / lines | Requests | Tokens in / out | Time | Statements removed | Links in notes | Broken links |
|---|---|---|---|---|---|---|---|
| `testdata/code/shop-orders` | 24 / 654 | 8 | 22k / 6k | 190 s | 0 | — | 0 |
| PetClinic `customers-service` | 34 / 1k | 8 | 29k / 8k | 264 s | 3 | 56 | 0 |

Facts for a Maven module take the parent `pom.xml` into account: Spring Boot 4.1.2 and Java 17, all 8 endpoints with paths.

The notes from a 4B-parameter model are essentially correct but have flaws:
- **Errors in details:** the `PetType` entity is called an enum in one place.
- **Not every item has a link:** "Accepted approaches" has five for the whole note. A weak model meets the FR-3.3 requirement "every statement with a link" only partly. The core only guarantees that links point to existing files.
- **Libraries from dependencies were attributed to tests** (Testcontainers), although tests do not import them. An instruction in the task and a list of what tests actually import fixed this.

Quality on a cloud model was not checked.

## Not verified

Note quality on a large real service and on a cloud model. Skipping per-part summaries for small services whose whole code fits one request is a possible optimization.
