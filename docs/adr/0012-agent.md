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
| `gemma3:4b` | no: the agent will use the generation pipeline (FR-11.7) |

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
