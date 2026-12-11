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
| agent/pom.xml | Java 21, Maven, Lucene 9, ONNX Runtime, DJL tokenizers, Tika, Jackson, JUnit; shaded JAR packaging locally |
| Main.java | CLI modes, singleton lock, loopback authentication and HTTP, STDIO JSON-RPC, pair config, lifecycle |
| DesktopTray.java | AWT tray, status, browser pairing, remote-edit preference, rescan, logs and exit |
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
| setup.bat / setup.ps1 | local Windows bootstrap and javaw launch |
| start_agent.bat | fast tray restart; argument-bearing CLI invocation remains available |

## Storage
Default Windows setup resolves the actual Documents folder and creates MegaSkills within it. CLI defaults to user.home/Documents/MegaSkills unless MEGASKILL_SKILLS overrides it. MEGASKILL_HOME defaults to LOCALAPPDATA/MegaSkill on Windows and ~/.megaskill elsewhere.
```text
Documents/MegaSkills/
  example-skill/SKILL.md
  example-skill/knowledge/notes.md
  example-skill/knowledge/manual.pdf

%LOCALAPPDATA%/MegaSkill/
  models/e5-small-<pinned-revision>/
  indexes/<hash-of-library-root-model-and-chunk-version>/
  tools/                 # Maven cache if needed
  pair.json              # private device credential, never commit
  desktop.json           # remote-edit preference
  endpoint.json          # ephemeral local port and secret
  agent.lock
  agent.log / agent.previous.log
```
No separate SQLite/Qdrant service in local agent; current metadata/source manifest resides in Lucene. Cloudflare D1 is separate and is used only for auth and device identity. Preserve source files; index is rebuildable. Exit agent before deleting/rebuilding any index. Don't delete pair.json or originals as a routine reset.

## Indexing behavior
Every 30 seconds a low-priority scheduled worker scans accepted files under folders containing SKILL.md; tool writes trigger an additional scan. SHA-256 detects changes, including changes preserving size/time. Text is extracted into memory (128 MiB input, 8 million extracted-character safety limits). Chunks start at up to 1400 UTF-16 characters with overlap, shortened if the model token count exceeds 512. Use E5 passage:/query: prefixes and attention-mask mean pooling with L2 normalization. Source and chunk records share the file ID; Lucene updates the document block and removes deleted sources. Current implementation commits and refreshes per source; expensive on large libraries. Search combines filtered dense and lexical results by reciprocal rank fusion. Current single-index architecture and full-file hashing require benchmarks and later sharding/incremental jobs; no physical infinite-capacity claim.

## MCP contract
Nine tools are defined in shared/tools.json. Read list_skills, get_skill, list_documents, search_knowledge, read_document, get_status; write create_skill, write_document, delete_document. Skill is a directory name. Input paths are relative to that skill, with forward slashes. Current read/search/write responses may include the skill prefix: strip it before passing path back to a tool (known consistency issue). Version is SHA-256 of original file bytes, not extracted text. Read offsets are UTF-16 character offsets, not page numbers. Existing files need expected_version for replace/append/delete. Create must not overwrite. Remote binary upload/edit and deleting a whole skill are not provided by current tools; copy binaries locally. Remote write permission is set at the local agent. External editors do not share internal mutation locks. Results are bounded; top_k <=20 and read page <=24000 characters, write request text <=200000 characters, gateway message <=1 MiB. No arbitrary command or OS-wide filesystem access.

## Remote protocol and trust
MCP endpoint is the root URL (POST); GET root is the public site. OAuth discovery endpoints describe resource/issuer, authorization, token, JWKS and dynamic registration. Device credential is distinct from user OAuth access token. /api/pair requires logged-in same-origin browser session; token is displayed once and hashed in D1, with one active device/account. /relay verifies bearer token, then opens the user-specific room. Re-pairing revokes previous device. Room rechecks active device and correlates response ID to the actual socket; max 32 pending, timeout 25 seconds. Agent uses outbound WSS ping/pong and reconnection. Do not blindly retry timed-out writes (outcome may be unknown). Loopback uses random per-process secret and rejects browser Origin. Protect local files by OS account permissions. Threat review still needed for parser isolation, local credential storage, race conditions, revocation and MCP client approval.
