# Local document and knowledge history

History begins with the first successful capture by this agent. Old files on disk are imported as a baseline. Filesystem creation and modification dates are useful metadata, but they do not tell us what a previous file contained. A search for a time before that baseline returns no records.

## MCP v2 revision and event history

Use exact skill-relative paths from browse. Read current text with read, or supply revision for archived text. Use history with path for document revisions; use idea (optionally path) for structured event streams. History accepts platform/model filters, cursor, limit and at; compare two revisions with path, from_revision and to_revision. Search with at selects the last observed revision per document as of an inclusive timestamp.

The integer revision identifies an observation; the hexadecimal version identifies original file bytes. Reverting to identical bytes can produce a new revision with the same hash. No-op writes do not invent a new revision and return the existing revision's provenance. A structured event written with an unchanged document still has its own provenance. Local admin restore creates a new revision pointing to the restored revision.

Example event linked to an existing revision:
~~~json
{"skill":"lab","path":"notes.md","mode":"event","platform":"claude","event":{"idea":"H-1","status":"hypothesis","note":"A shorter exposure may preserve detail.","revision":3,"expected_version":"new"}}
~~~

For updates, read unfiltered history for the idea and use the latest event version as event.expected_version. With a document write, omit event.revision: the event is linked to the corresponding revision in the same SQLite transaction. Available statuses remain hypothesis, experiment, partial, verified, rejected, decision, obsolete and archived. The previous field links to the preceding event; last_verified_at tracks explicit verification, not inferred truth.

See [MCP v2](MCP-V2.md) for provenance, local administration and migration.

## Persistence and scope

- Each real library root gets its own SQLite database under MEGASKILL_HOME/history. Keep this directory outside the skill tree and private to the local account. Original files remain in the library. Lucene contains the current searchable view only.
- The journal uses WAL. A transaction writes the revision and its ordered references to SHA-256 chunks. Paragraph breaks anchor the chunks. Identical text is stored once per library. E5 inference is cached by chunk and model/preprocessing signature. Lucene still has its own live search structures. Historical keyword search uses FTS5, and historical vector ranking scans the selected snapshot with bounded top results. Large snapshots or previously unembedded intermediate revisions may take longer than a remote request timeout.
- UTF-8 source files support exact restore, including line endings and BOM. HTML also has an extracted search representation. Binary and legacy-encoded sources keep extracted text for reading and comparison only. Keep originals backed up separately. The current version of each supported file is captured before an MCP overwrite when needed. Writes are recorded before success is returned. Filesystem changes and SQLite commits are separate operations. A pending MCP write intent preserves its origin across the file/SQLite gap. On startup the agent verifies the surviving file hash before finishing the revision and linked event; conflicting outcomes remain explicit. Other filesystem changes are reconciled by the scanner. Transient edits between watcher scans may never be observed. Renames are separate path histories.
- Deleting a document removes it from current search but keeps its archived contents accessible to authorized history readers, including paired clients after gateway and agent updates. Reusing the same skill name and path in this library continues the same history. No automatic expiry or secure erase. Check retention requirements before importing sensitive data. SQLite is local and not encrypted by the application.
- Exit the agent normally before copying the complete history directory and original library for backup. Restore to the same library root. The history database cannot be regenerated from current files. Keep it when rebuilding Lucene. The first run with the new chunk format rebuilds the live index. Budget disk space for the archive, cached vectors and both index generations during an upgrade.
- The optional gateway forwards authorized calls. It does not store the history database. Update both the local serving agent and stdio adapters with the normal setup procedure. A new gateway catalog alone cannot add history to an older running agent.
