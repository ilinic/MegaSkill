import {createAuth,browserUser,clearVerifiedTokenCache,MCP_AUTH_SCOPES} from "./auth";
import {mcpResponse} from "./mcp";
import {page,ui} from "./pages";
import {guides,sitemap} from "./guides";
import {type Env,origin,json,digest,secret,bearer,room,readBytes,PublicError,errorResponse} from "./types";
export {AgentRoom} from "./room";
const authPaths=new Set(["/get-session","/sign-in/social","/sign-out","/jwks","/oauth2/authorize","/oauth2/token","/oauth2/register","/oauth2/consent","/oauth2/continue","/oauth2/introspect","/oauth2/revoke","/oauth2/userinfo","/oauth2/logout","/.well-known/oauth-authorization-server","/.well-known/openid-configuration"]);
async function route(req:Request,env:Env):Promise<Response>{
 const base=origin(env),url=new URL(req.url),p=url.pathname;
 if(url.origin!==base)throw new PublicError("HOST_NOT_ALLOWED","Use the configured origin.",403);
 const supplied=req.headers.get("Origin");
 if(supplied&&![base,"https://chatgpt.com","https://claude.ai"].includes(supplied))throw new PublicError("ORIGIN_NOT_ALLOWED","Origin not allowed.",403);
 if(req.method==="OPTIONS")return new Response(null,{status:204});
 if(p==="/health")return json({service:"MegaSkill",version:"0.1.0",status:"ok"});
 if(p==="/.well-known/oauth-protected-resource")return json({resource:base,authorization_servers:[base+"/api/auth"],scopes_supported:MCP_AUTH_SCOPES,bearer_methods_supported:["header"]});
 if(p==="/ui.js")return ui();
 if(req.method==="GET"||req.method==="HEAD"){
  if(p==="/robots.txt")return new Response("User-agent: *\nAllow: /\nDisallow: /api/\nDisallow: /account\nDisallow: /consent\nDisallow: /sign-in\nDisallow: /relay\nSitemap: "+base+"/sitemap.xml\n",{headers:{"Content-Type":"text/plain;charset=utf-8"}});
  if(p==="/sitemap.xml")return new Response(sitemap(env),{headers:{"Content-Type":"application/xml;charset=utf-8"}});
  if(p.startsWith("/guides/")){const guide=guides.find(g=>p==="/guides/"+g.slug);return guide?page("guide:"+guide.slug,env):new Response(null,{status:404});}
 }
 if(p==="/"&&req.method==="GET"&&!/application\/json|text\/event-stream/i.test(req.headers.get("Accept")||""))return page("home",env);
 if(p==="/sign-in"||p==="/consent")return page(p.slice(1),env);
 if(p==="/relay"&&req.method==="GET"){
  if(req.headers.get("Upgrade")?.toLowerCase()!=="websocket")return new Response(null,{status:426});
  const row=await env.DB.prepare("SELECT id,user_id FROM ms_device WHERE token_hash=?").bind(await digest(bearer(req))).first<{id:string,user_id:string}>();
  if(!row)throw new PublicError("DEVICE_REVOKED","Pair again.",401);
  return room(env,row.user_id).fetch(new Request("https://room.internal/connect",{headers:{Upgrade:"websocket","X-User-Id":row.user_id,"X-Device-Id":row.id}}));
 }
 const auth=await createAuth(env);
 if(p==="/.well-known/oauth-authorization-server/api/auth"||p==="/.well-known/openid-configuration/api/auth")return auth.handler(new Request(base+"/api/auth/.well-known/"+(p.includes("openid")?"openid-configuration":"oauth-authorization-server"),req));
 if(p.startsWith("/api/auth/")){
  const suffix=p.slice("/api/auth".length);
  if(!authPaths.has(suffix)&&!/^\/callback\/(google|microsoft)$/.test(suffix))return new Response(null,{status:404});
  if(suffix==="/sign-out"||suffix==="/oauth2/revoke"||suffix==="/oauth2/logout")clearVerifiedTokenCache();
  return auth.handler(req.method==="POST"&&req.body?new Request(req,{body:new Uint8Array(await readBytes(req,32768)).buffer}):req);
 }
 if(p==="/account"&&req.method==="GET"){
  try{await browserUser(req,auth);}catch(e){
   if(e instanceof PublicError&&e.status===401)return new Response(null,{status:302,headers:{Location:base+"/sign-in","Cache-Control":"no-store"}});
   throw e;
  }
  return page("account",env);
 }
 if((p==="/api/pair"||p==="/api/revoke")&&req.method==="POST"){
  if(supplied!==base)throw new PublicError("ORIGIN_NOT_ALLOWED","Use account page.",403);
  const user=await browserUser(req,auth);
  let result:unknown;
  if(p==="/api/pair"){const token=secret(),id=crypto.randomUUID();await env.DB.prepare("INSERT INTO ms_device(user_id,id,token_hash,created_at) VALUES(?,?,?,?) ON CONFLICT(user_id) DO UPDATE SET id=excluded.id, token_hash=excluded.token_hash, created_at=excluded.created_at").bind(user,id,await digest(token),Date.now()).run();result={token};}
  else{clearVerifiedTokenCache();await env.DB.prepare("DELETE FROM ms_device WHERE user_id=?").bind(user).run();result={revoked:true};}
  await room(env,user).fetch(new Request("https://room.internal/revoke",{headers:{"X-User-Id":user}}));
  return json(result);
 }
 if(p==="/")return mcpResponse(req,env,auth);
 return new Response(null,{status:404});
}
export default {async fetch(req:Request,env:Env){let response;try{response=await route(req,env);}catch(e){response=errorResponse(e);}if(response.status===101)return response;
 const h=new Headers(response.headers);h.set("X-Content-Type-Options","nosniff");h.set("Referrer-Policy","no-referrer");
 const o=req.headers.get("Origin");if(o&&[env.PUBLIC_ORIGIN,"https://chatgpt.com","https://claude.ai"].includes(o)){h.set("Access-Control-Allow-Origin",o);h.set("Vary","Origin");h.set("Access-Control-Allow-Headers","Authorization, Content-Type, MCP-Protocol-Version, MCP-Session-Id");h.set("Access-Control-Allow-Methods","GET, POST, OPTIONS");h.set("Access-Control-Expose-Headers","WWW-Authenticate");}
 return new Response(response.body,{status:response.status,headers:h});}};
