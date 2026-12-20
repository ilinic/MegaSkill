# Development status and next tasks
Updated December 11, 2026, from repository, deployment checks and a local run on the owner's Windows PC. No prior conversation required.

## Local history update, December 2026

Document revisions, dated hybrid search, restoration and independent idea events are implemented. See [HISTORY.md](HISTORY.md). Tested on synthetic libraries under Java 21 with real E5 inference, including rapid edits, conflict handling, restart, deletion, cache reuse, Unicode, scope checks and failed SQLite transactions. Benchmark large archives and mixed read/write workloads before tuning. File changes between external scans are not a complete audit trail.

## Verified baseline
Code through a787644e35adee7043520ac1f2db3bb2054cf880: GitHub Actions run 48709037048 completed successfully in all three jobs (Linux Java, Windows Java + PowerShell syntax, Gateway). npm production and development audits passed. This is not a comprehensive Maven vulnerability audit or a full security certification.

### Owner's Windows PC, 11 December 2026 (Windows 11 Pro, Amazon Corretto 21.0.13, Node 24.22, local run, not CI)
| Check | Result |
|---|---|
| setup.ps1 Maven bootstrap | VERIFIED: pinned Apache Maven 3.9.11 downloaded, SHA-512 matched, clean package + tests passed |
| First-run model download | VERIFIED: tokenizer.json and model_quantized.onnx (118 MB) downloaded and hash-checked |
| First start | FAILED, then FIXED: shaded JAR lacked `Multi-Release: true` -> `LinkageError: MemorySegmentIndexInputProvider is missing` when opening the Lucene index; the process exited silently because main caught only Exception. Fixed manifest, startup dialog now also covers LinkageError, setup runs `--check` before launch |
| Tray | VERIFIED: javaw starts with no console, Windows registers the tray icon, first online start opens the account page and shows "Connect MegaSkill account"; local MCP keeps working while that dialog is open. Menu clicks and Exit from the tray were not driven by the agent (owner check). FIXED: the native AWT tray menu ignored the owner's 225% display scaling (tiny text); it is now a Swing JPopupMenu, verified by screen capture to render at full scale above the taskbar |
| Local STDIO MCP | VERIFIED after fix: initialize, tools/list, list/get/search/read; path traversal and unknown skill rejected. FIXED: Cyrillic returned as `?` (System.out used the ANSI code page) |
| Retrieval quality (small RU/EN set) | FIXED: stop words made BM25 favour unrelated documents; now English question -> Russian document and Russian question -> English document rank first. FIXED: Windows-1251 text failed with MalformedInputException |
| Tray redesign (owner request) | DONE: menu reduced to Open knowledge folder / Account and status... / Exit, left-aligned without the icon gutter; status only as dot colour + tooltip; MegaSkill window (left click) with model download %, index, account state, credential field, account page and log. Rendered and checked off-screen at 225%; real right-click/left-click on the tray is an owner check |
| Folder watching | DONE: WatchService (recursive on Windows) with 1.5 s debounce replaces the 30 s polling and "Scan knowledge now"; 10-minute fallback scan + daily full reconcile remain (full scans index the last 7 days newest first). Integration test asserts a new file is found with no explicit scan |
| Remote edits | CHANGED by owner: always enabled for the paired account; preference and checkbox removed |
| Integration test | ADDED, PASSING: `KnowledgeIntegrationTest` (opt-in) covers cross-lingual search, legacy encoding, skill-relative paths, create/append/stale-version/delete, external edit/delete, same-size-and-mtime edit found only by full reconciliation, broken file error reporting, restart persistence |
| Gateway | VERIFIED live: /health 200, protected-resource and authorization-server metadata, unauthenticated tools/list. npm ci, tsc, 7 vitest tests, both npm audits: 0 vulnerabilities. Production not modified |
| Agent -> gateway relay | VERIFIED: WSS handshake reaches /relay; an invalid credential gets 401. FIXED: the 401 was not recognised (cause-chain bug) and the agent reconnected forever; now it stops with "Credential refused - pair again". FIXED: lost heartbeat/failed ping left the loop blocked as "Connected" forever |
| Real paired account + OAuth MCP client | OWNER-VERIFIED 12 Dec 2026: device paired from the MegaSkill window ("Gateway connected"), owner reports the remote connector works from an OpenAI MCP client. Two-account isolation and revocation NOT YET tested |
| Intermittent 401 from the OpenAI client (12 Dec 2026) | FIXED in gateway, pending deploy: access token TTL 5 min -> 24 h, refresh token 30 -> 365 days; sign-in session lifetime 7 days (default) -> 365 days, because access tokens are bound to it and every connector would have failed 7 days after authorization. Owner to confirm the 401s stop |
| Local MCP on the owner's running agent (12 Dec 2026) | VERIFIED: get_status/list_skills, create_skill + write_document, a file dropped on disk indexed by the watcher within 4 s, cross-lingual search (RU query -> EN doc, EN -> RU), deleting the folder removed it from the index. Observation: SKILL.md often outranks content documents (it summarises the topics) |

Also fixed: Knowledge.close() interrupted Lucene I/O (`ClosedChannelException`/`AlreadyClosedException` on exit during indexing) -> cooperative cancellation. Java tests: 6 (4 unit + RelayTest + opt-in integration).

## Priorities for next agent
| ID | Priority | Status | Task / acceptance |
|---|---|---|---|
| MS-01 | P0 | Mostly done | Owner to confirm the new tray menu, the MegaSkill window (credential paste -> Connected) and Exit -> update/restart from setup.bat on the real library. |
| MS-02 | P0 | Done (small set) | Extend the relevance set (more documents, PDFs/DOCX, recall@k) before tuning chunking or RRF weights. |
| MS-03 | P0 | Open | End-to-end remote: owner pairs the device, then an authorized MCP host calls get_status/list/search; unauthorized calls, second account isolation, reconnect, revocation, remote write with version check, ambiguous write timeout. Risk to check: the gateway answers initialize/tools/list without auth and returns 401 only on tools/call; some hosts start OAuth only on a 401 at connect time. |
| MS-04 | P1 | Done | Skill-relative paths in every response, query truncation, matched_by. Remaining: SKILL.md outranks content documents in search_knowledge (exclude or down-weight it; get_skill already returns it), stable pagination under concurrent edits, page/heading citations for PDFs. |
| MS-05 | P1 | Partly done | Done: WatchService with debounce, size+mtime fast scans with daily/startup SHA-256 reconciliation, newest-first full scans, file-date filters and freshness boost in search and 10-minute fallback scan, batched commits, cached failures, cooperative shutdown. Open: durable job queue, memory/disk/throughput benchmarks on a large corpus. |
| MS-06 | P1 | Open | Security review: document parsing sandbox/resource limits, path races/junctions, Windows credential protection (pair.json is plain JSON in the user profile), relay authorization and limits, dependency/SBOM scans. |
| MS-07 | P1 | Open | Shard large Lucene indexes and use bounded streaming ingestion for large files, benchmark recall and latency vs corpus size. No arbitrary total knowledge quota. |
| MS-08 | P2 | Partly done | Desktop onboarding. Done: model download percentage in tooltip and MegaSkill window, credential pasted in that window. Open: choose library/index folder, optional autostart, upgrade/uninstall; silence SLF4J/Log4j "no provider" log noise; standalone installer later. |
| MS-09 | P2 | Open | Public OAuth branding/privacy and verification, compatibility docs for ChatGPT/Codex/Claude/Antigravity, registry/Skills.sh discovery once validated. No unsupported claims or paid services. |

## Decisions / not implemented
Embedded Lucene chosen over separate Qdrant; ONNX CPU over Python/GPU requirement. Optional cloud Vector Store backend deferred: local first, no API keys. No browser extension. Current code does not implement native Agent Skills auto-discovery for every host; MCP clients may discover and retrieve instructions with tools. No binary upload over MCP, no arbitrary remote execution, no cross-account library sharing, no sharding yet, no installer bundled with JDK, no automatic Windows startup by default. Maintain security boundaries and don't equate unit tests with full product validation.

For parallel work: choose task ID/module, document the current commit and acceptance criteria, use separate worktree if editing overlaps, merge without overwriting concurrent changes. Update this file with tested results and remaining blockers. Do not change deployment credentials or source knowledge as a side effect.

## Diagnostics follow-up
Bounded asynchronous performance telemetry added; verify unit tests and live traces. Next: automated p50/p95/p99 report, concurrent stress tests with 3/10/50/100 agents and background indexing, measure diagnostics overhead, then decide whether to change locking/model scheduling. Trace only detected races/conflicts; no guarantee of race freedom.

Windows workflow simplified to one BAT entry point: setup.bat (safe update/build/start), setup.bat report (read-only diagnostics). The former build/start/test/deploy/report BAT wrappers have been removed. Verify interactive update on the owner's Windows checkout; no forced termination or source reset.

## Connected sources / local analysis update (13 December 2026)

Implemented local read-only folder sources, path settings, optional Windows CPU model provisioning, durable changed-fragment analysis and candidate idea events. See [CONNECTED-SOURCES.md](CONNECTED-SOURCES.md). Full model inference quality and production first-run download remain to be verified; no automatic confirmation or merging of hypotheses. Existing gateway deployment and local setup flow are unchanged.

## Stabilization & adaptive optimization update (13 December 2026)

- **ONNX batching:** Diagnosed `Batch embedding drift` (`IllegalStateException`) caused by mixing `[6..34]` token sequences under `model_quantized.onnx` dynamic quantization and globally disabling batching. Added bounded padding-ratio bucketing (`maxBatchLength`), per-band `driftBackoff`, divide-and-conquer split recovery, rate-limited safe local diagnostics, and real-model correctness tests (`EmbedderBatchIntegrationTest`). Single long-lived session with `clamp(cpus/2, 1, 4)` intra-op threads retained after measuring 4 vs 8 threads (`13.1` vs `13.0` emb/s).
- **Priority & historical indexing:** Added 6-level `IndexQueue` with aging, anti-starvation quota, streaming `ScanCursor`, and preemptible 32-chunk windows (`PriorityIndexingTest`), plus cooperative historical indexing slices in `TemporalIndex` yielding to foreground/urgent live work (`TemporalProgressTest`).
- **Structured knowledge events & telemetry:** Updated `shared/tools.json`, MCP instructions, `LocalModel.parse`, `docs/HISTORY.md`, and `PerfReport` summaries (`foreground_vs_background`, `index_priority`, `temporal_summary`, `sqlite_summary`), verified with isolated A/B telemetry and 16-client concurrent load tests (`PerformanceAndLoadIntegrationTest`). Still open: testing with 50–100 independent remote OAuth clients and large multi-hundred-thousand document live corpora.

## MCP v2 candidate (20 December 2026)

Canonical catalog: 5 tools instead of 17. Per-revision and per-event provenance, additive legacy migration and durable write intents implemented. See [MCP-V2.md](MCP-V2.md). Before merge/deploy: verify CI, migration against an isolated copy of the owner's real archive, and cross-reading of disposable writes from two actual authorized AI applications. No production changes in the development branch.
