# Agent Skills with expandable knowledge and vector search

Extend SKILL.md with a local, searchable document library instead of loading every reference into an AI agent's context.

## Instructions and knowledge are different

A skill's instructions explain how an agent should perform a task. Supporting knowledge includes manuals, research notes, examples and project decisions. A growing collection of reference files is not useful if an agent must read all of them to find one relevant fact. MegaSkill keeps the instructions in SKILL.md and makes supporting documents searchable through MCP.

## Create a skill library

Install the Windows agent using the repository's setup.bat. Open the knowledge folder from the tray and create a folder named research, with SKILL.md and a knowledge subfolder. Add research notes or supported documents to knowledge. The filesystem watcher schedules indexing automatically.

## Retrieve rather than load everything

Use list_skills to discover available collections, get_skill to retrieve instructions, and search_knowledge with skill=research and a natural-language query. Use read_document for further evidence. Returned paths are relative to the skill, and excerpts include source versions. This is retrieval over a library, not an expansion of the model's context window.

## Scale and compatibility

There is no artificial total library quota. Storage, CPU, individual file limits and the current Lucene index capacity still matter. Native Agent Skills integration varies by host; MegaSkill exposes a common MCP tool interface rather than promising automatic skill discovery in every client.

[Official website](https://megaskill.onmcp.run/guides/agent-skills) · [Installation](../README.md) · [Architecture](ARCHITECTURE.md) · [Roadmap](ROADMAP.md)
