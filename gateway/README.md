# MegaSkill Gateway
Adapted from ResearchTube's MIT-licensed Better Auth/D1/MCP design. No Chrome extension. Account-specific Durable Objects relay allowlisted tools to one paired local agent. No knowledge corpus stored on Worker. Relay traffic is transiently visible to the gateway; payload logging is disabled. Device credential shown once, hashed in D1, sent in Authorization header. Re-pair/revoke invalidates previous device. No blind retries of uncertain writes.

## Local
Node 22+, npm ci, copy .dev.vars.example to .dev.vars, set fresh dev secret/provider credentials, register localhost callback /api/auth/callback/google or microsoft. npm run db:local, npm run dev. npm run check, npm test and npm audit for checks.

## Existing production
Already deployed at https://megaskill.onmcp.run. D1 megaskill and migrations already initialized. Do not create duplicate production resources. See [operations](../docs/OPERATIONS.md) for configured infrastructure, OAuth and commands. Google OAuth currently in Testing. Production secrets remain in Cloudflare only. The Cloudflare Git integration deploys main; GitHub Actions only tests/checks/audits. Authorized manual deployment uses local Wrangler login: verify production D1/domain configuration, then run npm ci, npm run check, npm test, npm run db:remote and npm run deploy in gateway/, stopping on failure. Normal Windows setup.bat does not deploy; do not reset the existing database or secrets. Free-tier quotas apply. Verify latest revision, health, OAuth, MCP relay and two-account isolation before release.

MCP v2 publishes five tools. See [MCP v2](../docs/MCP-V2.md) for the optional registered OAuth client platform mapping, explicit declarations and coordinated upgrade.
