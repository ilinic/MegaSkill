# A local alternative to managed cloud vector stores

Compare a local-first knowledge index with hosted vector storage for AI agent retrieval.

## Why consider a local index?

A managed vector store can simplify indexing, availability and operational maintenance. A local index instead keeps original documents and embeddings on your own computer, avoids recurring hosted vector-storage fees for that library and allows local use without an embedding API key.

## What MegaSkill provides

MegaSkill uses embedded Apache Lucene for HNSW and BM25 retrieval, ONNX Runtime for local embeddings and ordinary skill folders for source files. MCP exposes a common tool interface to compatible AI agents. A separate database server is not required.

## Trade-offs

Remote access depends on the local agent being online, and performance depends on your CPU, memory and disk. Backups and capacity management are your responsibility. The gateway routes requests rather than storing the corpus. Retrieved passages may still travel to the gateway and model provider.

## Choosing an architecture

Use a managed service when continuous availability independent of a local PC or managed operations are essential. Consider MegaSkill for locally maintained research libraries, private-by-design document storage and shared agent knowledge with no artificial total corpus quota. It is not a drop-in replacement for every managed vector database API.

[Official website](https://megaskill.onmcp.run/guides/vector-store-alternative) · [Installation](../README.md) · [Architecture](ARCHITECTURE.md) · [Roadmap](ROADMAP.md)
