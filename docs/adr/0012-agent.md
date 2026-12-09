# 0012. Agent in the chat

*In progress: stage 5 of the [plan](../PLAN.md). Sections are added as tasks are done.*

## Question

How can the chat carry out a request to change code (FR-11) — reading the project through tools, proposing a change set and checking it — on cloud models and on a small local model, without touching the user's files before they apply the result?

## Tool calling (task 5.1)

**Decision.** `LlmGateway` passes tools as a flat list of typed parameters and returns tool calls as an event before completion. The agent's own turns — model answers with calls, tool results, user messages in the middle of the work — travel as `steps` after the chat history. LangChain4j maps them onto every provider.

**Calls written as text.** `qwen2.5-coder:7b` in Ollama declares tool support, but answers with the call as plain JSON in the message text:

```
{"name": "current_time", "arguments": {"timezone": "UTC"}}
```

When tools were offered, the gateway holds back the start of an answer that may be such a call (it begins with `{`, `[`, a code fence or a tag) and, if it parses as a call of an offered tool, returns it as a real call. Forms seen in local models are handled: a bare object, several objects one per line, a fenced block, `<tool_call>` tags, the OpenAI `function` shape with arguments as a string. Any other answer is streamed as before.

**Check.** The connection test asks the model to call a probe tool and reports the result. On a MacBook Pro M1 Pro:

| Model in Ollama | Calls tools |
|---|---|
| `qwen2.5-coder:7b` | yes, through the text form |
| `gemma3:4b` | no: the agent reports that the model cannot call tools; the fallback to the generation pipeline (FR-11.7) is task 5.8 |

## Question or request (task 5.2)

**Decision.** Rules first, the model only for unclear messages.
- A request: a change verb at the start of a sentence after polite wrappers ("можешь", "не могли бы вы", "please", "can you"); "нужно / хочу / I need to" followed by a change verb; a question verb joined with a change verb ("найди и удали").
- A question: a question word, possibly after a preposition ("в каком сервисе"); a verb of explaining ("объясни", "покажи", "explain"); "можно ли", "нужно ли"; a sentence ending with "?".
- "Напиши, как …" is unclear: it asks for an explanation more often than for code.
- If the first sentence is a description ("Тест падает с NPE."), the next sentences decide.
- Code blocks and inline code are not read as words.
- An unclear message goes to the chat model with a one-word answer. Without a model, or if it fails, the message is a question: a question never changes files.

**Check.** `./gradlew :eval:intentEval --args="ollama:qwen2.5-coder:7b ollama:gemma3:4b"` on [60 labelled messages](../../testdata/eval/intents.tsv), 50 in Russian and 10 in English, 35 requests and 25 questions:

| | Right |
|---|---|
| Rules alone | decide 57, all right; 3 left to the model |
| Rules + `qwen2.5-coder:7b` | 60 of 60, 4 s for all |
| Rules + `gemma3:4b` | 60 of 60, 4 s for all |
| `qwen2.5-coder:7b` alone | 57 of 60 |
| `gemma3:4b` alone | 41 of 60: almost every polite request becomes a question |

The rules were written before the bench; after its first run two general rules were added (a preposition before a question word, "нужно ли"), so the rules row is somewhat optimistic. A test keeps the rules from contradicting any label of the bench.

## The loop, tools and the change set (tasks 5.3–5.5)

**Where the agent sits.** `POST /api/v1/chat` goes to `AgentService`. With `mode = AUTO` the core decides question or request and reports it with a `mode` event; a question goes to the existing grounded chat, a request to the agent. The default mode is `QUESTION`, so clients that know nothing about the agent, and MCP `ask`, behave as before.

**The loop.** One step is one model call with the tools; tool calls are run by the core and their results go back as the next step. The answer without tool calls is final. Limits per request: 30 steps and 400 000 tokens for all steps together. The third identical call in a row is not run: the model gets an error saying so; one more identical call stops the agent. Results older than the last six are cut to 400 characters: a local model has an 8 000-token context, and the agent can read a file again. The model of the "code generation" role is used; the chat role only decides question or request.

The system prompt holds the service name, the other services of the project and its links, a list of up to 60 code files of the service, the `guidelines.md`, `code-style.md` and `testing.md` notes and the IDE context with the path from the service root. Without the file list a small model guesses paths such as `src/main/java/com/acme/…` and gives up after the first miss.

**Tools.**

| Tool | What it does |
|---|---|
| `search_knowledge` | Hybrid search in the service, its project and linked services |
| `get_note`, `list_services` | Service notes; services, links, which service may be changed |
| `read_file` | 250 numbered lines at a time; a wrong path gets files with the same name |
| `find_files`, `grep`, `find_symbol` | Glob, text or regex search, declarations of classes and methods |
| `write_file`, `edit_file`, `delete_file` | Changes in memory; `edit_file` needs a unique exact fragment |

**Where the agent may go.** Reading — every service of the project; writing — only the service the request is about: the one chosen in the chat, the one of the file open in the editor, or the only one in the project. A path is refused when it:
- leaves the service root, also through a symbolic link, including one whose target does not exist;
- lies in a build, VCS or IDE folder;
- is excluded by `.gitignore` or `.tribeignore`;
- names a secrets file;
- belongs to a service registered inside this one;
- is binary, larger than 1 MB or not UTF-8.

The path is checked by the real names on disk: on macOS and Windows `.ENV` is `.env`, and a check by the name as the model wrote it would be bypassed by changing the case. Service notes in `.tribe` can be read, but not through a symbolic link: the notes are often in git, and a link to `~/.ssh` would put a key into the prompt. A regular expression in `grep` has a time limit of 3 seconds.

**The change set.** Edits live in memory over the disk; later `read_file`, `grep` and `find_files` see them, while `find_symbol` and `search_knowledge` work on the files on disk and the index. An edit that brings a file back to its original text drops it from the set. At the end the chat gets a `changes` event with a change set of kind `AGENT`: create, modify or delete per file, with the preliminary check of ADR 0010 (imports of service classes, calls against the project's API). The same check runs after every edit and goes back to the model in the tool result. The next request of the conversation sends the change set back, and the agent continues from it. Each file in the set carries the hash of the text it was computed from; a file changed on disk since then (by hand or by `git pull`) is not carried over, and the model is told to read it again — otherwise the new set would silently undo those changes. If the model or a tool fails halfway, the edits made so far still come as a change set, and the tokens are counted. Nothing is written to disk by the core.

**In the plugin.** The model's answer may be shaped by a file or a document it read (prompt injection). The chat therefore does not render images, frames, scripts, `style` or `background` from an answer: an image by an external address would be loaded on display and could carry data in its address without a click. Links stay, since they are followed only on a click. A change set is applied only if each file's absolute path ends with the relative path shown in the dialog; deletion removes files, never folders.

**Guards for small models.** Found by running the agent on `qwen2.5-coder:7b` and PetClinic:
- an existing file can be edited only after the agent has read it: the model otherwise edits code it imagined;
- when a fragment is not found, the error shows the most similar lines of the file;
- lost indentation is forgiven if the trimmed lines match exactly one place;
- if the model answers with code in text, or gives up after a tool error, without having changed anything, it is reminded once to make the change with the tools.

**Check.** 18 tests, 11 of them on a scripted model:
- reading, editing and the change set without touching the disk;
- the system prompt and auto mode;
- the sandbox: a path outside the service, `.env` and `.ENV`, `.GIT`, a dangling link, a nested service, a note through a link, another service for reading, `/etc/passwd` for writing;
- continuing from the previous change set, and not undoing a file changed on disk;
- step and repeat limits, shortening of old results;
- a provider error in the middle, a model without tools;
- a file not in UTF-8, a slow regular expression, loose edits.

On `qwen2.5-coder:7b` the request "add a `DELETE /owners/{ownerId}` endpoint to `OwnerResource`" was run seven times with `./gradlew :eval:agentBench`, while the guards above were being added. The loop, tools and guards work as designed, but the model did not finish the change in any run:
- it edited a fragment it had invented before reading the file;
- after reading, it passed the same invented fragment again;
- it wrote the tool call into the text with raw line breaks, which is not valid JSON;
- it gave up with "let's try again".

A 7B model does not keep up with an agent loop. The bench of task 5.10 will measure this, with a cloud model next to it.
