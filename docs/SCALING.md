# Scaling local knowledge to large corpora

## Catalogue and ingestion

SQLite remains the authoritative document/version/chunk store. A materialized current-document catalogue (keyed by skill and relative path) and per-skill counts are maintained transactionally by triggers. On upgrade, the catalogue is derived once from the existing revision log; no revisions or original files are changed by this migration.

`list_documents` now returns catalogued files rather than walking the filesystem. The first page and subsequent cursor pages use a primary-key range, with an O(1) stored count. Pass `after_path` from the returned `next_path` for deep pagination; legacy `offset` remains supported but is slower at large offsets. Catalogue pages are current snapshots, not frozen across requests. During initial ingestion they may be incomplete; the response exposes `indexing`. Unsupported/unreadable files are not guaranteed to appear until successfully catalogued. Current source access boundaries remain unchanged.

All configured roots receive filesystem watches where supported. Ordinary edits are coalesced into a bounded dirty-path queue. Startup, root changes, overflow, directory changes and periodic reconciliation still run a scan; unsupported or unavailable watches fall back to polling. Full hashing remains periodic and available on explicit scan. External traversal is streamed; the live Lucene reader is refreshed in batches. Huge directories still take time to initially enumerate, extract and embed. No full traversal is needed for an ordinary catalogue query.

## Stable source identity

Canonical local source roots are registered in the private history database. When a configured parent replaces a child (or vice versa), an unambiguous history from an inactive source is reassigned to the new scope without copying revisions or changing their IDs. The catalogue updates atomically. Source-linked idea events retain their original identity and are visible in the new scope. The registry cannot reconstruct old disconnected roots that were never recorded, and preexisting conflicting histories are deliberately not merged or deleted. Physical renames are not yet treated as identity-preserving moves.

## Historical search

A separate, rebuildable Lucene index stores a vector once per distinct document/chunk pair and merges adjacent validity intervals. It supports HNSW and BM25 with a validity-at-date filter, then resolves the exact observed revision and text from SQLite. A durable dirty-document queue tracks new revisions and source moves. The historical index is rebuilt asynchronously at low priority when live ingestion is idle. Commit the index before acknowledging work; interrupted work can safely replay.

`search_at_date` reports `retrieval_mode: temporal_ann` and `approximate: true` when this index is ready for the requested skill. If unavailable or incomplete, it falls back to the existing exact vector/FTS search (`exact_history`, `approximate: false`); that fallback can be slow on large histories. Historical rankings can differ from exact search, while temporal filtering and returned revision provenance are preserved. The derived index uses additional disk space; no duplicate original document files are created.

## Verification

Run tests without packaging: `mvn -B -f agent/pom.xml test`. Enable integration tests with `-Dmegaskill.integration=true` (quote the argument in PowerShell). Catalogue fixtures verify migration, edit/delete/reconnect, cursor and indexed query plan, including a 100,000-record synthetic catalogue. Set `-Dmegaskill.catalog.benchmark=1000000` for a larger synthetic catalogue. These measurements do not establish search latency or ingestion throughput for one million full documents. Test historical time boundaries, deletions, identity changes and external watcher behavior separately.
