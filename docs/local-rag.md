# Local RAG without embedding API keys or cloud vector storage

Build a retrieval-augmented generation workflow with local CPU embeddings and an embedded Lucene index.

## What runs locally

MegaSkill extracts supported documents with Apache Tika, generates multilingual E5 embeddings through ONNX Runtime, and stores a Lucene index on your computer. A separate vector database service, Python runtime or embedding API key is not required. The first setup downloads dependencies and model files.

## Connect an AI agent

Start the Java agent. A local MCP client invokes the same JAR with --stdio; the adapter forwards tools to the running agent over authenticated loopback. Search returns bounded relevant passages. The client uses its own language model to answer with that evidence.

## Local is not the same as fully private inference

If you use a cloud language model, the retrieved text may be transmitted to that provider. The optional remote gateway also handles retrieved passages in transit. Local embedding inference and local document storage do not imply that a cloud model runs on your computer.

## Cost and limitations

The MIT-licensed local software does not require a paid vector store or embedding API. Hardware, disk space, electricity, model subscriptions and gateway quotas may still incur costs or impose limits. See the architecture and roadmap for individual-document limits and outstanding large-corpus benchmarks.

[Official website](https://megaskill.onmcp.run/guides/local-rag) · [Installation](../README.md) · [Architecture](ARCHITECTURE.md) · [Roadmap](ROADMAP.md)
