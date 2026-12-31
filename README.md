<p align="center">
  <img src="assets/llamatik-new-logo.png" alt="Llamatik Logo" width="150"/>
</p>

<h1 align="center">Llamatik Coding Agent</h1>

<p align="center">
  <b>A coding agent that runs on local models and Llamatik servers — as libraries, a terminal app and an editor agent.</b>
</p>

<p align="center">
  Local by default · Privacy-preserving · Plain JDK, no IDE dependency
</p>

<p align="center">
  <a href="https://central.sonatype.com/artifact/com.llamatik/agent-core"><img src="https://img.shields.io/maven-central/v/com.llamatik/agent-core.svg" alt="maven central badge"/></a>
  <img src="https://img.shields.io/badge/Kotlin-JVM%2021-blueviolet" alt="kotlin badge"/>
  <img src="https://img.shields.io/badge/Inference-llama.cpp-orange" alt="llama.cpp badge"/>
  <img src="https://img.shields.io/badge/Models-GGUF-green" alt="gguf badge"/>
  <img src="https://img.shields.io/badge/Protocol-ACP-blue" alt="acp badge"/>
  <img src="https://img.shields.io/badge/License-MIT-lightgrey" alt="license badge"/>
  <a href="https://plugins.jetbrains.com/plugin/31304"><img src="https://img.shields.io/jetbrains/plugin/v/31304" alt="jetbrains plugin badge"/></a>
</p>

---

## ✨ What is the Llamatik Coding Agent?

The agent behind [Llamatik Code](https://plugins.jetbrains.com/plugin/31304), extracted so it can run anywhere: in your terminal, in any editor that speaks the Agent Client Protocol, or embedded in your own app.

- 🤖 **Agent loop** — prompts, tool calling, proposal validation and host abstractions in `agent-core`
- 🔒 **Privacy-first** — runs a local GGUF model in-process, or talks to a [Llamatik Server](https://github.com/ferranpons/Llamatik-Server)
- 🖥 **Terminal agent** — `llamatik`, with diff previews and approval before every edit or command
- 🔌 **ACP agent** — `llamatik-acp` for Zed, JetBrains, Neovim and other ACP clients
- 📡 **Network discovery** — find Llamatik servers on your LAN, with resumable streaming

---

## 🧱 Modules

| Module | What it is | Distributed as |
|---|---|---|
| `agent-core` | The agent: loop, prompts, tools, host abstractions. No IDE dependency. | `com.llamatik:agent-core` |
| `backends` | Local llama.cpp engine, Llamatik server client (resumable streaming), network discovery. Plain JDK code. | `com.llamatik:agent-backends` |
| `cli` | `llamatik`: terminal agent. | distribution archive |
| `acp` | `llamatik-acp`: Agent Client Protocol agent over stdio (Zed, JetBrains, Neovim, ...). | distribution archive |

`agent-backends` depends on Gson at runtime; an IDE plugin that ships its own copy should exclude `com.google.code.gson:gson`.

`agent-core` and `backends` must stay free of `com.intellij` and of coroutines/ktor/serialization (they run inside
IDE plugins whose classloaders ship older copies of those). See [docs/agent-core-extraction.md](docs/agent-core-extraction.md) for the design and [docs/command-line-and-acp.md](docs/command-line-and-acp.md) for the CLI and ACP guide.

---

## 🔧 Build

```bash
./gradlew build            # compile and test everything
./gradlew :cli:installDist # cli/build/install/llamatik/bin/llamatik
./gradlew :acp:installDist # acp/build/install/llamatik-acp/bin/llamatik-acp
```

---

## ⚡ Quick Start

```bash
# Local GGUF model, in-process
cli/build/install/llamatik/bin/llamatik --model /path/to/model.gguf

# A Llamatik server (e.g. the Llamatik app with "Share this device")
cli/build/install/llamatik/bin/llamatik --server 192.168.1.20

# Scan the local network and pick a server
cli/build/install/llamatik/bin/llamatik --discover

# One-shot prompt
cli/build/install/llamatik/bin/llamatik -m model.gguf -p "Explain this project"
```

A model split into several files (`name-00001-of-00003.gguf`, ...) is loaded by passing only the first part; keep all the parts in the same folder with their original names.

For editors, point your ACP client at `acp/build/install/llamatik-acp/bin/llamatik-acp` (same `--model` / `--server` options). It offers the same modes, slash commands, checklist, checks and saved conversations as the terminal; see [docs/command-line-and-acp.md](docs/command-line-and-acp.md).

With `--server` the agent uses the text model loaded on the server (same client as the IntelliJ plugin: discovery, device approval, resumable streaming). Local model and server cannot be mixed in one session.

### Commands in a session

| Command | What it does |
|---|---|
| `/context` | How full the context window is, by category |
| `/compact [what to keep]` | Summarize the conversation to free context |
| `/resume [n]` | List earlier conversations of this project, or continue number *n* (`llamatik --continue` picks up the latest) |
| `/undo` | Take back the edits of the last task (edits made by commands are not undone) |
| `/plan` | Plan mode: the agent can read and search but not edit or run anything |
| `/init` | Have the agent write `LLAMATIK.md`, the project notes it reads every time |
| `/diff`, `/status` | Uncommitted changes and git status |
| `/commit` | The model writes a commit message; you approve it and it commits |
| `/permissions` | Commands always allowed in this project (`add`, `remove <n>`) |
| `/mode [ask\|edits\|plan\|auto]` | How much the agent may do without asking; no name cycles. `edits` applies edits (you still see the diff) but asks about commands |
| `/redo`, `/rewind [chat\|code]` | Put undone edits back; forget the last task (its messages, its edits, or both) |
| `/agent [name\|off]` | Work in a role defined in `.llamatik/agents/<name>.md` |
| `/stats` | Tokens per second, prompt tokens and time spent this session |
| `/memory` | Notes saved with `#` |

Also: `@path` attaches a file (Tab completes paths and commands), `!cmd` runs a command and tells the agent about it, and `#note` saves a note to `.llamatik/memory.md` for this project. When asked to approve a command, answer `p` to always allow it in this project (saved in `.llamatik/permissions.txt`). The agent keeps a checklist for multi-step tasks and shows it as it works.

**Your own commands:** put a prompt in `.llamatik/commands/<name>.md` (in the project) or `~/.llamatik/commands/` and run it as `/<name> arguments`; `$ARGUMENTS` in the file is replaced by what you type after the name. Conversations are saved in `~/.llamatik/sessions/`.

### Working with it

**Checks after every edit.** Tell the agent what "correct" means and it sees its own mistakes at once:

```json
{ "hooks": { "afterEdit": ["./gradlew compileKotlin", "ktlint $FILES"], "timeoutSeconds": 300 } }
```

(or `--check "<command>"`, repeatable). After each change the commands run, and what they print goes back to the model as `file:line: message` diagnostics when the output has them.

**Project map.** The system prompt carries a compact list of the source files and what each declares, so a small model knows where things are before its first tool call (`agent.repoMapChars`, 0 turns it off; it is left out of windows under 6K tokens). **Project notes size:** only the first `agent.instructionChars` characters of `LLAMATIK.md` (default 2000, about 800 tokens) go into every request; the rest is cut, and the agent is told so. Raise it for a longer file (e.g. `"instructionChars": 6000`), keeping in mind that it takes room from small context windows every time. `@file` imports are separate: up to 3 files, 1500 characters each. **Auto-compact:** when the conversation fills more than `agent.autoCompactAt` (default 0.7) of what history may use, it is summarized before the next task. The spinner shows how full the window is.

**Piping and scripting.** `git diff | llamatik -p "review this"` gives the agent the piped text (read automatically when there is any; `--stdin` waits for slow producers). `llamatik -p "..." --output-format json` prints one JSON document (`success`, `result`, `toolCalls`, `editedFiles`, `checks`, `usage`) and sends everything else to stderr.

**Sandbox.** `--sandbox` (or `"sandbox": true`) runs the agent's commands with no network (loopback stays open for build daemons) and writes allowed only in the project, temp and build caches. It uses macOS Seatbelt or Linux `bwrap`; where neither exists, commands are refused rather than run unprotected. Your own `!cmd` is not sandboxed.

**Planner model.** `"planner": { "server": "big-box:8080" }` (or `--planner-model` / `--planner-server`) makes `/plan` use a second, stronger model; the main model carries out the plan. It is only loaded the first time you plan.

**Roles.** `.llamatik/agents/reviewer.md`:

```markdown
---
description: Reads code and finds bugs
tools: read_file, search_code, list_files
---
You review code. Report problems with file and line; never change anything.
```

`/agent reviewer` applies the instructions and refuses every tool outside `tools`. **While it works:** Esc (or Ctrl-C) stops the task; Esc first clears a half-typed message. What you type and send with Enter is passed to the agent before its next step. **Imports:** a line `@docs/style.md` in `LLAMATIK.md` is replaced by that file.

### Settings file

Like Claude Code, the CLI reads JSON settings files; later ones win, and command-line flags win over all of them:

| File | Purpose |
|---|---|
| `~/.llamatik/settings.json` | your defaults for every project |
| `<project>/.llamatik/settings.json` | shared with the project (commit it) |
| `<project>/.llamatik/settings.local.json` | yours, for this project only (keep it out of git) |
| `--config <file>` | one more file, read last |

`//` and `#` comments are allowed. Type `/config` in a session to see what is in effect.

```jsonc
{
  "model": "~/.llamatik/models/Qwen3-14B-Q8_0.gguf",   // or "server": "192.168.1.20" (not both)
  "inference": {                // the options of the Llamatik app
    "temperature": 0.7,         // 0 - 2
    "maxTokens": 8192,          // largest reply
    "contextSize": 16384,       // context window in tokens: raise it if the agent runs out of room
    "batchSize": 2048,
    "topP": 0.95,
    "topK": 40,
    "repeatPenalty": 1.1,
    "threads": 8,
    "gpuLayers": -1,            // 0 = CPU only, -1 = all layers, -2 = platform default
    "flashAttention": false,
    "useMmap": true
  },
  "agent": {                    // how the agent loop budgets its work
    "maxSteps": 30,             // model calls per task
    "maxToolCallsPerStep": 3,   // tool calls run per reply
    "temperature": 0.3,         // sampling temperature is capped to this while the agent works
    "charsPerToken": 2.5,       // lower = more cautious prompt sizing (source code is ~2.5-3)
    "maxResultChars": 16000,    // largest tool result sent to the model
    "instructionChars": 2000,   // how much of LLAMATIK.md is put in the prompt (500 - 100000)
    "outputReserveShare": 0.25, // share of the context kept free for the reply
    "thinking": false           // let reasoning models think before each reply (slower)
  },
  "auto": {                     // tuning to this machine (on by default); "auto": false turns it off
    "maxContext": 32768,        // never pick more context than this
    "memoryBudgetMB": 24000     // memory the model may use, if the detected one is wrong for you
  },
  "permissions": { "autoApprove": false }
}
```

### Tuning to your machine

You normally do not need to set `contextSize`, `threads`, `batchSize`, `gpuLayers` or `flashAttention`. With a local model the CLI reads the machine (RAM, the GPU memory macOS allows, performance cores) and the model file itself (its size, layers, KV heads, trained context) and chooses values that fit. For example, Qwen3-14B Q8 on a 32 GB M1 Pro gets a 19K context with flash attention and all layers on the GPU, because the weights (14.6 GB) plus two contexts of cache and buffers must stay inside the ~24 GB the GPU may use. A 1B model on the same machine gets its full 32K.

Anything you set in a settings file or as a flag wins over the tuned value. `/context` shows how full the context window is, by category. `/config` shows what was chosen and why; `--no-auto` or `"auto": false` turns it off. It does not run for `--server`, where the server decides.

If the agent forgets what it read, lower `agent.maxResultChars` or raise `auto.maxContext` / `inference.contextSize` (the model must support it and the memory must be there; a value that is too large fails with a GPU out-of-memory error).

---

## 📦 Use the libraries

```kotlin
dependencies {
    implementation("com.llamatik:agent-core:<version>")
    implementation("com.llamatik:agent-backends:<version>")
}
```

Try an unreleased build locally with `./gradlew publishToMavenLocal -PreleaseVersion=0.1.0-local` and add
`mavenLocal()` to the consumer.

---

## 🚀 Release

Publishing a GitHub release tagged `vX.Y.Z` runs `.github/workflows/publish-mavencentral.yml`: it tests, signs and
publishes `agent-core` and `agent-backends` as `X.Y.Z` to Maven Central (same `com.llamatik` namespace and
secrets as the Llamatik library: `MAVEN_CENTRAL_USERNAME`, `MAVEN_CENTRAL_PASSWORD`, `SIGNING_KEY`,
`SIGNING_PASSWORD`). Locally: `./gradlew publishToSonatype closeAndReleaseSonatypeStagingRepository` with the same
values as environment variables and `RELEASE_VERSION` set.

---

## 📜 License

This project is released under the [MIT License](./LICENSE). The **Llamatik name and logo are proprietary marks** owned by Ferran Pons and are not covered by the MIT License.

---

Built with ❤️ for the Kotlin community.
