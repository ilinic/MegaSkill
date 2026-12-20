# Shared persistent knowledge for multiple AI agents

Use a shared local knowledge library with concurrent MCP reads, version-checked writes and performance diagnostics.

## Share knowledge, not chat transcripts

Multiple trusted MCP clients can use one running MegaSkill agent and the same skill library. Save reusable findings, decisions and references as ordinary documents. Later agents can find relevant passages without carrying the entire history of previous sessions.

## Know where knowledge came from

Each new AI write records platform provenance and can include model, agent and conversation metadata. Use `search` and `history` to filter by platform or model. Declared identity is not independently verified; absent model information remains unknown.

## Avoid silent overwrites

Read the current document and its SHA-256 version before modifying it. For an existing text file, `write` requires `expected_version` for replacement or append. Deletion is a local administrative operation. When VERSION_CONFLICT occurs, reread the file, merge the intended change and retry. Never blindly retry a write after an ambiguous timeout.

## Measure concurrency

The local agent uses shared indexing and search resources. Its asynchronous diagnostics record queue delays, mutation-lock waits, ONNX monitor waits, inference and Lucene timings. Run setup.bat report to inspect latency percentiles and detected conflicts. These measurements help identify contention before changing the architecture.

## Trust boundary

The paired account authorizes remote text edits; connect only trusted clients. External file editors do not participate in the agent's internal locks, and updates may take time to appear in search. The current design is not a distributed transactional database or a guarantee of race-free behavior under swarm-scale load.

[Official website](https://megaskill.onmcp.run/guides/multi-agent-memory) · [Installation](../README.md) · [Architecture](ARCHITECTURE.md)
