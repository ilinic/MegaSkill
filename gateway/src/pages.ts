import {type Env,origin} from "./types";
export function page(kind:string,env:Env){
 const providers=[env.GOOGLE_CLIENT_ID&&env.GOOGLE_CLIENT_SECRET?"google":null,env.MICROSOFT_CLIENT_ID&&env.MICROSOFT_CLIENT_SECRET?"microsoft":null].filter(Boolean);
 const buttons=providers.map(p=>`<button data-provider="${p}">Continue with ${p}</button>`).join("");
 const content=kind==="consent"?'<p>Allow this AI client to access and modify knowledge in the paired MegaSkill library? Connect only clients you trust.</p><button id="allow">Allow</button><button id="deny">Deny</button>':kind==="account"?'<p>Create a local-agent credential and paste it into the local MegaSkill setup prompt. Creating another replaces the previous agent. Do not share the credential.</p><button id="pair">Create credential</button><button id="revoke">Revoke agent</button><button id="out">Sign out</button><pre id="credential"></pre>':kind==="sign-in"?buttons:`<p>Scalable local knowledge for AI agents. No browser extension required.</p><p>Connect your MCP client to <code>${origin(env)}</code> with OAuth. <a href="/sign-in">Sign in</a> to pair your local agent.</p><a href="https://github.com/ilinic/MegaSkill">Source and installation</a>`;
 return new Response(`<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width"><title>MegaSkill</title><style>body{font:17px/1.5 system-ui;max-width:720px;margin:4rem auto;padding:1rem}button{padding:.7rem;margin:.3rem}pre{white-space:pre-wrap;overflow-wrap:anywhere}</style></head><body><h1>MegaSkill</h1>${content}<p id="status"></p><script src="/ui.js" defer></script></body></html>`,{headers:{"Content-Type":"text/html;charset=utf-8","Cache-Control":"no-store","Content-Security-Policy":"default-src 'none'; script-src 'self'; style-src 'unsafe-inline'; connect-src 'self'; base-uri 'none'; frame-ancestors 'none'"}});
}
export function ui(){return new Response(String.raw`
const status=document.getElementById('status');
async function post(path,body){const r=await fetch(path,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(body),credentials:'same-origin'});if(!r.ok)throw Error('Request failed: '+r.status);return r.json();}
function bind(button,fn){if(button)button.onclick=async()=>{button.disabled=true;try{await fn();}catch(e){status.textContent=e.message;}finally{button.disabled=false;}};}
function redirect(v){if(!v.url)throw Error('Missing redirect');location.assign(v.url);}
document.querySelectorAll('[data-provider]').forEach(b=>bind(b,async()=>redirect(await post('/api/auth/sign-in/social',{provider:b.dataset.provider,callbackURL:location.search?location.origin+'/api/auth/oauth2/authorize'+location.search:location.origin+'/account',disableRedirect:true}))));
for(const id of ['allow','deny'])bind(document.getElementById(id),async()=>redirect(await post('/api/auth/oauth2/consent',{accept:id==='allow',oauth_query:location.search.slice(1)})));
bind(document.getElementById('pair'),async()=>{const v=await post('/api/pair',{});document.getElementById('credential').textContent=v.token;status.textContent='Copy the credential now. It is not stored on the server in plaintext.';});
bind(document.getElementById('revoke'),async()=>{await post('/api/revoke',{});document.getElementById('credential').textContent='';status.textContent='Revoked';});
bind(document.getElementById('out'),async()=>{await post('/api/auth/sign-out',{});location.assign('/');});
`,{headers:{"Content-Type":"text/javascript;charset=utf-8","Cache-Control":"no-store"}});}
