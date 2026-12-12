# Open-source MCP knowledge base server for AI agents

Connect AI clients to local document search and versioned knowledge editing through the Model Context Protocol.

## One local agent, two access paths

The Java agent owns the document index and embedding model. Local MCP clients use stdio, while compatible remote clients can use the optional HTTPS gateway at https://megaskill.onmcp.run. The gateway forwards requests to the paired agent through an outbound connection; no inbound port is required.

## A practical MCP workflow

Start with list_skills and get_skill. Call search_knowledge with the collection name and a natural-language query, then read_document for the relevant source. Use create_skill or write_document for reusable research findings and delete_document only when authorized. get_status reports indexing and diagnostics.

## Connecting clients

For local clients, configure Java as the executable with arguments -jar, the absolute path to agent/target/megaskill.jar, and --stdio. Keep the adjacent lib directory. For remote access, pair the running agent and configure the HTTPS MCP endpoint in a client that supports its OAuth flow.

## Current availability

The local Windows workflow and a paired OpenAI MCP client have been exercised. Other host configurations need independent testing; Google OAuth is still in its testing audience. This project is not affiliated with OpenAI, Anthropic or Google.

[Official website](https://megaskill.onmcp.run/guides/mcp-knowledge-base) · [Installation](../README.md) · [Architecture](ARCHITECTURE.md) · [Roadmap](ROADMAP.md)
