# MegaSkill MCP v2

## Public contract and trust

Exactly five ordinary MCP tools are available in both STDIO and remote HTTPS. The former 17 tool names are not public aliases, including on the loopback MCP endpoint.

| Operation | Example arguments |
| --- | --- |
| browse skills | {} |
| browse documents | {"skill":"lab","prefix":"knowledge/","limit":20} |
| read instructions | {"skill":"lab"} |
| read archived revision | {"skill":"lab","path":"knowledge/notes.md","revision":7} |
| search | {"query":"water pump","skill":"lab","limit":5} |
| dated/filtered search | {"query":"pump","at":"2026-12-20T01:00:00Z","platform":"chatgpt"} |
| write | {"skill":"lab","path":"SKILL.md","mode":"create","text":"Research instructions","platform":"chatgpt","model":"unknown"} |
| history | {"skill":"lab","path":"knowledge/notes.md","platform":"claude"} |

Follow next_cursor for browse/history; read follows next_offset. For revision comparisons, pass both from_revision and to_revision with path. History without path lists structured idea events; filter by idea, status, query, platform, model, or time. Structured events use write with mode=event, event.revision, event.idea, event.status, event.note and event.expected_version. Include event without revision alongside document text to atomically link it to the resulting revision. Replace and append require the current document expected_version. Event version checks are independent of document version checks.

Each new revision and event records platform, model, platform_source, model_source and server recorded_at, with optional conversation_id, conversation_url and agent_id. Model is unknown if the client does not provide it; a model never implies its application. A client's explicit values are marked declared. An owner-configured registration can establish platform, never a model unless verified metadata becomes available. No caller-supplied platform_source or model_source is accepted. A conflicting platform is rejected. Platform slugs are extensible and canonicalized to lowercase; legacy_unknown is reserved for migration. Filesystem observations and authorized local administrative actions use explicit non-AI categories.

For a local STDIO client, configure its process environment MEGASKILL_MCP_PLATFORM=codex (or the actual AI application) alongside the existing MEGASKILL_HOME. This is a local owner-owned configuration; as with other loopback access, processes with the user's local token are trusted by the local OS boundary. Without this registration, pass platform explicitly in write.

For remote clients, the administrator can set gateway variable MCP_CLIENT_PLATFORMS to a JSON object mapping actual verified OAuth client IDs to canonical application IDs, e.g. {"<actual OAuth client ID>":"chatgpt"}. Only a validated OAuth client ID is matched. Dynamic registration names and user-agent strings are not proof of identity; unknown clients must explicitly declare the platform. Do not populate the mapping by guessing. An unset mapping leaves all remote clients in declared mode. No token, OAuth client ID, or credentials are stored as provenance. Conversation links must be HTTPS without query, fragment or userinfo; omit private links containing secrets.

Current search without platform/model filtering retains the existing Lucene retrieval, freshness and supersede options. Historical/global-prefix or provenance-filtered exact snapshot search prefilters the eligible revision set before keyword and vector ranking; it can be slower on large archives. The current scoped search's modified-time, recency, sort, max-per-document and superseded switches are not accepted in exact filtered mode. Results are linked to their own revision IDs. The authenticated remote scope excludes local connected folders.

## Local administration

The serving Java agent must already be running. Pipe an explicit JSON request to the existing JAR with --admin delete_document or --admin restore_version. This interface is not exposed through MCP. It uses the existing authenticated loopback channel and version checks; delete requires skill, path and expected_version. Restore requires skill, path, revision, expected_revision and expected_version. --admin get_status needs no input. Use these operations only with the owner's authorization. New admin revisions are recorded as non-AI actions.

## Upgrade and migration

1. Stop the serving agent normally. Back up the complete history folder (including any SQLite WAL files) and library originals. Keep indexes and model cache intact.
2. Validate the migration and rollback using a copy, with the same original library identity if exercising the real archive. The additive provenance_meta migration records version 1 on success; it preserves existing revision numbers, hashes, events and chunks. Existing origins are explicitly legacy_unknown, not inferred from author strings.
3. Upgrade the local agent, stdio adapters and Cloudflare gateway together. The v2 catalog cannot communicate with an old agent. Do not deploy until tests and backup are confirmed. Gateway deployment from main is automated, so develop on a branch.
4. Verify tools/list has exactly browse, search, read, write, history. Create a disposable skill from each of two actual AI clients and cross-read their history. Record the platform source, reported model (or unknown), any available conversation ID/URL and check that a conflicting registered platform is rejected.
5. If interrupted during a write, inspect read/history before retrying. A SQLite transaction stores origin, revision and optional linked event together. An intent is committed before replacing a file; on startup/reconciliation the surviving hash must match the intent to finish it. A recoverable history failure attempts a guarded rollback; an unresolved combined event or externally changed file is not reported as success. The storage remains local; the gateway does not persist conversation provenance.

## Efficiency baseline

Canonical compact MCP catalog: 17 -> 5 tools, 11,793 -> 5,652 UTF-8 bytes (about 52% smaller). The common task still takes one call per action; multi-event writes combine document and event into one request. This is a schema-size comparison, not a measured latency, token-cost or cross-model task-success benchmark. Actual two-client acceptance and comparative workload measurement remain necessary before production cutover.
