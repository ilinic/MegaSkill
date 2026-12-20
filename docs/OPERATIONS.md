# Development and operations
Baseline: December 11, 2026. Production was deployed and Google login verified during initial setup. Verify live state before further changes.

## Windows
From CMD:
```bat
git clone https://github.com/ilinic/MegaSkill.git && call MegaSkill\setup.bat
```
JDK >=21 must already be installed and discoverable through JAVA_HOME, PATH or %USERPROFILE%\.jdks (newest first; a JAVA_HOME that points at an older JDK, does not exist or contains literal quotes is skipped, not fatal). Setup uses existing Maven or a pinned SHA-512-checked Apache Maven ZIP in local app data; runs clean package with tests, then `java -jar megaskill.jar --check` (packaged self-check: multi-release Lucene classes, vector index I/O, ONNX Runtime natives; no network or model), then launches javaw --add-modules jdk.incubator.vector --desktop. No admin rights or cloud API keys. First initialization needs network for dependencies and the pinned model/tokenizer; the native DJL tokenizer can also fetch its runtime. Wait for tray state, open account, sign in, create credential and paste into GUI; cancel for local-only use. Remote text edits are enabled for the paired OAuth-authorized account; connect only trusted AI clients. Re-pair replaces the previous device. Google OAuth still in Testing with owner's account registered. For all subsequent launches, run setup.bat. It waits for a clean Exit from the tray, checks the OS lock again on Enter (Q cancels), checks main and tracked changes, pulls origin/main with --ff-only, reloads the updated bootstrap, holds the agent lock through build/self-check, then releases it before javaw launch. It never force-kills Java, resets Git or deploys Cloudflare.

For CLI/diagnostics:
```bat
mvn -B -f agent\pom.xml clean package
java -jar agent\target\megaskill.jar --serve --offline
java -jar agent\target\megaskill.jar --pair
java -jar agent\target\megaskill.jar --stdio
java -jar agent\target\megaskill.jar --check
setup.bat report
```
STDIO is an MCP adapter to already-running agent, not a second model. Configure host-specific MCP syntax with absolute JAR path and same MEGASKILL_HOME. Online clients must support remote MCP OAuth; plan/host compatibility must be tested independently.

External read-only folders configured in `sources.json` index document formats (`md`, `txt`, `pdf`, `doc`, `docx`, `rtf`, `odt`, `epub`) by default. To override extensions globally or for one folder without modifying code, edit `sources.json` (the Desktop UI preserves per-folder overrides on save):
```json
{
  "localModel": false,
  "folders": [
    "C:\\Users\\user\\Documents",
    {"path": "C:\\Users\\user\\ResearchCode", "extensions": ["md", "txt", "py", "json"]}
  ]
}
```
Use `"extensions": "*"` for a folder to allow all supported text/code/document formats there, and `"localModelFolders": false` (default `true` in MegaSkill v2) to opt out external folders from local LLM document-card organization. On startup and folder changes, excluded extensions are pruned from the catalog and Lucene index before scanning resumes. When local model is enabled, `llama-server.exe` runs 1 call per document revision on `127.0.0.1` (`2–4` threads, prompt-cache enabled, auto-unloads after 120 s idle, max 3 retries) to generate `document_cards` (auto-typing, RU/EN search terms, contextual retrieval headers, and supersede detection for `get_knowledge_map` and `search_knowledge`). See [MEGASKILL_V2_TZ.md](MEGASKILL_V2_TZ.md).

## Local tests
```sh
mvn -B -f agent/pom.xml test
# Opt-in real-model test (downloads ~135 MB once; reuse a cache that contains models/):
mvn -B -f agent/pom.xml test -Dmegaskill.integration=true -Dmegaskill.test.home=<dir>
cd gateway
npm ci
npm run check
npm test
npm audit --omit=dev --audit-level=high
npm audit --audit-level=high
```
Node 22+. GitHub Actions runs the above tests/checks/audits, plus Windows PowerShell syntax and Java tests. No CI packaging/releases/deploy. Local Worker: copy gateway/.dev.vars.example to .dev.vars and use fresh dev credentials, npm run db:local, npm run dev. Never use production credentials for tests.

## Existing production (do not recreate)
- Repository: ilinic/MegaSkill, main. Domain onmcp.run registered at Spaceship; DNS delegated to gene.ns.cloudflare.com and john.ns.cloudflare.com. Cloudflare Free zone was activated.
- Worker: megaskill, production environment, custom domain https://megaskill.onmcp.run; source gateway/. Configuration gateway/wrangler.jsonc. Production D1 megaskill ID 946f4737-a713-4d72-9f89-b27bd71e936b (not secret). Durable Object binding AGENT_ROOMS -> AgentRoom. Auth and device migrations already applied and recorded in d1_migrations.
- Google Cloud project megaskill-517403, separate Web OAuth client. Callback https://megaskill.onmcp.run/api/auth/callback/google. Google test audience; public launch not yet complete. GOOGLE_CLIENT_ID configured; GOOGLE_CLIENT_SECRET and BETTER_AUTH_SECRET kept in encrypted Worker secrets. Never paste secret values into docs, repo, logs or chat. keep_vars preserves dashboard vars.
- Cloudflare Git integration was configured for main, root directory gateway, build checks npm run check && npm test, deployment npx wrangler deploy --env production; preview builds off. This is separate from GitHub Actions. Only change production with owner authorization. Manual option from an authorized local Wrangler account: verify production D1 ID and custom domain in gateway/wrangler.jsonc, then from gateway/ run npm ci, npm run check, npm test, npm run db:remote and npm run deploy, stopping on any failure. Normal setup.bat does not deploy. Existing database/Google project/ResearchTube must not be overwritten.

Health: https://megaskill.onmcp.run/health
Account: https://megaskill.onmcp.run/account
MCP: https://megaskill.onmcp.run
Discovery: https://megaskill.onmcp.run/.well-known/oauth-protected-resource
Issuer metadata: https://megaskill.onmcp.run/.well-known/oauth-authorization-server/api/auth

## Smoke test checklist
1. Fresh Windows clone, setup.bat; verify Java/Maven paths, actual model download/hash, tokenizer load, tray icon, no console after launch.
2. Create a disposable test skill with SKILL.md and small Russian/English files. Check local STDIO initialize, list, get, search; compare meaningful retrieval.
3. Create/replace/append/delete disposable text with expected_version; check stale version fails, changed/deleted chunks disappear and restart preserves index.
4. Google sign-in, create device credential, paste it in the MegaSkill window (left-click the tray icon), check Connected. Use an authorized MCP host to call browse, read, search, history and a versioned write with platform provenance. Test two accounts isolated, offline/reconnect and token revocation without touching real user knowledge.
5. Confirm exit frees singleton lock and local endpoint, next start uses cached data. Verify latest Cloudflare deployment and audit before public release.

## Troubleshooting
Tray hidden: expand Windows notification area (Windows 11 registers the icon under javaw.exe in HKCU\Control Panel\NotifyIconSettings and hides new icons by default). Startup failed with `LinkageError ... MemorySegmentIndexInputProvider`: the JAR lost `Multi-Release: true`; rebuild, `--check` catches it. Cyrillic shown as `?` in an MCP client: use an agent build from 11 Dec 2026 or later (STDIO is now explicitly UTF-8). "Credential refused - pair again": the device credential was replaced or revoked; create a new one on the account page and use Connect account. No startup: check %LOCALAPPDATA%/MegaSkill/agent.log and setup console, Java 21+, native runtime, model checksums and network. Existing process: Exit from tray, do not force-kill during index writes. Offline gateway: verify account pairing and /health, review connection state. No results: confirm folder contains SKILL.md, supported formats and indexing complete; check error status. Version conflict: reread file/version, do not blindly retry. Do not post secrets or private document content in bug reports.

### Windows Maven clean fails to delete megaskill.jar
The serving agent lock does not cover local stdio adapter JVMs. Exit the tray, close any local MCP clients using the JAR, and retry the setup prompt. It checks existing target JARs with exclusive file access and lists candidate MegaSkill Java PIDs, never kills them. File permission errors can also cause the prompt. Full Maven errors are in MEGASKILL_HOME/build.log (default %LOCALAPPDATA%/MegaSkill/build.log), with one previous log retained. Do not delete knowledge or indexes to fix a build lock.

Maven output is streamed line by line to the console and build.log simultaneously, including native stderr. Maven's real exit status is preserved. The console also prints total elapsed build time and the separate packaged-JAR self-check stage. Do not use Maven -l alone because it hides the live output.

### Fast local builds
The application is a thin JAR at the same agent/target/megaskill.jar path; keep agent/target/lib beside it. Maven preserves each dependency's native manifest, services and multi-release classes. Successful self-checked builds store a local input/output stamp. Setup skips Maven entirely if sources/resources, POM, JDK and outputs match; otherwise uses incremental package, or clean package for first/missing/failed builds, dependency/JDK changes and removed files. Copy-dependencies reuses unchanged libraries. Tests run in up to four independent JVMs, limited by logical CPUs and available memory; dependency downloads use up to sixteen threads. Maven remains one module, so no claim of parallel javac. Maven and self-check times are printed. No packaging in CI; local self-check validates actual packaging. Delete only the target build stamp to request a full rebuild, after closing the agent and MCP adapters.
