# Automatic document indexing with local multilingual embeddings

Index changing files with ONNX Runtime, multilingual E5 embeddings, Lucene HNSW and BM25 keyword search.

## From documents to vectors

Put supported text, PDF or Office documents alongside a skill's SKILL.md. The agent extracts text, creates bounded overlapping chunks, and computes multilingual E5 embeddings on the CPU. The pinned model and tokenizer are downloaded on first use; no remote embedding service is needed.

## Hybrid retrieval

Lucene stores the text and vectors. Semantic search retrieves conceptually similar passages through HNSW; BM25 provides keyword retrieval, including exact terms. Reciprocal rank fusion combines the candidate rankings. Source versions and character offsets make it possible to locate the underlying evidence.

## Automatic synchronization

A recursive filesystem watcher schedules indexing after edits. A periodic reconciliation covers missed events; SHA-256 checks help identify changed content. Removed files are removed from the index. Wait for indexing to complete when testing retrieval after an edit.

## Evaluate on your own documents

Start with a small multilingual collection and queries with known relevant sources. Measure recall and latency before increasing corpus size. Use the local diagnostics to distinguish embedding time from search and lock waits. Individual file extraction has safety bounds; large-corpus sharding is not yet implemented.

[Official website](https://megaskill.onmcp.run/guides/local-embeddings) · [Installation](../README.md) · [Architecture](ARCHITECTURE.md) · [Roadmap](ROADMAP.md)
