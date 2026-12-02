# 0006. Native libraries on three OSes

## Question

The core uses three libraries with native code: ONNX Runtime (embeddings), tree-sitter (code parsing), SQLite. Do they load on macOS, Linux and Windows?

## Check

The `spikes` module tests call all three libraries.

| OS | ONNX Runtime | tree-sitter | SQLite |
|---|---|---|---|
| macOS, Apple Silicon | works | works | works (3.54.1) |
| Linux x64 | not verified | not verified | not verified |
| Windows x64 | not verified | not verified | not verified |

## Decision

- CI (`.github/workflows/ci.yml`) runs the core tests and the prototypes on three OSes. The first CI run will fill the two empty rows of the table.
- Until then Linux and Windows support is considered unverified.

## To do

Wait for a CI run on GitHub. On Windows, separately check the permissions on `core.json`: POSIX permissions are not available there, and the core relies on the user profile being private.
