# MegaSkill — One Knowledge Base for Your AI Agents

**Keep your knowledge. Change your AI. Continue where you left off.**

MegaSkill is an open-source, local-first Model Context Protocol (MCP) server that gives AI agents persistent memory, a shared document knowledge base, and versioned research history across sessions. It automatically indexes Agent Skills and local documents, combines multilingual semantic vector search with full-text BM25 retrieval, and lets authorized agents retrieve and maintain knowledge without loading entire libraries into their context windows.

Use MegaSkill with compatible MCP clients such as Codex, Claude Code, Gemini CLI and Antigravity. CPU embeddings, an embedded Lucene search engine and SQLite history run locally without a paid vector database or embedding API key. An optional local LLM organizes knowledge through document cards, contextual retrieval and bilingual search terms; the interactive search path does not require an LLM call. An optional OAuth-enabled gateway connects compatible remote AI clients to managed knowledge libraries.

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
![Java 21+](https://img.shields.io/badge/Java-21%2B-orange)
![Protocol: MCP](https://img.shields.io/badge/Protocol-MCP-blue)
![Local-first](https://img.shields.io/badge/Architecture-local--first-green)

[Project website](https://megaskill.onmcp.run/) · [Quick start](#windows--one-step-setup) · [Architecture](docs/ARCHITECTURE.md) · [Agent handoff](AGENTS.md)

## Install with AI

Ask your local AI coding agent (Codex, Claude Code, Gemini CLI, Antigravity, or another MCP-capable agent with terminal access):

> Install MegaSkill from https://github.com/ilinic/MegaSkill and connect it to yourself as a persistent knowledge base.

Agents: follow the [AI installation instructions in AGENTS.md](AGENTS.md#installation-by-ai-agents). Build locally using the existing setup; no GitHub release, cloud deployment or account is required for local MCP. Ask for permission where the host requires it.

## Why MegaSkill?

Your AI models can change, but your accumulated research, decisions and project knowledge should not disappear with them. MegaSkill gives compatible AI clients a shared, searchable library on your own computer. Five MCP tools cover discovery, search, reading, writing and history, so agents can focus on the task rather than navigating a large tool catalog.

Every new AI write records platform provenance; model and conversation details are retained when supplied. Search and history can filter by platform or model. Declared identity is not independently verified, and missing model information remains unknown.

An ordinary AI skill teaches an agent **how to work**. But as research accumulates, static instructions and supporting documents become increasingly difficult to navigate within a limited model context. Semantic retrieval is not built into the ordinary skill-file format.

MegaSkill adds a persistent, searchable knowledge layer. Keep your instructions in SKILL.md, collect research, manuals, decisions and lessons alongside them, and let your AI retrieve only the evidence relevant to its current task. Authorized agents can contribute new findings instead of starting from scratch in every session.

| Conventional skill files | MegaSkill |
| --- | --- |
| Instructions and supporting files | Instructions plus an automatically indexed knowledge library |
| Retrieval depends on the host and its file tools | Multilingual semantic vector search combined with keyword search |
| Context limits constrain what can be read at once | Relevant excerpts retrieved on demand through MCP |
| Knowledge maintained manually or with host-specific tools | Agents can add and update documents through versioned MCP tools |

### Key capabilities

- **Persistent AI agent memory:** retain project context, research, technical decisions and evidence across conversations; share managed knowledge among authorized agents through MCP.
- **Search existing local folders:** index selected directories without copying or modifying their files. Connected folders are read-only and accessible through local MCP, not the remote gateway. See [connected folders](docs/CONNECTED-SOURCES.md).
- **Temporal semantic search:** retrieve the observed state of a knowledge library at a past date, with source revision provenance. A separate historical Lucene index supports date-filtered hybrid search; an exact historical fallback is available. See [scaling and temporal retrieval](docs/SCALING.md).
- **Research knowledge management:** track hypotheses, experiments, partial results, verified findings, rejected ideas and decisions as explicit versioned events. Agents can link events to document revisions.
- **Contextual RAG and document cards:** optional local Qwen3/llama.cpp analysis creates concise document summaries, topics, types and bilingual Russian/English search terms per revision. Card embeddings and contextual BM25 improve retrieval while preserving verbatim source excerpts. Search works without the local LLM.
- **Knowledge map and document organization:** `browse` helps agents navigate skills and documents with pagination. Filter retrieval by document type and path; potentially superseded documents are retained, annotated and down-ranked rather than deleted.
- **Responsive incremental indexing:** priority queues favor agent writes and recently read files, while background and historical indexing yield to foreground work. Embedded document catalogs support cursor pagination.

- **[Document and idea history](docs/HISTORY.md):** compare revisions, search an earlier snapshot, restore UTF-8 text as a new revision and keep an independent timeline of research decisions. History stays in a local SQLite database. Deleted documents remain accessible to authorized history readers.

- **Growing knowledge library:** no artificial total-corpus quota; actual capacity depends on hardware and index limits.
- **Hybrid retrieval:** multilingual E5 embeddings, Lucene HNSW vector search and BM25 keyword search fused with reciprocal rank fusion.
- **Local-first:** original documents and indexes live on your computer; embeddings run on the CPU without a paid vector database or embedding API key.
- **Automatic indexing:** filesystem watching keeps the library synchronized with additions, edits and deletions.
- **Reusable across AI clients:** local MCP over stdio or an optional OAuth-enabled Cloudflare gateway for remote MCP clients.
- **Agent-maintained knowledge:** version-checked creation and editing of text documents; deletion and restoration are local administrative actions.

## Use cases for AI agents

| Use case | How MegaSkill helps |
| --- | --- |
| AI coding assistant memory | Retrieve project architecture, decisions, specifications and lessons across sessions. |
| Multi-agent research | Share sources, findings and experiments through a persistent managed library. |
| Local document search and RAG | Search notes, manuals, PDFs and supported documents using semantic and keyword retrieval. |
| Agent Skills knowledge base | Keep SKILL.md instructions concise while retrieving supporting knowledge on demand. |
| Scientific and engineering research | Record hypotheses and evidence, compare revisions and search previous knowledge states. |

## How it works

~~~mermaid
flowchart LR
    A[Local AI client] -->|MCP| B[Local Java agent]
    C[Remote AI client] -->|OAuth / MCP| D[Cloudflare gateway]
    D -->|Outbound relay| B
    E[Managed Agent Skills and documents] -->|Watch and index| B
    G[Connected local folders] -->|Read-only local access| B
    B --> F[CPU embeddings + Lucene hybrid search]
    B --> H[SQLite revisions and idea history]
    H --> I[Temporal search index]
    H --> J[Optional local LLM document cards]
    J --> F
    F -->|Relevant excerpts| B
~~~

The gateway routes authorized requests to the local agent; it does not host the document corpus. Retrieved passages travel to the requesting AI, through the gateway for remote clients. Connected local folders and their archived contents are not exposed through the remote gateway. Document history starts with the first observed revision; it cannot reconstruct changes made before indexing.

**Project status:** early working implementation, version 0.1.0. Windows setup, local retrieval and a paired OpenAI MCP client have been exercised; broader interoperability, security and large-library benchmarks remain open. See [MCP v2](docs/MCP-V2.md) for the current interface and upgrade checks.

## Technical guides

- [Agent Skills with expandable knowledge and vector search](docs/agent-skills.md)
- [Local RAG without embedding API keys or cloud vector storage](docs/local-rag.md)
- [Shared persistent knowledge for multiple AI agents](docs/multi-agent-memory.md)
- [Open-source MCP knowledge base server for AI agents](docs/mcp-knowledge-base.md)
- [Automatic document indexing with local multilingual embeddings](docs/local-embeddings.md)
- [A local alternative to managed cloud vector stores](docs/vector-store-alternative.md)
- [Versioned document history and research idea tracking](docs/HISTORY.md)
- [Temporal semantic search and large-corpus indexing](docs/SCALING.md)
- [Connected local folders and optional local LLM analysis](docs/CONNECTED-SOURCES.md)
- [MCP v2: five tools and revision provenance](docs/MCP-V2.md)

## Developer handoff
Start with [AGENTS.md](AGENTS.md), [architecture](docs/ARCHITECTURE.md), [operations](docs/OPERATIONS.md) and [MCP v2](docs/MCP-V2.md). They document decisions, code structure, actual deployment and known gaps; no earlier conversation is required.

## Windows — one-step setup
Clone this repository and double-click setup.bat, or run this single command from Command Prompt:
```
git clone https://github.com/ilinic/MegaSkill.git && call MegaSkill\setup.bat
```
Requires an installed JDK 21 or newer: JAVA_HOME, PATH or a JDK folder under %USERPROFILE%\.jdks (where IntelliJ IDEA downloads JDKs) is found automatically. The script uses installed Maven or downloads the pinned Apache Maven 3.9.11 ZIP with SHA-512 verification into local app data. It builds and tests locally, runs a packaged-JAR self-check (`--check`: multi-release Lucene, vector index, ONNX Runtime natives), starts javaw without a console (with the JDK Vector API module for faster HNSW search), and shows a system tray icon (DPI-aware Swing menu) while the model initializes. The first start opens the MegaSkill account page; sign in, create a device credential and paste it into the dialog. Cancel to use local MCP without pairing. Right-click the tray icon to open the knowledge folder, open Account and status, or exit. The MegaSkill window shows model download progress, indexing and account status, and provides account connection and log controls. Remote text edits are enabled for the paired OAuth-authorized account; connect only trusted clients. No separate GUI process, administrator privileges, Python, Docker or browser extension required. For every subsequent update or launch, double-click setup.bat again. If MegaSkill is running, the script waits for you to exit it from the tray and press Enter (Q cancels). It then pulls origin/main with --ff-only, refuses tracked local changes, builds/tests and self-checks the JAR, and launches the tray. It also checks existing build JARs for Windows file locks (local MCP stdio adapters can outlive the tray), prompts to close them and shows candidate Java PIDs without terminating anything. Maven writes its full output to %LOCALAPPDATA%/MegaSkill/build.log (previous build retained). It does not terminate Java, overwrite local source changes, or deploy the Worker. CI checks PowerShell syntax and Java tests on Windows without packaging or opening an interactive desktop.

## Local use
Requires Java 21+ and Maven 3.9+ to build. The first startup downloads a pinned, checksum-verified multilingual E5-small ONNX model and tokenizer; DJL may also fetch its native tokenizer library. No OpenAI API key. CPU embeddings, Lucene hybrid search (HNSW + BM25/RRF), Tika extraction and filesystem-based versioned writes. Originals stay in your chosen skill folder. Retrieved passages are sent to the requesting AI.
```sh
mvn -f agent/pom.xml clean package
java -jar agent/target/megaskill.jar --serve --offline
```
Set MEGASKILL_SKILLS to a library folder and MEGASKILL_HOME to a separate app-data directory if desired. Defaults are ~/Documents/MegaSkills and %LOCALAPPDATA%/MegaSkill (Windows) or ~/.megaskill. Each skill is a directory containing SKILL.md plus any nested knowledge files. The agent watches the library recursively, debounces events for 1.5 seconds and schedules rescans after tool writes. A fallback scan runs every 10 minutes (every 30 seconds if watching is unavailable). Routine scans skip files whose size and modification time are unchanged; a full SHA-256 reconciliation runs at startup and once a day, so edits that keep size and timestamp are still found. Full scans index files modified in the last 7 days first, newest first. search returns each hit's file modification time (modified_at), accepts modified_after/modified_before filters and applies a mild freshness boost (at most +10%, halving every 90 days; recency_half_life_days=0 turns it off). Results carry at most two excerpts per file (max_per_document) and can be reordered newest first with sort=modified; selection is always by relevance. To retire an old version, add a line such as `> **SUPERSEDED** by [Spec 1.15](final-spec-v1-15.md)` at the start or end of the document: search then attenuates it, can exclude it with include_superseded=false and reports superseded_by. SHA-256 versions identify content; Lucene atomically replaces the corresponding document block, removes deleted sources, and commits in batches. Text files that are not UTF-8 (for example Windows-1251) are decoded by Tika's charset detection. Individual files have safety limits (128 MiB / 8 million extracted characters); total corpus is not artificially capped, but single-index Lucene capacity and hardware remain finite; sharding is a future task.
```text
MegaSkills/
  startup/
    SKILL.md
    knowledge/notes.md
    knowledge/book.pdf
```
Local MCP clients (Codex, Claude Code, Antigravity) use stdio:
```json
{"mcpServers":{"megaskill":{"command":"java","args":["-jar","/absolute/path/megaskill.jar","--stdio"]}}}
```
Start the primary agent separately. The stdio adapter uses a private authenticated loopback connection to that single process; no duplicate index/model. Configure using each client's actual config syntax.

## Windows commands
`setup.bat` is the single Windows entry point for normal update, build and launch. `setup.bat report` reads performance diagnostics without updating or stopping the agent. For developers, use the Maven/Node commands in [operations](docs/OPERATIONS.md), including headless launch, tests and authorized manual Worker deployment. GitHub Actions only runs tests, TypeScript/PowerShell checks and audits; no package, release, deployment or artifact publication. Cloudflare has a separate Git-connected deployment for the Worker.

## Remote use
See [gateway deployment instructions](gateway/README.md). After deploy, sign in on the site, create a device credential, run `java -jar agent/target/megaskill.jar --pair` in a terminal, paste HTTPS origin and credential, then restart using `--serve`. Connect the same account in your MCP-capable AI client through OAuth. Authorized clients of the paired account can create and edit text files in the library (with version checks and platform provenance). Deletion and restoration are local administrative actions. No arbitrary OS commands; credentials must stay private. One active device per account. No requirement for paid Cloudflare tier, but quotas apply.

## MCP v2 tools

The public catalog contains exactly five tools. The v1 names are no longer exposed.

| Tool | Common arguments |
| --- | --- |
| browse | optional skill, prefix, cursor, limit |
| search | query; optional skill, at, doc_type, prefix, platform, model, limit |
| read | skill; optional path (defaults to SKILL.md), revision, offset, limit |
| write | skill, path, mode; text for document writes; expected_version for replace/append; platform unless registered; optional model, conversation_id, conversation_url, agent_id and event |
| history | skill; optional path, idea, cursor, limit, platform, model, from_revision and to_revision |

Use browse, then read to obtain skill instructions. Search returns versioned excerpts; specify at for historical retrieval. Write creates skills by creating SKILL.md; subsequent replace/append operations require the current SHA-256 version. A structured event can be included in the same write or recorded with mode=event against an existing revision. History returns provenance of every revision/event. See [MCP v2 and migration](docs/MCP-V2.md) and [history guide](docs/HISTORY.md).

Deletion, restoration and diagnostic status are local CLI operations, not public MCP tools. Remote access remains restricted to the paired account; connected folders remain local-only and read-only. Never retry ambiguous writes before checking state.


## Status
Windows setup, real-model retrieval, file watching and gateway handshake were verified on the owner's PC on 11–12 December 2026. The owner also reported successful remote use from an OpenAI MCP client. Cloudflare Gateway is deployed at https://megaskill.onmcp.run and Google sign-in has been tested (Google OAuth testing audience). Remaining tray interactions, remote security checks, additional client compatibility and large-library performance require further validation. No repository credentials or private data committed. Read AGENTS.md. License MIT; gateway authentication adapted from ResearchTube.

## Performance diagnostics
See [docs/DIAGNOSTICS.md](docs/DIAGNOSTICS.md). Local serving JVM records bounded asynchronous performance traces, queue/lock waits, retrieval/index phases and detected version conflicts. No document or query content in performance logs.

Run `setup.bat report` for an offline JSON summary of latency percentiles and bottlenecks. Set `MEGASKILL_PERF_LOG=0` before starting the agent to disable recording for comparison.

Local builds now use a thin `agent/target/megaskill.jar` and `agent/target/lib/`. Keep them together; existing MCP JAR paths remain valid. `setup.bat` skips unchanged verified builds, incrementally rebuilds changed sources, and performs a clean build when required. Parallel test JVMs and downloads are bounded; console output and build.log remain available.

## Connected folders and optional local AI

Paste absolute paths into the multiline Folders to index field, optionally enable the local language model, and save. See [Connected folders and local analysis](docs/CONNECTED-SOURCES.md) for details, privacy boundaries and model requirements.
