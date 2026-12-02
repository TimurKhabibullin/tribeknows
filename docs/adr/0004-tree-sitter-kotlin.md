# 0004. tree-sitter and modern Kotlin

## Question

The tree-sitter Kotlin grammar (`io.github.bonede:tree-sitter-kotlin` 0.3.8.1) has not been updated since November 2024. Does it parse modern code?

## Check

`spikes/…/TreeSitterSpike.kt` on `samples/Modern.kt` (87 lines: a Spring controller, a service, a value class, a sealed interface, a data object, an enum, `suspend`, `inline reified`, extensions, annotations, multi-line strings, and Kotlin 2.1–2.2 constructs).

**Everything the index needs was found:** 10 classes and objects, 8 functions — including `OrderController`, `OrderService` and all their methods.

**Parse errors in three places:**

| Construct | Kotlin version | Result |
|---|---|---|
| `fun interface PriceRule` | 1.4 | Error, the interface declaration is not recognized |
| A guard in a `when` branch: `is Created if …` | 2.1 | Error inside the function body |
| The end of the same `when` | — | A consequence of the previous error |

Context parameters (`context(log: Logger)`, Kotlin 2.2) are not marked as an error but are not recognized as a separate construct either. The errors are local: declarations around them are found correctly.

The Java grammar (0.23.5) parsed records, sealed interfaces, pattern matching in `switch` and text blocks without a single error.

## Decision

- tree-sitter stays the main parser for Java and Kotlin.
- Kotlin needs a fallback. If a declaration's subtree has error nodes, its chunk is built from the declaration's lines rather than the tree. A file with errors is still indexed.
- `fun interface` is handled separately: it is a common construct and such declarations must not be lost.
- The share of files with parse errors is reported in the indexing statistics, to see the scale on real projects.
- If the share turns out noticeable on real code, the alternative is parsing Kotlin with the compiler (`kotlin-compiler-embeddable`). It is more accurate but heavy: tens of megabytes and a slow start.

## Not verified

Large real projects. To be checked in stage 2 on a test Spring project.

## Check on real code (stage 2)

The code index was run on the TribeKnows repository: 160 files, about 14k lines, mostly Kotlin.

- Parse errors in 8 files of 160 (5%), 2 of them the `Modern.kt` samples with deliberately new syntax.
- All errors are local and inside function bodies: `open` and `inline` as variable names, `+=` on a call result, assigning a property of a call result (`getColumn(0).preferredWidth = …`), an `in … ->` branch in `when`. Class and function declarations are found correctly.
- Chunking loses no lines: everything not covered by declarations is split by lines (checked by `CodeChunkerTest` on `Modern.kt`).

Conclusion: the Kotlin compiler is not needed as a parser. The share of files with errors is shown in the service's code index status.
