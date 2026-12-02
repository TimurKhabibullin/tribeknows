# 0010. Code generation

## Question

How to generate tests, CRUD layers and free-form code in the service's style (FR-7.1–7.7) so that it works from the IDE and over MCP, and on a weak local model at least does not break the project?

## Decision

**The core builds the context, not the plugin.** The plan (4.9) assumed collecting the class structure through PSI. But the core already parses the service's code with tree-sitter and knows all its types, tests and notes. The plugin sends only the file path and the unsaved text. Generation therefore works the same from the IDE and over MCP (`generate_tests`, `generate_crud`, `generate_code`), and the plugin needs no optional dependencies on the IDE's Java and Kotlin plugins.

The model request (FR-7.2) contains:
- the `testing.md`, `code-style.md` and `guidelines.md` notes; from `domain-model.md`, only the sections about the entities involved;
- the whole target class;
- signatures of the service classes it refers to: without them the model invents methods;
- samples:
  - for tests — tests of classes of the same kind (a service → a service test), closer packages ranked higher;
  - for CRUD — the file of the same layer for a neighbouring entity.

**A plan without the model where it is obvious.**
- **Tests** — by convention `src/main` → `src/test`; the suffix follows the majority of existing tests (`Test`, `Tests`). If a test already exists, it is extended.
- **CRUD** — the layers of the neighbouring entity with the fullest set: repository, DTO, mapper, service, controller, tests, and with Flyway a new migration. Files are written in layer order, and each one sees those already written: the service sees the repository, the controller sees the service.
- **Free-form request** — the model makes the plan, answering in JSON. Paths outside the service are dropped; an existing file is always treated as a modification.

A weak model is better left to write code, not to plan.

**The answer is a whole file in one code block.** Whole files are more reliable than patches on weak models; the IDE computes the diff. The first code block is taken from the answer; explanations around it are dropped.

**Fixes without the model.** After each file the core repairs what it can deterministically, in `ImportFixer`:
- a forgotten import is added if the service itself always imports that name from one place;
- an import written from memory for another library version is replaced with the service's own, if the service never uses the imported package at all. Example: `org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest` from Spring Boot 3 in a Spring Boot 4 project, where the class moved to `org.springframework.boot.webmvc.test.autoconfigure`. The model could not fix this even with the compiler error in hand;
- static methods of AssertJ, Mockito and JUnit 5 are imported if the service already uses the library, even when it never called that particular method, such as `assertThatThrownBy`.

**Checking calls against the project's API.** `ProjectApi` collects the constructors and methods of the service's Java classes, including those inherited from other service classes, record components and enum methods. In the generated code it finds `new Type(…)`, `Type.method(…)` and `variable.method(…)` on service types and reports calls that do not exist or have the wrong number of arguments, listing what does exist. Types whose members are not fully known are skipped: Lombok, Kotlin, a supertype outside the service (`JpaRepository`). On the real PetClinic tests the check finds nothing, so it raises no false alarms there.

When the check finds problems, generation makes one correction round on its own: the model gets the problems and the real API of the classes involved, and the version with fewer problems wins. The "Fix" round gets the same real API for the classes named in compiler or IDE errors.

**Two checks (FR-7.6).**
- **Preliminary, in the core, without writing to disk:** imports from the service's packages must point to existing classes — its own or created by the same change set — and calls must match the project's API.
- **Full, after applying:** the plugin opens the applied files, waits for the IDE analysis to finish and collects errors. If there are any, a notification offers "Fix": the model gets the files as they are now and the errors with line numbers.

**Applying (FR-7.4, FR-7.5).** Nothing is written without confirmation. The change set dialog shows:
- files with checkboxes;
- a diff for each file;
- problems from the preliminary check;
- what the generation relied on (FR-7.7).

The selected files are applied as one IDE command and undone with one Undo. New files are formatted by the IDE's code style; in modified files other code is not reformatted.

## Check

`./gradlew :eval:genBench --args="<folder> TESTS <file> ollama:gemma3:4b"` — tests for `OwnerResource` from PetClinic `customers-service`:
- 46 seconds, 126 lines;
- the style of the `PetResourceTest` sample is repeated: `@WebMvcTest`, `@ActiveProfiles("test")`, MockMvc, `jsonPath`;
- but the test does not compile: repositories via `@Autowired` instead of `@MockitoBean`, non-existent `Owner` constructors, a missing static import of `get`.

This is the limit of a 4B-parameter model. Generation needs a code model, local (Qwen2.5-Coder) or cloud. The pipeline is guaranteed to work; quality is not (a risk from the plan, section 8).

## Compiling and passing (task 3.10)

`./gradlew :eval:genEval --args="<copy of PetClinic> testdata/eval/petclinic-gen-classes.txt ollama:qwen2.5-coder:7b <JAVA_HOME>"`.

The bench checks 10 PetClinic classes that have no tests of their own. For each class it:
1. generates a test;
2. puts it into a copy of the project;
3. builds the module and runs only this test with Maven, offline;
4. if the test fails, makes one "Fix" round: the model gets the compiler errors with their `symbol:` and `location:` lines, or the failed assertions, as from the button in the plugin.

The bench saves every test and its errors in `eval/build/gen-eval/<model>/`. The services' own tests pass in the same copy, so the environment works.

| Model | Compiles at once | Passes at once | After "Fix": compiles | passes |
|---|---|---|---|---|
| gemma3:4b | 0 of 10 | 0 of 10 | 0 of 10 | 0 of 10 |
| qwen2.5-coder:7b, run 1 | 1 of 10 | 0 of 10 | 2 of 10 | 0 of 10 |
| qwen2.5-coder:7b, run 2 | 3 of 10 | 1 of 10 | 3 of 10 | 1 of 10 |
| qwen2.5-coder:7b, run 3, foreign imports replaced | 3 of 10 | 0 of 10 | 3 of 10 | 0 of 10 |
| qwen2.5-coder:7b, run 4, API check with self-correction | 4 of 10 | 0 of 10 | 5 of 10 | 0 of 10 |
| qwen2.5-coder:7b, run 5, compact self-correction | 3 of 10 | 0 of 10 | 5 of 10 | 1 of 10 |

The code model is 4.7 GB; on an M1 Pro with 16 GB one class takes 1–2 minutes including Maven. Runs differ by one or two classes at temperature 0.1, so one run over 10 classes gives an estimate, not an exact number.

Typical gemma3:4b errors:
- non-existent assertion syntax: `assert Equals(a, b)` instead of `assertEquals` or `assertThat`;
- calls of methods that do not exist although the class signatures were in the request: `Specialty.setId`;
- `@Autowired` repositories in `@WebMvcTest` instead of `@MockitoBean` as in the sample.

What remains with qwen2.5-coder:7b once imports are fixed:
- **An invented API of project classes**, although the signatures or the full text were in the request: `Owner.setId`, `Specialty.setId`, `new PetType("dog")`, `new Owner("John", "Doe")`, `OwnerDetails.builder()` instead of `OwnerDetails.OwnerDetailsBuilder.anOwnerDetails()`. This is the main reason tests do not compile — 5 of 7.
- **The other two:** a type mismatch (`long` instead of `Integer`) and `PetDetails` without an import. A class with that name exists in two services, and the bench registers the whole PetClinic repository as one service, so `ImportFixer` leaves the ambiguous name alone. With per-service registration the import would be unambiguous.
- **Expectations the code does not meet:** a test expects an exception on `null` in an entity setter without validation, or expects a mapper not to overwrite fields. Such tests compile but fail.
- **"Fix" does not help:** given compiler errors or failed assertions, the model almost always returns the same code.

What the API check changed (runs 4 and 5):
- **"Fix" now works.** With the real constructors and methods of the classes named in the errors, the model fixed `new PetType("Cat")`, `Specialty.setId` and `OwnerDetails.builder()` → `OwnerDetails.OwnerDetailsBuilder.anOwnerDetails()`. After one round 5 tests of 10 compile instead of 3, and one passes.
- **Self-correction during generation helps less.** The check finds every invented call, but the model often keeps it: `Owner.setId` survived the correction in both runs. A short request with only the file, the problems and the real API worked no better than the full context. The problems stay visible in the change set dialog, so the user sees them before applying.

Conclusions:
- A 7B code model is clearly better than a 4B general one: 3 tests of 10 compile against 0, and imports and test style (`@WebMvcTest`, `@MockitoBean`, AssertJ) match the samples.
- That was not enough for the acceptance criterion "most tests compile". The bottleneck was following the API of project classes exactly, and a correction round that changed nothing. With the API check, half of the tests compile after one "Fix" round — the criterion is at the edge on a 7B local model.
- What still fails is mostly behaviour, not syntax: tests expecting exceptions or values the code does not produce. That needs a stronger model, or running the tests and feeding failures back, which the requirements leave out of the first version.
- On the model side — a measurement on a cloud model or a local one of 14B parameters or more.

## Not verified

- The share of compiling tests on a cloud model or a local one of 14B parameters or more.
