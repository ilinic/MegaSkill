# Local document and knowledge history

History begins with the first successful capture by this agent. Old files on disk are imported as a baseline. Filesystem creation and modification dates are useful metadata, but they do not tell us what a previous file contained. A search for a time before that baseline returns no records.

## Document tools

All paths are relative to the named skill. The skill and its SKILL.md must still exist. Use the exact names from list_documents. Call get_history with a known old path even if the document has since been deleted.

| Tool | Inputs after skill | Result |
| --- | --- | --- |
| get_history | path, optional at, offset, limit | newest revisions first, observed_at, created_at, modified_at, action, author, deletion and restore information |
| get_version | path, revision, optional offset and limit | archived source text or extracted text, at most 24,000 UTF-16 units per page plus surrogate safety |
| compare_versions | path, from_revision, to_revision, optional limit | exact differing span after trimming the common prefix and suffix, with bounded previews, lengths and deletion flags |
| search_at_date | query, at, optional top_k | hybrid search over the latest observed revision per path as of the inclusive timestamp |
| restore_version | path, revision, expected_revision, expected_version, optional author | a new revision pointing back to the restored revision |

The integer revision identifies an observation. The hexadecimal version identifies original file bytes. Reverting to the same bytes yields a different revision and the same SHA-256. An unchanged scan does not add a revision. Deletion creates a marker with its own version token. A restore always checks the current revision number and version, then checks the live file again. With a deletion marker it creates a file only if absent. Ordinary write_document and delete_document retain their SHA-256 contract. Author labels are self-reported, with filesystem and mcp defaults. They are not proof of identity.

Example flow with synthetic inputs

1. Call get_history with `{"skill":"lab","path":"notes.md"}`. Read the first item's revision and version. Use next_offset for older pages.
2. Inspect an older revision with `{"skill":"lab","path":"notes.md","revision":3}`. Compare using `{"skill":"lab","path":"notes.md","from_revision":3,"to_revision":7}`. For a truncated change use get_version at start_offset and follow next_offset.
3. Search with `{"skill":"lab","query":"photosynthesis","at":"2026-12-13T02:45:00Z"}`. Use an observed_at value from your own history. Search offsets refer to the indexed text. For HTML or a byte order mark this may differ from raw source offsets.
4. With authorization, call restore_version with revision 3, expected_revision 7 and the exact expected_version from step 1. A conflict requires a fresh read. After a timeout check the history and the file before any further edits.

## Idea events

An idea is a stable, case-sensitive name within a skill. Use record_knowledge_event for observations and decisions. An event can reference an immutable document revision in that same skill by supplying both path and revision. Superseding a claim leaves all previous notes available.

~~~json
{"skill":"lab","idea":"H-1","status":"hypothesis","note":"A shorter exposure may preserve detail.","expected_version":"new"}
~~~

Read get_knowledge_history with `{"skill":"lab","idea":"H-1"}` before adding the next event. Use the latest event hash as expected_version; if `VERSION_CONFLICT` occurs, reread `get_knowledge_history` and merge rather than overwriting concurrent events. Append a note explaining the evidence for the new status. The previous field links to the prior event. last_verified_at reports the most recent explicit verification as of each event. The agent does not infer that a newer document proves or refutes a claim. An empty `get_knowledge_history` list when Markdown files already exist is normal until `record_knowledge_event` (or optional local analysis) records events; `get_history` tracks document revisions independently.

Available statuses are hypothesis, experiment, partial, verified, rejected, decision, obsolete and archived. Modes apply to idea events. The default all returns the full timeline. current returns latest events excluding rejected, obsolete and archived. historical returns superseded or retired events. research includes hypotheses, experiments, partial, verified and rejected results. Optional filters include at, status, idea and a case-sensitive literal query over idea and note. Read unfiltered by status or mode for the latest write token. Use offset and limit for pagination.

Recommended `SKILL.md` pattern (e.g., for research skills such as `megascholar`):
```markdown
- Save detailed hypotheses, experiments, results or architectural decisions in Markdown (`write_document`), then link a structured event via `record_knowledge_event` using a stable `idea` ID (such as `MS-001`) and the returned `path` and `revision`.
- Skip `record_knowledge_event` for routine or minor edits.
- Check `get_knowledge_history` before updating an idea status so `expected_version` stays current.
```

## Persistence and scope

- Each real library root gets its own SQLite database under MEGASKILL_HOME/history. Keep this directory outside the skill tree and private to the local account. Original files remain in the library. Lucene contains the current searchable view only.
- The journal uses WAL. A transaction writes the revision and its ordered references to SHA-256 chunks. Paragraph breaks anchor the chunks. Identical text is stored once per library. E5 inference is cached by chunk and model/preprocessing signature. Lucene still has its own live search structures. Historical keyword search uses FTS5, and historical vector ranking scans the selected snapshot with bounded top results. Large snapshots or previously unembedded intermediate revisions may take longer than a remote request timeout.
- UTF-8 source files support exact restore, including line endings and BOM. HTML also has an extracted search representation. Binary and legacy-encoded sources keep extracted text for reading and comparison only. Keep originals backed up separately. The current version of each supported file is captured before an MCP overwrite when needed. Writes are recorded before success is returned. Filesystem changes and SQLite commits are separate operations. After a crash the scanner reconciles surviving files. Transient edits between watcher scans may never be observed. Renames are separate path histories.
- Deleting a document removes it from current search but keeps its archived contents accessible to authorized history readers, including paired clients after gateway and agent updates. Reusing the same skill name and path in this library continues the same history. No automatic expiry or secure erase. Check retention requirements before importing sensitive data. SQLite is local and not encrypted by the application.
- Exit the agent normally before copying the complete history directory and original library for backup. Restore to the same library root. The history database cannot be regenerated from current files. Keep it when rebuilding Lucene. The first run with the new chunk format rebuilds the live index. Budget disk space for the archive, cached vectors and both index generations during an upgrade.
- The optional gateway forwards authorized calls. It does not store the history database. Update both the local serving agent and stdio adapters with the normal setup procedure. A new gateway catalog alone cannot add history to an older running agent.
