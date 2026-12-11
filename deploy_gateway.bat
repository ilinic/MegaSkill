@echo off
setlocal
cd /d "%~dp0gateway"
node -e "const c=JSON.parse(require('fs').readFileSync('wrangler.jsonc','utf8')); const p=c.env.production; if(!p.d1_databases[0].database_id || p.d1_databases[0].database_id==='00000000-0000-0000-0000-000000000000') {console.error('Configure the real production D1 database and domain first.');process.exit(1)}"
if errorlevel 1 exit /b 1
call npm ci
if errorlevel 1 exit /b 1
call npm run check
if errorlevel 1 exit /b 1
call npm test
if errorlevel 1 exit /b 1
call npm run db:remote
if errorlevel 1 exit /b 1
call npm run deploy
exit /b %errorlevel%
