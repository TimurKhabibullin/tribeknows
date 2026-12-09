# Architecture decision records

Each file covers one technical risk or design question: what was checked, what came out, what was decided.
The stage 0 prototypes live in the `spikes/` module and run with `./gradlew :spikes:test`.
Measurements were taken on a MacBook Pro (Apple Silicon, M1 Pro, 16 GB, Java 21) unless noted otherwise.

| # | Question | Outcome |
|---|---|---|
| [0001](0001-ide-versions.md) | Running on IDEA 2026.1–2026.3 | 2026.1 verified by a live run; 2026.3 — see the file |
| [0002](0002-lucene-high-dimensions.md) | Lucene and 3072-dimensional vectors | Solved with a custom vector format |
| [0003](0003-local-embedding-speed.md) | Local embedding speed | Acceptable: 43 chunks per second on real code |
| [0004](0004-tree-sitter-kotlin.md) | tree-sitter and modern Kotlin | Good enough; parse errors stay local |
| [0005](0005-serialization-in-plugin.md) | `kotlinx.serialization` inside the plugin | Works with its own copy of the library |
| [0006](0006-native-libraries.md) | Native libraries on three OSes | macOS verified; Linux and Windows via CI |
| [0007](0007-embedding-model-and-fusion.md) | Embedding model, BM25 weight, refusal threshold | e5-small, weight 0.5 scaled by the share of matched words, threshold 0.78 |
| [0008](0008-code-index.md) | Code index: chunking, exclusions, updates | 14k lines in 19 s; Kotlin parse errors stay local |
| [0009](0009-service-analysis.md) | Service analysis and notes | Facts without a model, parts sized for the context, link checks, a hash against overwriting edits |
| [0010](0010-code-generation.md) | Code generation | The core builds the context; test and CRUD plans without a model; whole files; checks and a "Fix" round |
| [0011](0011-service-links.md) | Links between services | Extractors without a model, proposed → confirmed, confirmed links in `service.yaml`, linked services in search with weight 0.8 |
| [0012](0012-agent.md) | Agent in the chat *(in progress)* | Tool calls, including those local models write as text; question or request by rules, unclear ones by the model; a loop with limits, tools inside the project's services, changes in memory with checks after every edit |
