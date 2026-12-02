# 0003. Local embedding speed

## Question

Is the built-in model (ONNX on the CPU, no GPU) fast enough to index documentation and code on a laptop?

## Check

`spikes/…/NativeAndEmbeddingSpike.kt`. The model is the quantized `e5-small-v2` from LangChain4j 1.23.0-beta33. The multilingual `multilingual-e5-small` we plan as the default has the same architecture (12 layers, 384 dimensions), so the speed is comparable.

| Measurement (a chunk of about 350 tokens) | Value |
|---|---|
| One chunk | 53 ms |
| A batch of 64 chunks | 2.25 s — 28 chunks per second |
| Estimate for 10,000 chunks | about 6 minutes |

## Re-measured on real data (2026-11-16)

`spikes/…/RagOnLaptopBenchmark.kt`, run with `./gradlew :spikes:test --tests '*RagOnLaptopBenchmark' -Ptribe.bench=true`.
The data is 10,000 chunks of JDK source code (688 files, 13 MB of text, 332 tokens per chunk on average). MacBook Pro M1 Pro, 16 GB, on mains power.

| Model (384 dimensions) | Chunks per second |
|---|---|
| all-MiniLM-L6-v2, quantized | 274 |
| e5-small-v2, quantized | 47 |
| bge-small-en-v1.5, quantized | 41 |
| e5-small-v2, float32 | 24 |

| Pipeline on e5-small-v2 (quantized) | Value |
|---|---|
| Embeddings for 10,000 chunks | 231 s (43 chunks per second) |
| Writing the Lucene index | 2.5 s, 18 MB on disk |
| Hybrid search: median / p95 | 4.7 ms / 9.1 ms |
| of which query embedding / vector search / BM25 (medians) | 3.1 / 0.5 / 0.8 ms |
| Process memory (RSS) | about 570 MB |

On real code the speed is higher than in the first synthetic measurement (43 vs 28 chunks per second). Quantization doubles the speed. The six-layer MiniLM is six times faster than the twelve-layer models — a fallback for weak machines if its quality is acceptable.

![RAG on a laptop: embedding speed, indexing and search time](../images/rag-on-laptop-charts.png)

## Decision

- Local embeddings stay the default (FR-9.3).
- First indexing of an average service (several thousand chunks) takes minutes. So it runs in the background with progress and resume, as planned.
- An incremental update after a file edit takes a fraction of a second and is unnoticeable.
- We limit chunk size ourselves, counting tokens with the same model's tokenizer: LangChain4j silently splits text longer than 510 tokens into parts and averages the vectors.

## Not verified

- The speed of the multilingual model itself and its quality on Russian text — measured in stage 1.
- Speed on weak machines and on Windows/Linux.
