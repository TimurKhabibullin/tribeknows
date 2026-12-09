<div align="center">

# TribeKnows

**A local AI assistant for IntelliJ IDEA that knows your project.**<br>
It answers questions about your docs and code with links to the exact file and line,<br>
and writes tests and CRUD code the way your project already does it.

[![CI](https://github.com/TimurKhabibullin/tribeknows/actions/workflows/ci.yml/badge.svg)](https://github.com/TimurKhabibullin/tribeknows/actions/workflows/ci.yml)
[![License](https://img.shields.io/badge/license-Apache%202.0-blue.svg)](LICENSE)
![Kotlin](https://img.shields.io/badge/Kotlin-2.4-7F52FF?logo=kotlin&logoColor=white)
![IntelliJ IDEA](https://img.shields.io/badge/IntelliJ%20IDEA-2026.1%2B-000000?logo=intellijidea&logoColor=white)
![Runs locally](https://img.shields.io/badge/runs-100%25%20locally-2ea44f)

</div>

---

Every team has knowledge that lives in a wiki page nobody can find, a PDF from onboarding, or the head of the one person who wrote the payment service. TribeKnows indexes that knowledge together with the code, on your machine, and puts it one shortcut away in the IDE.

- **No Docker, no Python, no GPU.** Search, embeddings and the index all run inside one JVM process next to the IDE.
- **Answers you can check.** Every statement links to a file and line, a document page or a note section. If the knowledge base has no answer, it says so instead of guessing.
- **Your choice of model.** Anthropic, OpenAI, Google Gemini, Ollama or any OpenAI-compatible server. A project can be locked to local models only, so no code leaves the machine.

> [!NOTE]
> TribeKnows is a working prototype under active development. Stages 0–2 of the [plan](docs/PLAN.md) are done, stage 3 (code generation) is in progress. The plugin UI is currently in Russian; English localization is planned.

## Contents

- [Features](#features)
- [How it works](#how-it-works)
- [Measured, not guessed](#measured-not-guessed)
- [Getting started](#getting-started)
- [Using it from Claude Code and other agents](#using-it-from-claude-code-and-other-agents)
- [Where data lives](#where-data-lives)
- [Project layout](#project-layout)
- [Evaluation benches](#evaluation-benches)
- [Roadmap](#roadmap)
- [Documentation](#documentation)
- [License](#license)

## Features

**Knowledge base**
- Upload PDF, DOC/DOCX, HTML, MHTML, Safari `.webarchive`, Markdown and TXT — through a dialog, by drag and drop, or from the project view context menu. Headings, tables and page numbers survive parsing.
- Knowledge is organised in projects and services. A service is a repository or a Gradle/Maven module; modules are detected automatically, and a service with `.tribe/service.yaml` is picked up when the project opens.
- Hybrid search: vectors plus BM25 with Russian and English morphology, so both "how do refunds work" and `X-User-Id` find the right place.
- **Links between services** are found in code and configuration — Feign, WebClient and RestClient addresses, Kafka topics, RabbitMQ queues, gRPC, OpenAPI specs, shared libraries. You confirm them once; a question about a service then also searches the services it talks to, and their fragments are labelled with the service name. Confirmed links are saved in the service's `.tribe/service.yaml` and come back after a reinstall.
- A repository that contains other services — a monorepo root next to its modules — indexes and analyses only its own files; each nested service keeps its own.

**Code awareness**
- The service's Java and Kotlin code is indexed by class and method, with configuration, build files and migrations. `.gitignore` and `.tribeignore` are respected; secrets are skipped; changed files are reindexed in the background.
- Ask about the selection (`Ctrl+Alt+Shift+A`) or open a quick question (`Ctrl+Alt+Shift+Q`): the selected code or the method under the caret goes into the question.
- **Service analysis** writes seven Markdown notes to `.tribe/` — architecture, accepted approaches, code style, libraries, domain model, testing, integrations — with links to the code behind each statement. Links to files that do not exist are removed. Your manual edits are never overwritten: a new version is offered as a diff.

**Code generation**
- Tests for a class or method and CRUD layers for an entity (repository, DTO, mapper, service, controller, migration, tests — only the layers your project has) from the editor menu; free-form requests from the editor menu and over MCP. In the IDE, free-form requests move to the chat agent in task 5.6.
- The context is the project's own: its notes, the target class, signatures of the classes it uses, and samples of the same kind from the same service.
- Imports and calls are checked against the project before you see the result. The change set opens as a diff; nothing touches the disk until you click Apply, and one Undo reverts everything. If the IDE finds errors after applying, one click sends them back to the model.

**Privacy and control**
- A per-project "local models only" mode blocks cloud chat, analysis, generation and embeddings.
- API keys stay in the IDE password safe and reach the core only in memory. The core listens only on `127.0.0.1` and requires a token it generates at start-up.

## How it works

```mermaid
flowchart LR
    subgraph IDE["IntelliJ IDEA"]
        P["TribeKnows plugin<br/>chat · knowledge base · diff"]
    end
    subgraph Agents["External agents"]
        A["Claude Code, Cursor, …"]
    end
    subgraph Core["TribeKnows core · one JVM process on 127.0.0.1"]
        API["Internal API<br/>HTTP + SSE"]
        MCP["MCP server"]
        E["Engine"]
        I["Ingestion<br/>Apache Tika"]
        C["Code index<br/>tree-sitter"]
        S["Hybrid search<br/>Lucene HNSW + BM25"]
        EMB["Embeddings<br/>multilingual-e5-small, ONNX"]
        G["Generation<br/>context · plan · checks"]
        L["LLM gateway<br/>LangChain4j"]
    end
    P -- "HTTP + SSE, token" --> API
    A -- "MCP, stdio bridge" --> MCP
    API --> E
    MCP --> E
    E --> I & C & S & G
    S --> EMB
    G --> L
    E --> L
    L --> M["Anthropic · OpenAI · Gemini<br/>Ollama · OpenAI-compatible"]
```

The plugin is a thin client: it stores no indexes and never calls a model directly. The core is a separate process that serves every IDE window, survives an IDE restart, and exits by itself after 15 minutes of idling. The same core serves external agents over MCP, so Claude Code gets the same answers as the chat window.

The design is written down in the [requirements](docs/REQUIREMENTS.md), the [implementation plan](docs/PLAN.md) and twelve [architecture decision records](docs/adr/).

## Measured, not guessed

Every design choice was measured on a MacBook Pro M1 Pro with 16 GB and no GPU.

<table>
<tr>
<td width="50%"><img src="docs/images/rag-on-laptop-charts.png" alt="RAG on a laptop: embedding speed by model, where indexing and search time goes"></td>
<td width="50%"><img src="docs/images/code-search-experiments.png" alt="What each change did to code search quality"></td>
</tr>
</table>

| What | Result | Details |
|---|---|---|
| Document search, 46 questions in two languages | Recall@10 **0.98**, MRR 0.861 | [ADR 0007](docs/adr/0007-embedding-model-and-fusion.md) |
| One hybrid query | **4.7 ms** median, 9.1 ms p95 | [ADR 0003](docs/adr/0003-local-embedding-speed.md) |
| Indexing the TribeKnows code base, 14k lines | **18.6 s** | [ADR 0008](docs/adr/0008-code-index.md) |
| Code search, right file in the top 10 | 1.00 on TribeKnows, 0.78 on Spring PetClinic | [ADR 0008](docs/adr/0008-code-index.md) |
| Notes for a PetClinic service on `gemma3:4b` | 264 s, 56 links, 0 broken | [ADR 0009](docs/adr/0009-service-analysis.md) |
| Links between the 8 PetClinic microservices, no configuration | 13 found, 0 false | [ADR 0011](docs/adr/0011-service-links.md) |
| Generated tests, 10 PetClinic classes | `qwen2.5-coder:7b`: 5 of 10 compile and 1 of 10 passes after one "Fix" round; `gemma3:4b`: 0 of 10 | [ADR 0010](docs/adr/0010-code-generation.md) |

Some findings were surprising. Plain rank fusion made hybrid search *worse* than vectors alone until BM25 was weighted by how many query words actually matched. Describing the symbol kind in words ("an entity, a database table") hurt code search because all entities started to look alike. Small local models write plausible tests that call methods the project does not have — which is why generation now checks every call against the project's real API.

## Getting started

### Requirements

- JDK 21 to build (Gradle downloads one if it cannot find it). The plugin itself runs the core on the IDE's own runtime.
- IntelliJ IDEA 2026.1 or newer, Community or Ultimate.
- A model: an API key for a cloud provider, or [Ollama](https://ollama.com) for fully local use.

### Build and run

```bash
git clone https://github.com/TimurKhabibullin/tribeknows.git
cd tribeknows
./gradlew build
```

Start a sandbox IDE with the plugin installed:

```bash
./gradlew :plugin:runIde
```

Or build an archive to install with *Settings → Plugins → ⚙ → Install Plugin from Disk*:

```bash
./gradlew :plugin:buildPlugin   # plugin/build/distributions/*.zip
```

The embedding model (about 120 MB) is downloaded once on first use.

### Fully local setup with Ollama

```bash
ollama pull gemma3:4b          # chat and service analysis
ollama pull qwen2.5-coder:7b   # code generation
```

Then in *Settings → Tools → TribeKnows* choose Ollama and the models for each role. Larger or cloud models give noticeably better notes and generated code; see [ADR 0010](docs/adr/0010-code-generation.md) for numbers.

### First steps

1. Open your project and click **Initialize** in the TribeKnows tool window (or *Tools → TribeKnows: initialize and analyse service*). The project is registered, the code is indexed, and the analysis writes notes to `.tribe/`.
2. Drop documents into the **Knowledge base** tab.
3. Ask in the **Chat** tab, select code and press `Ctrl+Alt+Shift+A`, or right-click in the editor → **TribeKnows** → tests, CRUD or a free-form request.

### Running the core without an IDE

API keys come from `ANTHROPIC_API_KEY`, `OPENAI_API_KEY` and `GEMINI_API_KEY`.

```bash
./gradlew :core:server:installDist
core/server/build/install/tribe/bin/tribe serve
```

## Using it from Claude Code and other agents

*Settings → Tools → TribeKnows → External agents (MCP)* shows a ready command. It starts the `tribe mcp` bridge, which finds the running core or starts one and picks the service from the agent's working directory.

| Tool | What it does |
|---|---|
| `list_projects`, `list_services` | Registry of projects and services |
| `search_knowledge` | Fragments with sources for a query |
| `ask` | A ready answer with links |
| `get_guidelines`, `get_service_context` | The service's notes and a summary of its stack |
| `generate_tests`, `generate_crud`, `generate_code` | A change set as text; nothing is written to disk |
| `add_document`, `ingestion_status`, `reindex` | Feeding and refreshing the knowledge base |

## Where data lives

| Path | Contents |
|---|---|
| `~/.tribe/config.yaml` | Settings: provider, chat and embedding models. No keys here |
| `~/.tribe/registry.db` | Projects, services, documents, the code file snapshot, chat history |
| `~/.tribe/projects/`, `~/.tribe/services/` | Copies of uploaded documents and the indexes |
| `~/.tribe/models/` | The built-in embedding model |
| `~/.tribe/run/core.json` | Port and token of the running core, readable only by you |
| `~/.tribe/logs/` | Core logs |
| `<service>/.tribe/` | Service notes. Kept out of git through `.git/info/exclude` unless you turn on "Keep notes in git" |

Set `TRIBE_HOME` to move `~/.tribe`.

## Project layout

```
protocol/      internal API DTOs shared by the core and the plugin
core/llm/      LlmGateway: Anthropic, OpenAI, Gemini, Ollama, OpenAI-compatible; embeddings
core/engine/   registry, ingestion, code index, search, answers, service analysis, generation
core/server/   the core process: HTTP API, MCP, token, lock, idle shutdown
plugin/        the IntelliJ IDEA plugin
eval/          quality and speed benches
spikes/        risk prototypes from stage 0, not shipped
testdata/      reference documents, questions and sample services
docs/          requirements, plan, ADRs
```

The plugin depends only on `protocol` and talks to the core over HTTP; `engine` knows nothing about Ktor or MCP.

## Evaluation benches

| Command | Measures |
|---|---|
| `./gradlew :eval:run` | Document search: recall@k, MRR, refusals |
| `./gradlew :eval:codeEval --args="<repo> <questions.tsv>"` | Code search quality |
| `./gradlew :eval:codeBench --args="<repo>"` | Code indexing speed |
| `./gradlew :eval:analyzeBench --args="<service> ollama:gemma3:4b"` | Service analysis: time, tokens, links |
| `./gradlew :eval:genEval --args="<maven project> <classes.txt> <provider:model> [JAVA_HOME]"` | Share of generated tests that compile and pass |
| `./gradlew :eval:intentEval --args="[provider:model …]"` | Question or request to change code: rules alone and with a model |
| `./gradlew :eval:agentBench --args="<service> <request> <provider:model>"` | One request to the agent on a real model: tool calls, answer, change set |

`testdata/fetch-external.sh` clones Spring PetClinic Microservices at a pinned commit for the code benches.

## Roadmap

- [x] **Stage 0** — core process, plugin, providers, streaming chat, risk prototypes
- [x] **Stage 1** — documents, hybrid search, answers with links, MCP
- [x] **Stage 2** — code index, service analysis and notes, IDE context, local-only mode
- [x] **Stage 3** — code generation: tests, CRUD, free-form, diff and checks. The pipeline works; on local models generated tests mostly do not pass yet
- [ ] **Stage 4** — links between services and search across them *(done)*; per-project settings, reliability, English UI *(after stage 5)*
- [ ] **Stage 5** — an agent in the chat *(in progress: the core part is done, the plugin UI is next)*: it tells a question from a request to change code, reads the project and the knowledge base through tools, proposes a change set, and runs the service's build and tests in a copy of the project until they pass

## Documentation

- [Requirements](docs/REQUIREMENTS.md) — what TribeKnows must do and why
- [Implementation plan](docs/PLAN.md) — similar projects, stack, design, stages
- [Architecture decision records](docs/adr/) — each risk, how it was checked and what was decided
- [Test data](testdata/README.md)

## Contributing

Issues and pull requests are welcome. Please read [CONTRIBUTING.md](CONTRIBUTING.md) first.

## License

[Apache License 2.0](LICENSE).
