# Gateway
Adapted from ResearchTube's MIT-licensed Better Auth/D1/MCP design. No Chrome extension. Account-specific Durable Objects relay only allowlisted tools to one paired local agent. No knowledge storage on Worker. Ordinary relay traffic can be seen transiently by the gateway; no payload logging enabled. Credential is shown once in account page; stored hashed in D1, sent only in Authorization header. Re-pair/revoke invalidates previous device. No retries of uncertain writes.

## Local
Node 22+, npm install, copy .dev.vars.example to .dev.vars; set fresh secret and provider credentials, register localhost callback /api/auth/callback/google or microsoft. npm run db:local, npm run dev.
## Deployment (not performed)
Create independent D1: npx wrangler d1 create megaskill. Set database_id in wrangler.jsonc, PUBLIC_ORIGIN to actual HTTPS origin, ALLOW_LOCAL_DEVELOPMENT=false. Add custom domain route and workers_dev=false if using custom domain. Do not reuse ResearchTube DB/secrets. Set Better Auth secret and Google/Microsoft credentials via wrangler secret put. Register exact callback URLs on new origin. npm run check, npm run build, npm run db:remote, npm run deploy. Verify real OAuth, MCP and two-account isolation. Cloudflare Free quotas apply; no paid services required by design.
