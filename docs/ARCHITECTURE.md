# Architecture and design decisions

## Mission
MegaSkill turns a local folder of Agent Skills and supporting documents into a searchable knowledge library for AI agents. Keep SKILL.md compatible with ordinary skill conventions; retrieval is exposed via MCP rather than requiring a particular LLM vendor or Python runtime. Large libraries are not inserted wholesale into the model context. The AI reads instructions, searches, and retrieves bounded relevant excerpts. This repository is independent of ResearchTube (selected gateway auth/network design adapted from it).

## Components
```text
Local MCP client -> java -jar megaskill.jar --stdio
                 -> authenticated loopback HTTP -> single Java agent
Cloud MCP client -> HTTPS / on megaskill.onmcp.run
                 -> OAuth verified user -> per-user AgentRoom Durable Object
                 -> existing outbound WSS /relay -> same Java agent
Java agent -> files -> Tika / UTF-8 -> E5-small ONNX -> Lucene
           -> hybrid search (HNSW + BM25 + RRF) -> bounded excerpts
```
Cloudflare handles identity, device routing and transient request/results. It does not store the knowledge corpus. Retrieved passages travel through the gateway and to the requesting AI; do not imply end-to-end encrypted content from gateway. No inbound LAN port or public IP required. Local MCP can run offline after dependencies/models are cached.

## Code map
| File/module | Responsibility |
|---|---|
| agent/pom.xml | Java 21, Maven, Lucene 9, ONNX Runtime, DJL tokenizers, Tika, Jackson, JUnit; thin JAR with external runtime libraries, incremental local builds. The shaded manifest must keep `Multi-Release: true`: Lucene's Java 21 MMapDirectory provider lives in META-INF/versions/21 |
| Main.java | CLI modes (incl. `--check` packaged self-check), singleton lock, loopback authentication and HTTP, UTF-8 STDIO JSON-RPC, pair config, lifecycle |
| DesktopTray.java | AWT TrayIcon; status = dot colour (green ready+connected, amber starting/indexing/not connected, red errors or refused credential) and tooltip. Right-click: Swing JPopupMenu with custom-painted left-aligned items (Open knowledge folder, Account and status..., Exit), positioned inside the screen work area via an invisible owner window (native AWT tray menus ignore display scaling). Left click or the menu opens the MegaSkill window: model (download %), library, index, account state, credential field + Connect, account page, folder and log buttons |
| History.java, HistorySearch.java | Local SQLite revision manifests, chunk and embedding reuse, immutable decisions, FTS5 and vector retrieval as of an observation time |
| Knowledge.java | file scan, extraction, chunking, Lucene index and search, tool operations |
| Embedder.java | pinned multilingual E5-small model/tokenizer downloads, hash verification, CPU inference and normalized 384-d vectors |
| Filesafe.java | relative path validation, symlink checks, SHA-256 versions, atomic text writes |
| Relay.java | outbound WSS, heartbeat, reconnect, bounded request executor and correlated replies |
| shared/tools.json | canonical tool catalog for Java and TypeScript |
| gateway/src/index.ts | HTTP routing, OAuth discovery, device pairing/revocation, health |
| gateway/src/auth.ts | Better Auth, Google/Microsoft provider configuration, MCP OAuth |
| gateway/src/room.ts | per-user Durable Object, current device socket, pending requests |
| gateway/src/mcp.ts | stateless Streamable HTTP MCP adapter |
| gateway/src/pages.ts | website, login, consent and account UI |
| gateway/migrations/ | D1 auth/device schema |
| setup.bat / setup.ps1 | sole Windows entry point; wait for clean exit, pull main, local build/self-check, javaw launch; report mode is read-only |

## Storage
Default Windows setup resolves the actual Documents folder and creates MegaSkills within it. CLI defaults to user.home/Documents/MegaSkills unless MEGASKILL_SKILLS overrides it. MEGASKILL_HOME defaults to LOCALAPPDATA/MegaSkill on Windows and ~/.megaskill elsewhere.
```text
Documents/MegaSkills/
  example-skill/SKILL.md
  example-skill/knowledge/notes.md
  example-skill/knowledge/manual.pdf

%LOCALAPPDATA%/MegaSkill/
  models/e5-small-<pinned-revision>/
  history/<hash-of-library-root>.sqlite  # durable local archive, back up separately
  indexes/<hash-of-library-root-model-and-chunk-version>/
  tools/                 # Maven cache if needed
  pair.json              # private device credential, never commit
  desktop.json           # legacy remote-edit preference, no longer read
  endpoint.json          # ephemeral local port and secret
  agent.lock
  agent.log / agent.previous.log
```
The current search index is in Lucene. Embedded SQLite holds the [durable history](HISTORY.md) and vector cache. No database service is required. Cloudflare D1 is separate and is used only for auth and device identity. Preserve source files; index is rebuildable. Exit agent before deleting/rebuilding any index. Don't delete pair.json or originals as a routine reset.

## Indexing behavior
The library is watched with the OS file watcher (`WatchService`; on Windows one recursive `FILE_TREE` registration, elsewhere per-directory registration that follows new folders). Events are debounced (`DEBOUNCE_MS`, 1.5 s) into one fast scan on a low-priority worker. Because watchers can miss events (overflow, network drives, cloud-sync folders), a fallback scan still runs every 10 minutes (`FALLBACK_SCAN_MS`), or every 30 seconds if watching is unavailable; tool writes trigger an additional scan. Each file has a `kind=stat` record (size, mtime, last failure) sharing its `source` term, so replacing or deleting the source also replaces/drops the stat. Routine scans skip files whose size and mtime match the stat record; files that failed keep reporting their error without being re-parsed until they change. A full SHA-256 reconciliation (every file hashed, catching edits that preserve size and mtime) runs on the first scan after start and daily (`FULL_SCAN_MS`); the watcher and the size+mtime check catch ordinary edits, so the full pass only guards against edits that preserve size and mtime. A full scan first walks metadata only and enqueues up to 512 files modified within 7 days, newest first (`Recency`), then runs the ordinary pass without them. Chunk and card records carry the file modification time (`modified`, LongPoint; `modified_ms` stored); `search_knowledge` filters on it with `modified_after` (inclusive) / `modified_before` (exclusive), reports `modified_at`, and multiplies the fused score by 1 + 0.10 x 0.5^(age/half-life) (default 90 days, `recency_half_life_days=0` disables). Results are capped per file (`max_per_document`, default 2); `sort=modified` reorders the relevance-selected top-k by file modification time instead of ranking by date alone. Documents can declare themselves obsolete with an explicit marker in their first or last chunk (`SupersedeMarker`: a line starting with uppercase `SUPERSEDED`, optionally after `Status:`/`Статус:` and Markdown decoration, or a `superseded_by:` key); the first `.md` link on that line becomes `superseded_by`. Marked documents get the same 0.65 attenuation and `include_superseded=false` filtering as local-model verdicts, without needing the local model or a similar newer document. SKILL.md, README.md, logs and code are never marked. A marked document never counts as the newer version in a local-model verdict: such verdicts are refused when recorded, ignored at index time and cleared at startup. Superseded chunks are retrieved in a separate, smaller candidate pool (dense and BM25), so many near-identical old revisions cannot push the current version out of the candidate lists before attenuation. `INDEX_SCHEMA` on source records forces a rebuild of older blocks from cached embeddings on the next full scan. UTF-8 is decoded strictly; other text encodings fall back to Tika charset detection. Text is extracted into memory (128 MiB input, 8 million extracted-character safety limits). Non-overlapping chunks preserve exact text, prefer paragraph boundaries and stop at 1400 UTF-16 units or sooner to stay within 512 model tokens. Use E5 passage:/query: prefixes and attention-mask mean pooling with L2 normalization. Source and chunk records share the file ID; Lucene updates the document block and removes deleted sources. Searches see changes through near-real-time refresh after each file; commits happen every 64 changed files and at the end of a scan, so a crash loses only uncommitted work, which the next scan redoes. Shutdown is cooperative: the indexer stops between files/chunks and is never interrupted inside Lucene I/O (interrupts close Lucene channels and can make the IndexWriter unusable). Search combines filtered dense and lexical results by reciprocal rank fusion. Each scan walks the library (cheap metadata reads for unchanged files); WatchService is implemented. Durable jobs, sharding and large-corpus benchmarks remain future work; no physical infinite-capacity claim. Lexical queries drop English/Russian stop words on the query side only (index analyzer unchanged), so BM25 does not reward function words; RRF fuses the dense and lexical lists and each result reports `matched_by`.

## MCP contract
The catalog in shared/tools.json includes [seven history tools](HISTORY.md) alongside the original nine. Read list_skills, get_skill, list_documents, search_knowledge, read_document, get_status; write create_skill, write_document, delete_document. Skill is a directory name. Input paths are relative to that skill, with forward slashes. All responses (read, search, write, delete) return paths relative to the skill, identical to the accepted input form, plus the `skill` name. Semantic queries are truncated to the 512-token model window. get_status also reports `indexed_files`, `last_full_scan_ms` and `watching`. Version is SHA-256 of original file bytes, not extracted text. Read offsets are UTF-16 character offsets, not page numbers. Existing files need expected_version for replace/append/delete. Create must not overwrite. Remote binary upload/edit and deleting a whole skill are not provided by current tools; copy binaries locally. Remote writes are enabled for the paired account (owner decision 11 Dec 2026; `--allow-remote-writes` is accepted and ignored); every write still needs expected_version for existing files. External editors do not share internal mutation locks. Results are bounded; top_k <=20 and read page <=24000 characters, write request text <=200000 characters, gateway message <=1 MiB. No arbitrary command or OS-wide filesystem access.

## Remote protocol and trust
MCP endpoint is the root URL (POST); GET root is the public site. OAuth discovery endpoints describe resource/issuer, authorization, token, JWKS and dynamic registration. Device credential is distinct from user OAuth access token. OAuth access tokens are JWTs valid for 24 hours; refresh tokens 365 days, renewed on each refresh (owner decision: connectors must not drop). Access tokens carry the sign-in session id and Better Auth rejects them once that session ends, so the session lifetime equals the refresh-token lifetime (`SESSION_TTL`, 365 days, not extended by refreshes). Consequences: a connector needs a new sign-in at most once a year; signing out on the account page immediately disconnects every connected AI client (it is the kill switch). With the earlier 5-minute access tokens ChatGPT intermittently got 401 on single tool calls. /api/pair requires logged-in same-origin browser session; token is displayed once and hashed in D1, with one active device/account. /relay verifies bearer token, then opens the user-specific room. Re-pairing revokes previous device. Room rechecks active device and correlates response ID to the actual socket; max 32 pending, timeout 25 seconds. Agent sends a text "ping" every 20 s; the room auto-answers "pong". With no inbound frame for 65 s the agent aborts the socket and reconnects with backoff (WebSocket.abort() does not invoke the listener, so the loop is released explicitly). A refused upgrade (HTTP 401/403, found anywhere in the JDK's CompletionException -> WebSocketHandshakeException chain) stops reconnecting and shows "Credential refused - pair again". Do not blindly retry timed-out writes (outcome may be unknown). Loopback uses random per-process secret and rejects browser Origin. Protect local files by OS account permissions. Threat review still needed for parser isolation, local credential storage, race conditions, revocation and MCP client approval.
