# MegaSkill
Local-first, scalable knowledge for AI agents. One native Java agent, one optional Cloudflare MCP gateway, no browser extension. Source-only MVP (0.1.0); build and live end-to-end validation required before production.

## Developer handoff
Start with [AGENTS.md](AGENTS.md), [architecture](docs/ARCHITECTURE.md), [operations](docs/OPERATIONS.md) and [roadmap/status](docs/ROADMAP.md). They document decisions, code structure, actual deployment and known gaps; no earlier conversation is required.

## Windows — one-step setup
Clone this repository and double-click setup.bat, or run this single command from Command Prompt:
```
git clone https://github.com/ilinic/MegaSkill.git && call MegaSkill\setup.bat
```
Requires an installed JDK 21 or newer: JAVA_HOME, PATH or a JDK folder under %USERPROFILE%\.jdks (where IntelliJ IDEA downloads JDKs) is found automatically. The script uses installed Maven or downloads the pinned Apache Maven 3.9.11 ZIP with SHA-512 verification into local app data. It builds and tests locally, runs a packaged-JAR self-check (`--check`: multi-release Lucene, vector index, ONNX Runtime natives), starts javaw without a console (with the JDK Vector API module for faster HNSW search), and shows a system tray icon (DPI-aware Swing menu) while the model initializes. The first start opens the MegaSkill account page; sign in, create a device credential and paste it into the dialog. Cancel to use local MCP without pairing. Right-click the tray icon to open the library, connect/reconnect the account, enable remote edits, trigger indexing, view status or log, or exit. Remote edits require a one-time explicit opt-in and are saved locally. No separate GUI process, administrator privileges, Python, Docker or browser extension required. Use start_agent.bat without arguments for subsequent launches (no rebuild if the JAR exists). To update, exit the agent from the tray, pull changes and run setup.bat again; it will not rebuild over a running agent. CI checks PowerShell syntax and Java tests on Windows without packaging or opening an interactive desktop.

## Local use
Requires Java 21+ and Maven 3.9+ to build. The first startup downloads a pinned, checksum-verified multilingual E5-small ONNX model and tokenizer; DJL may also fetch its native tokenizer library. No OpenAI API key. CPU embeddings, Lucene hybrid search (HNSW + BM25/RRF), Tika extraction and filesystem-based versioned writes. Originals stay in your chosen skill folder. Retrieved passages are sent to the requesting AI.
```sh
mvn -f agent/pom.xml clean package
java -jar agent/target/megaskill.jar --serve --offline
```
Set MEGASKILL_SKILLS to a library folder and MEGASKILL_HOME to a separate app-data directory if desired. Defaults are ~/Documents/MegaSkills and %LOCALAPPDATA%/MegaSkill (Windows) or ~/.megaskill. Each skill is a directory containing SKILL.md plus any nested knowledge files. The agent scans every 30 seconds and also schedules rescans after tool writes. Routine scans skip files whose size and modification time are unchanged; a full SHA-256 reconciliation runs at startup, every hour and from the tray's "Scan knowledge now", so edits that keep size and timestamp are still found. SHA-256 versions identify content; Lucene atomically replaces the corresponding document block, removes deleted sources, and commits in batches. Text files that are not UTF-8 (for example Windows-1251) are decoded by Tika's charset detection. Individual files have safety limits (128 MiB / 8 million extracted characters); total corpus is not artificially capped, but single-index Lucene capacity and hardware remain finite; sharding is a future task.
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

## Windows scripts
Run `build_agent.bat` to build locally, `start_agent.bat --offline` for local-only mode, or `start_agent.bat --allow-remote-writes` after pairing. `test_all.bat` runs Java and Worker tests. `deploy_gateway.bat` deploys the configured Worker from your computer after tests and remote migrations. GitHub Actions only runs tests, TypeScript/PowerShell checks and audits; no package, release, deployment or artifact publication. Cloudflare has a separate Git-connected deployment for the Worker.

## Remote use
See [gateway deployment instructions](gateway/README.md). After deploy, sign in on the site, create a device credential, run `java -jar agent/target/megaskill.jar --pair` in a terminal, paste HTTPS origin and credential, then restart using `--serve`. Connect the same account in your MCP-capable AI client through OAuth. Local remote writes are disabled by default: use `--allow-remote-writes` to allow authorized connected clients to modify knowledge. No arbitrary OS commands; credentials must stay private. One active device per account. No requirement for paid Cloudflare tier, but quotas apply.

## Tools
list_skills, get_skill, list_documents, search_knowledge, read_document, create_skill, write_document, delete_document, get_status. Write create/replace/append use version checks; binary files are copied or edited locally by the user; index updates asynchronously. All returned paths are relative to the skill folder, exactly as tools accept them. Search returns path, hash, UTF-16 character offset in extracted text (not PDF page number) and `matched_by` (semantic and/or keyword). Queries longer than the 512-token model window are truncated for the semantic part. Concurrent internal edits serialized, external editors do not honor these locks. Never blindly retry a timed-out write.

## Status
Initial source implementation; first Windows run, real-model retrieval and gateway handshake were verified on the owner's PC on 11 December 2026 (see [roadmap](docs/ROADMAP.md)). Cloudflare Gateway is deployed at https://megaskill.onmcp.run and Google sign-in has been tested (Google OAuth testing audience). Windows desktop setup is source-based; native Windows tray and full remote-client compatibility require smoke testing. No repository credentials or private data committed. Read AGENTS.md. License MIT; gateway authentication adapted from ResearchTube.
