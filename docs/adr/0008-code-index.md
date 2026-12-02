# 0008. Code index

## Question

How to split a service's code into fragments and update the index so that search finds the right method, and indexing 100k lines fits in 10 minutes (NFR)?

## Decision

**Fragments.** Java and Kotlin are parsed with tree-sitter. A small class (up to 350 tokens) is one fragment. A large class is a "header" (annotations, signature, fields and method signatures without bodies) plus one fragment per method with its comment and annotations. A long method is split by lines, preferring blank lines. A small file is one fragment with its imports. Configuration, build files, SQL and the rest are split by sections: top-level YAML keys, property groups, SQL statements, paragraphs.

A "path › class › method signature" prefix is added to the text for embeddings and full-text search. The link points to the file and line; the label is `path:line (Class.method)`.

**Symbol kind** comes from annotations (`@RestController`, `@Entity`, `@FeignClient`…), inheritance (`JpaRepository<…>`), name (`…Mapper`, `…Dto`) and location (`src/test`, `db/migration`). It is stored in the fragment and used to pick samples for generation (stage 3).

**Exclusions.** `.gitignore` files from the repository root down to the service and in nested directories, `.tribeignore`, a built-in list of build directories, binary files (a zero byte at the start), files over 1 MB. Secrets by name: `.env`, keys and certificates always; `*secret*` and `*credential*` only for data files (YAML, properties, text). Source code with such names (`SecretStore.kt`) holds no secrets, and without it search cannot find the key store code. A nested module with its own `.tribe/service.yaml` is a separate service.

**Updates.** A snapshot of files in the `file_state` table: size, modification time, hash, embedding model. Changes are detected by size and time, then by hash: a file that was "touched" without changes is not reindexed. The plugin sends batches of changed paths; at core start-up and on service registration there is a full reconciliation. New changes are appended to the service's job if it has not started yet.

**Writing.** A Lucene commit is expensive, so fragments are written in batches of up to 100 files or 256 fragments per commit; embeddings are computed in batches across all files of a batch. Code jobs share the queue with documents: in parallel they would only compete for the CPU.

## Measurement

`./gradlew :eval:codeBench --args="<folder>"` on the TribeKnows repository (MacBook Pro M1 Pro, multilingual-e5-small):

| Files | Lines | Fragments | Time | Speed |
|---|---|---|---|---|
| 160 | 13,949 | 1,151 | 18.6 s | 751 lines/s, 62 fragments/s |

Extrapolated to 100k lines — about 2.5 minutes against a 10-minute requirement. Code search takes 11–56 ms per query.

Spring PetClinic Microservices (8 Maven modules, 120 files, 6k lines): 12.6 s, no parse errors.

## Code search quality

Bench: `./gradlew :eval:codeEval --args="<folder> <questions>"`. Each question has the file holding the answer; we count the rank of that file's first fragment. "Code only" leaves out the repository's own Markdown documents: they are useful in chat results but get in the way of measuring code search itself.

| Set | Questions | Recall@1 | Recall@3 | Recall@10 | MRR | Code only: R@3 / R@10 / MRR |
|---|---|---|---|---|---|---|
| TribeKnows (`testdata/eval/code-questions.tsv`) | 32 | 0.22 | 0.56 | 0.97 | 0.442 | 0.84 / 1.00 / 0.620 |
| PetClinic (`testdata/eval/petclinic-questions.tsv`) | 32 | 0.34 | 0.56 | 0.78 | 0.483 | 0.63 / 0.78 / 0.504 |

What was tried:

- **At most two fragments of one file in the results.** A long document (`PLAN.md`) no longer takes the whole top 10. Document search did not change: 0.80 / 0.91 / 0.98 / 0.861.
- **The first sentence of the class comment in its methods' fragments.** TribeKnows: Recall@10 0.94 → 1.00, code MRR 0.573 → 0.595.
- **The symbol name as words** (`OwnerEntityMapper` → `Owner Entity Mapper`) in the search text. PetClinic: code MRR 0.493 → 0.504; TribeKnows: 0.595 → 0.620.
- **The symbol kind as words** ("entity, a database table"). Made PetClinic worse, 0.446: fragments of one kind start to look alike. Dropped.
- **multilingual-e5-base instead of e5-small** on PetClinic: 0.523 vs 0.504. The difference is not worth a model three times larger.

![What each change did to code search quality](../images/code-search-experiments.png)

The weak spot is a Russian question about a small class without comments that has only English identifiers: «какие поля проверяются при создании владельца» ("which fields are validated when an owner is created") → `OwnerRequest`. Candidates for improvement: reranking with a local model (`langchain4j-onnx-scoring`, plan 4.5) and having the chat model rephrase the question in English before code search.
