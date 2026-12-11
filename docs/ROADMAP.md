# Development status and next tasks
Updated December 11, 2026, from repository and recorded deployment checks. No prior conversation required.

## Verified baseline
Code through a787644e35adee7043520ac1f2db3bb2054cf880: GitHub Actions run 48709037048 completed successfully in all three jobs (Linux Java, Windows Java + PowerShell syntax, Gateway). Four Java tests cover path/version validation, tool schema, pairing config and tray icon drawing; seven gateway contract tests. npm production and development audits passed; earlier run 48706558470 explicitly reported 0 npm vulnerabilities. This is not a comprehensive Maven vulnerability audit or a full security certification. Actual Cloudflare deployment and /health, Google account sign-in and OAuth metadata were confirmed in initial setup; verify latest deployed revision separately. No interactive Windows desktop or real ONNX retrieval smoke test completed here. No confirmed end-to-end ChatGPT/Claude/Codex remote connection.

## Priorities for next agent
| ID | Priority | Task / acceptance |
|---|---|---|
| MS-01 | P0 | First launch on owner's Windows: clone, setup, tray, cached model, clean exit/restart; record exact failure/log if any. Verify Maven bootstrap hash and first-run download in practice. |
| MS-02 | P0 | Real model test: index known multilingual documents, semantic + keyword search, update/delete/restart consistency. Add opt-in integration tests; do not make every CI run download huge models. |
| MS-03 | P0 | End-to-end local STDIO and remote OAuth + relay. Test authorized and unauthorized calls, isolated accounts, reconnect, revocation, remote edit opt-in and ambiguous write timeout. |
| MS-04 | P1 | Correct skill-relative response paths and schema validation edges; stable pagination, useful source citations, bounded query length; add integration tests. |
| MS-05 | P1 | Index scale: avoid complete corpus rehash every 30s; WatchService + reconciliation, durable jobs, batched commits, recovery, memory/disk and throughput benchmarks. Preserve exact change/delete semantics. |
| MS-06 | P1 | Security review: document parsing sandbox/resource limits, path races/junctions, Windows credential protection, relay authorization and limits, dependency/SBOM scans. |
| MS-07 | P1 | Shard large Lucene indexes and use bounded streaming ingestion for large files, benchmark recall and latency vs corpus size. No arbitrary total knowledge quota. |
| MS-08 | P2 | Improve desktop onboarding, choose library/index folder, progress/status, autostart optional, robust upgrade/uninstall; standalone installer later if desired. |
| MS-09 | P2 | Public OAuth branding/privacy and verification, compatibility docs for ChatGPT/Codex/Claude/Antigravity, registry/Skills.sh discovery once validated. No unsupported claims or paid services. |

## Decisions / not implemented
Embedded Lucene chosen over separate Qdrant; ONNX CPU over Python/GPU requirement. Optional cloud Vector Store backend deferred: local first, no API keys. No browser extension. Current code does not implement native Agent Skills auto-discovery for every host; MCP clients may discover and retrieve instructions with tools. No binary upload over MCP, no arbitrary remote execution, no cross-account library sharing, no sharding yet, no installer bundled with JDK, no automatic Windows startup by default. Maintain security boundaries and don't equate unit tests with full product validation.

For parallel work: choose task ID/module, document the current commit and acceptance criteria, use separate worktree if editing overlaps, merge without overwriting concurrent changes. Update this file with tested results and remaining blockers. Do not change deployment credentials or source knowledge as a side effect.
