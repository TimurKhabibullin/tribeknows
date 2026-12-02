# 0002. Lucene and 3072-dimensional vectors

## Question

By default Lucene accepts vectors of at most 1024 dimensions. Cloud embedding models produce 1536 and 3072. Can we store them without switching search engines?

## Check

`spikes/…/LuceneHybridSpike.kt`, Lucene 10.6.0.

- The standard codec rejects the document: `vector's dimensions must be <= [1024]; got 3072`.
- A custom `TribeHnswVectorsFormat` wraps the standard `Lucene99HnswVectorsFormat` and changes only the limit (4096). It is plugged in through a `FilterCodec` over `Lucene104Codec`.
- The index was closed and reopened from disk: the codec is found by name.
- Hybrid search: a vector query, BM25 with Russian morphology (`RussianAnalyzer`), rank fusion with RRF, k = 60.

| Measurement (3000 documents × 3072 dimensions) | Value |
|---|---|
| Indexing | 3.7–4.3 s |
| Index size | 37 MB |
| Vector search, top 30 | 29–50 ms |
| BM25, top 30 | 21–37 ms |

The Russian query «возврат платежа» ("payment refund") found documents containing the inflected forms «платежей» and «возврата». After RRF the document found by both methods comes first, followed by those found only by meaning or only by words.

## Decision

- Stay on Lucene with a custom codec, as in the prototype.
- The codec and format must be registered in `META-INF/services` (`org.apache.lucene.codecs.Codec` and `…KnnVectorsFormat`). Without it the index is written but cannot be read.
- One more reason not to merge the core's JARs into one: `META-INF/services` files get overwritten when merging.
- The codec name is written into index segments. Renaming the codec, or a Lucene upgrade that changes the base codec, requires an index rebuild — plan for it together with the rebuild on an embedding model change (FR-4.4).

## Not verified

Speed at large volumes (100k chunks and more) and memory use during segment merges. To be measured in stage 1 on the `eval` bench.
