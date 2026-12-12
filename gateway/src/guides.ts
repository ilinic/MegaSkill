import {type Env,origin} from "./types";
export const guides=[
  {
    "slug": "agent-skills",
    "title": "Agent Skills with expandable knowledge and vector search",
    "description": "Extend SKILL.md with a local, searchable document library instead of loading every reference into an AI agent's context.",
    "sections": [
      [
        "Instructions and knowledge are different",
        "A skill's instructions explain how an agent should perform a task. Supporting knowledge includes manuals, research notes, examples and project decisions. A growing collection of reference files is not useful if an agent must read all of them to find one relevant fact. MegaSkill keeps the instructions in SKILL.md and makes supporting documents searchable through MCP."
      ],
      [
        "Create a skill library",
        "Install the Windows agent using the repository's setup.bat. Open the knowledge folder from the tray and create a folder named research, with SKILL.md and a knowledge subfolder. Add research notes or supported documents to knowledge. The filesystem watcher schedules indexing automatically."
      ],
      [
        "Retrieve rather than load everything",
        "Use list_skills to discover available collections, get_skill to retrieve instructions, and search_knowledge with skill=research and a natural-language query. Use read_document for further evidence. Returned paths are relative to the skill, and excerpts include source versions. This is retrieval over a library, not an expansion of the model's context window."
      ],
      [
        "Scale and compatibility",
        "There is no artificial total library quota. Storage, CPU, individual file limits and the current Lucene index capacity still matter. Native Agent Skills integration varies by host; MegaSkill exposes a common MCP tool interface rather than promising automatic skill discovery in every client."
      ]
    ]
  },
  {
    "slug": "local-rag",
    "title": "Local RAG without embedding API keys or cloud vector storage",
    "description": "Build a retrieval-augmented generation workflow with local CPU embeddings and an embedded Lucene index.",
    "sections": [
      [
        "What runs locally",
        "MegaSkill extracts supported documents with Apache Tika, generates multilingual E5 embeddings through ONNX Runtime, and stores a Lucene index on your computer. A separate vector database service, Python runtime or embedding API key is not required. The first setup downloads dependencies and model files."
      ],
      [
        "Connect an AI agent",
        "Start the Java agent. A local MCP client invokes the same JAR with --stdio; the adapter forwards tools to the running agent over authenticated loopback. Search returns bounded relevant passages. The client uses its own language model to answer with that evidence."
      ],
      [
        "Local is not the same as fully private inference",
        "If you use a cloud language model, the retrieved text may be transmitted to that provider. The optional remote gateway also handles retrieved passages in transit. Local embedding inference and local document storage do not imply that a cloud model runs on your computer."
      ],
      [
        "Cost and limitations",
        "The MIT-licensed local software does not require a paid vector store or embedding API. Hardware, disk space, electricity, model subscriptions and gateway quotas may still incur costs or impose limits. See the architecture and roadmap for individual-document limits and outstanding large-corpus benchmarks."
      ]
    ]
  },
  {
    "slug": "multi-agent-memory",
    "title": "Shared persistent knowledge for multiple AI agents",
    "description": "Use a shared local knowledge library with concurrent MCP reads, version-checked writes and performance diagnostics.",
    "sections": [
      [
        "Share knowledge, not chat transcripts",
        "Multiple trusted MCP clients can use one running MegaSkill agent and the same skill library. Save reusable findings, decisions and references as ordinary documents. Later agents can find relevant passages without carrying the entire history of previous sessions."
      ],
      [
        "Avoid silent overwrites",
        "Read the current document and its SHA-256 version before modifying it. For an existing text file, write_document requires expected_version for replacement or append; delete_document also requires the current version. When VERSION_CONFLICT occurs, reread the file, merge the intended change and retry. Never blindly retry a write after an ambiguous timeout."
      ],
      [
        "Measure concurrency",
        "The local agent uses shared indexing and search resources. Its asynchronous diagnostics record queue delays, mutation-lock waits, ONNX monitor waits, inference and Lucene timings. Run setup.bat report to inspect latency percentiles and detected conflicts. These measurements help identify contention before changing the architecture."
      ],
      [
        "Trust boundary",
        "The paired account authorizes remote text edits; connect only trusted clients. External file editors do not participate in the agent's internal locks, and updates may take time to appear in search. The current design is not a distributed transactional database or a guarantee of race-free behavior under swarm-scale load."
      ]
    ]
  },
  {
    "slug": "mcp-knowledge-base",
    "title": "Open-source MCP knowledge base server for AI agents",
    "description": "Connect AI clients to local document search and versioned knowledge editing through the Model Context Protocol.",
    "sections": [
      [
        "One local agent, two access paths",
        "The Java agent owns the document index and embedding model. Local MCP clients use stdio, while compatible remote clients can use the optional HTTPS gateway at https://megaskill.onmcp.run. The gateway forwards requests to the paired agent through an outbound connection; no inbound port is required."
      ],
      [
        "A practical MCP workflow",
        "Start with list_skills and get_skill. Call search_knowledge with the collection name and a natural-language query, then read_document for the relevant source. Use create_skill or write_document for reusable research findings and delete_document only when authorized. get_status reports indexing and diagnostics."
      ],
      [
        "Connecting clients",
        "For local clients, configure Java as the executable with arguments -jar, the absolute path to agent/target/megaskill.jar, and --stdio. Keep the adjacent lib directory. For remote access, pair the running agent and configure the HTTPS MCP endpoint in a client that supports its OAuth flow."
      ],
      [
        "Current availability",
        "The local Windows workflow and a paired OpenAI MCP client have been exercised. Other host configurations need independent testing; Google OAuth is still in its testing audience. This project is not affiliated with OpenAI, Anthropic or Google."
      ]
    ]
  },
  {
    "slug": "local-embeddings",
    "title": "Automatic document indexing with local multilingual embeddings",
    "description": "Index changing files with ONNX Runtime, multilingual E5 embeddings, Lucene HNSW and BM25 keyword search.",
    "sections": [
      [
        "From documents to vectors",
        "Put supported text, PDF or Office documents alongside a skill's SKILL.md. The agent extracts text, creates bounded overlapping chunks, and computes multilingual E5 embeddings on the CPU. The pinned model and tokenizer are downloaded on first use; no remote embedding service is needed."
      ],
      [
        "Hybrid retrieval",
        "Lucene stores the text and vectors. Semantic search retrieves conceptually similar passages through HNSW; BM25 provides keyword retrieval, including exact terms. Reciprocal rank fusion combines the candidate rankings. Source versions and character offsets make it possible to locate the underlying evidence."
      ],
      [
        "Automatic synchronization",
        "A recursive filesystem watcher schedules indexing after edits. A periodic reconciliation covers missed events; SHA-256 checks help identify changed content. Removed files are removed from the index. Wait for indexing to complete when testing retrieval after an edit."
      ],
      [
        "Evaluate on your own documents",
        "Start with a small multilingual collection and queries with known relevant sources. Measure recall and latency before increasing corpus size. Use the local diagnostics to distinguish embedding time from search and lock waits. Individual file extraction has safety bounds; large-corpus sharding is not yet implemented."
      ]
    ]
  },
  {
    "slug": "vector-store-alternative",
    "title": "A local alternative to managed cloud vector stores",
    "description": "Compare a local-first knowledge index with hosted vector storage for AI agent retrieval.",
    "sections": [
      [
        "Why consider a local index?",
        "A managed vector store can simplify indexing, availability and operational maintenance. A local index instead keeps original documents and embeddings on your own computer, avoids recurring hosted vector-storage fees for that library and allows local use without an embedding API key."
      ],
      [
        "What MegaSkill provides",
        "MegaSkill uses embedded Apache Lucene for HNSW and BM25 retrieval, ONNX Runtime for local embeddings and ordinary skill folders for source files. MCP exposes a common tool interface to compatible AI agents. A separate database server is not required."
      ],
      [
        "Trade-offs",
        "Remote access depends on the local agent being online, and performance depends on your CPU, memory and disk. Backups and capacity management are your responsibility. The gateway routes requests rather than storing the corpus. Retrieved passages may still travel to the gateway and model provider."
      ],
      [
        "Choosing an architecture",
        "Use a managed service when continuous availability independent of a local PC or managed operations are essential. Consider MegaSkill for locally maintained research libraries, private-by-design document storage and shared agent knowledge with no artificial total corpus quota. It is not a drop-in replacement for every managed vector database API."
      ]
    ]
  }
];
export const esc=(s:string)=>s.replace(/&/g,"&amp;").replace(/</g,"&lt;").replace(/>/g,"&gt;").replace(/"/g,"&quot;");
export const guideLinks=()=>guides.map(g=>`<li><a href="/guides/${g.slug}">${esc(g.title)}</a></li>`).join("");
export function sitemap(env:Env){const base=origin(env);return '<?xml version="1.0" encoding="UTF-8"?><urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">'+["/",...guides.map(g=>"/guides/"+g.slug)].map(p=>'<url><loc>'+esc(base+p)+'</loc></url>').join("")+'</urlset>';}
