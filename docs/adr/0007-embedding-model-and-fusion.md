# 0007. Default embedding model, BM25 weight and refusal threshold

## Question

Plan task 1.10: which built-in model to use by default, how to combine vector search with BM25, and at what similarity to refuse to answer.

## Bench

`eval/` and `testdata/eval/`: 11 documents (Russian and English; Markdown, HTML, PDF, DOCX, TXT), 46 questions with an expected file and key phrase, 8 out-of-base questions. Some questions are in a different language from the document, and 6 ask about exact identifiers (`dlq-replay`, `X-User-Id`, `V42__add_order_comment.sql`, `maxSurge`). An answer counts as found if the results contain a fragment of the expected file with the key phrase.

Run: `./gradlew :eval:run --args="multilingual-e5-small multilingual-e5-base"`. The full report is `eval/build/eval/report.md`.

## Results (2026-11-28, MacBook Pro M1 Pro)

| Model | Size | Mode | Recall@1 | Recall@3 | Recall@10 | MRR | Query |
|---|---|---|---|---|---|---|---|
| multilingual-e5-small, int8 | 118 MB | hybrid | 0.80 | 0.91 | **0.98** | **0.861** | 7 ms |
| | | vectors only | 0.76 | 0.91 | 0.98 | 0.840 | |
| | | BM25 only | 0.70 | 0.83 | 0.85 | 0.758 | |
| multilingual-e5-base, int8 | 279 MB | hybrid | 0.83 | 0.87 | 0.96 | 0.865 | 8 ms |
| | | vectors only | 0.67 | 0.87 | 0.96 | 0.783 | |

The stage 1 acceptance criterion — recall@10 of at least 0.85 — is met with a margin.

## Findings

1. **Model.** e5-base is no better than e5-small on this set, yet it is 2.4 times larger and indexes more slowly. The default is **multilingual-e5-small**; e5-base is available in the settings.
2. **LangChain4j and XLM-R.** `OnnxEmbeddingModel` works correctly with the e5 SentencePiece tokenizer (special tokens `<s>`/`</s>`), even though the class is called `OnnxBertBiEncoder`. We enforce the 510-token limit ourselves when chunking.
3. **Plain rank fusion hurt.** With plain RRF, hybrid search was worse than vectors alone (recall@3 0.83 vs 0.90): BM25 promoted fragments that matched one or two common words of the question, especially when the question was in Russian and the answer in an English document.
4. **Decision:** the full-text list's contribution is multiplied by the square of the share of matched significant query words (after morphology), and an exact identifier from the query found in a fragment counts as a full match. The BM25 weight relative to vectors is 0.5 (a sweep from 0 to 1 on the bench). With this, the hybrid mode beats each mode alone, and every identifier question is found.
5. **Refusal threshold.** e5 gives high similarity even for unrelated texts: up to 0.82 for out-of-base questions, from 0.78 for in-base ones. The thresholds are set so that in-base questions are not rejected: **0.78** for e5-small (4 of 8 out-of-base questions still reach the model) and **0.77** for e5-base. Those are caught by the second level — the instruction to answer only from the fragments (FR-6.2).

## Limitations

- The corpus is small (37 fragments), so recall@10 is almost always high; recall@1/@3 and MRR matter most. A run on real documentation is needed once there is user data.
- Both "Russian question about an English document" cases with non-obvious wording were missed («Когда откатывать релиз?» — "When to roll back a release?" — against "rolls back"). This is the limit of a small multilingual model.
- The bench does not measure the quality of the model's answer, only of the search.
