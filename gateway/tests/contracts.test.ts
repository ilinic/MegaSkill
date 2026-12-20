import {describe,it,expect} from "vitest";
import Ajv from "ajv";
import {tools,names} from "../src/catalog";
import {bearer,digest,secret,origin,readJson,type Env} from "../src/types";
import {authenticateMcp,authOptions,clearVerifiedTokenCache,MCP_AUTH_SCOPES,MCP_SCOPE,ACCESS_TOKEN_TTL,REFRESH_TOKEN_TTL,type Auth} from "../src/auth";
import {mcpResponse,registeredPlatform} from "../src/mcp";

function fakeJwt(expSec:number):string{
 const enc=(obj:unknown)=>Buffer.from(JSON.stringify(obj)).toString("base64url");
 return `${enc({alg:"EdDSA",typ:"at+jwt"})}.${enc({sub:"user-1",exp:expSec})}.sig1234567890abcdef`;
}

describe("shared MCP contract",()=>{
 const ajv=new Ajv({strict:true});
 const validate=(name:string,body:unknown)=>ajv.compile(tools.find(t=>t.name===name)!.inputSchema)(body);
 it("has unique names and valid schemas",()=>{
  expect(names.size).toBe(tools.length);
  for(const tool of tools)expect(ajv.validateSchema(tool.inputSchema)).toBe(true);
 });
 it("exposes exactly the five public v2 tools",()=>{
  expect([...names].sort()).toEqual(["browse","history","read","search","write"]);
 });
 it("accepts search and rejects additional fields and oversized limits",()=>{
  expect(validate("search",{query:"water hydraulics"})).toBe(true);
  expect(validate("search",{skill:"robotics",query:"water",doc_type:"spec",platform:"chatgpt"})).toBe(true);
  expect(validate("search",{query:"x",limit:21})).toBe(false);
  expect(validate("search",{query:"x",user_id:"other"})).toBe(false);
  expect(validate("browse",{skill:"robotics",prefix:"notes",limit:101})).toBe(false);
 });
 it("scopes reads, history and structured events",()=>{
  expect(validate("read",{skill:"demo",path:"notes.md",revision:1,limit:24001})).toBe(false);
  expect(validate("history",{path:"notes.md"})).toBe(false);
  expect(validate("history",{skill:"demo",path:"notes.md",from_revision:1,to_revision:2})).toBe(true);
  expect(validate("write",{skill:"demo",path:"notes.md",mode:"event",event:{idea:"H",status:"decision",note:"record",revision:1,expected_version:"new"}})).toBe(true);
  expect(validate("write",{skill:"x",path:"notes.md",text:"hi",mode:"bad"})).toBe(false);
  expect(validate("write",{skill:"x",path:"notes.md",text:"hi",mode:"create",platform:"chatgpt",platform_source:"registered_client"})).toBe(false);
 });
});
describe("gateway boundaries",()=>{
 const env={PUBLIC_ORIGIN:"https://example.com",EXTENSION_ORIGINS:"[]",BETTER_AUTH_SECRET:"a".repeat(40)} as Env;
 it("trusts only an administrator-configured verified OAuth client id",()=>{
  expect(registeredPlatform({...env,MCP_CLIENT_PLATFORMS:'{"client-a":"chatgpt"}'},"client-a")).toBe("chatgpt");
  expect(registeredPlatform({...env,MCP_CLIENT_PLATFORMS:'{"client-a":"chatgpt"}'},"client-b")).toBeNull();
  expect(()=>registeredPlatform({...env,MCP_CLIENT_PLATFORMS:'{"client-a":"legacy_unknown"}'},"client-a")).toThrow();
 });
 it("allows HTTPS and only explicit loopback HTTP",()=>{
  expect(origin(env)).toBe("https://example.com");
  expect(()=>origin({...env,PUBLIC_ORIGIN:"http://example.com",ALLOW_LOCAL_DEVELOPMENT:"true"})).toThrow();
  expect(origin({...env,PUBLIC_ORIGIN:"http://localhost:8787",ALLOW_LOCAL_DEVELOPMENT:"true"})).toBe("http://localhost:8787");
 });
 it("uses independent OAuth identity and bounded access tokens",()=>{
  const opts=authOptions(env);
  expect(opts.appName).toBe("MegaSkill");
  expect(opts.basePath).toBe("/api/auth");
  expect(MCP_AUTH_SCOPES).toContain("megaskill:use");
  expect(ACCESS_TOKEN_TTL).toBe(86400);
  expect(REFRESH_TOKEN_TTL).toBe(365*86400);
  // Tokens are bound to the sign-in session; it must not expire before the refresh token.
  expect(opts.session?.expiresIn).toBeGreaterThanOrEqual(REFRESH_TOKEN_TTL);
 });
 it("accepts device credentials only through bearer header",async()=>{
  const token=secret();
  expect(token).toHaveLength(72);
  expect(bearer(new Request("https://example.com/relay",{headers:{Authorization:"Bearer "+token}}))).toBe(token);
  expect(()=>bearer(new Request("https://example.com/relay?token="+token))).toThrow();
  expect(await digest(token)).toMatch(/^[a-f0-9]{64}$/);
 });
 it("rejects oversized JSON bodies",async()=>{
  await expect(readJson(new Request("https://example.com/",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({text:"123456"})}),8)).rejects.toThrow();
 });
 it("retries transient 401 for unexpired JWT, caches verified identity, and clears on invalidation",async()=>{
  clearVerifiedTokenCache();
  const exp=Math.floor(Date.now()/1000)+3600;
  const token=fakeJwt(exp);
  let calls=0;
  const auth:Auth={
   handler:async()=>new Response("ok"),
   api:{
    getSession:async()=>null,
    verifyMegaSkillToken:async()=>{
     calls++;
     if(calls===1)throw {status:401,body:{error:"invalid_token"}};
     return {active:true,iss:"https://example.com/api/auth",aud:"https://example.com",sub:"user-1",exp,scope:MCP_SCOPE,client_id:"client-a"} as any;
    }
   }
  };
  const mkReq=()=>new Request("https://example.com/",{method:"POST",headers:{Authorization:"Bearer "+token}});
  const first=await authenticateMcp(mkReq(),env,auth);
  expect(first).toEqual({userId:"user-1",clientId:"client-a"});
  expect(calls).toBe(2);

  // Subsequent parallel calls hit the short verified-token cache without re-querying Better Auth.
  const burst=await Promise.all([authenticateMcp(mkReq(),env,auth),authenticateMcp(mkReq(),env,auth),authenticateMcp(mkReq(),env,auth)]);
  expect(burst).toEqual([first,first,first]);
  expect(calls).toBe(2);

  // Clearing the cache forces re-verification.
  clearVerifiedTokenCache();
  await authenticateMcp(mkReq(),env,auth);
  expect(calls).toBe(3);
 });
 it("requires bearer auth on all MCP POST methods including initialize and tools/list",async()=>{
  clearVerifiedTokenCache();
  const exp=Math.floor(Date.now()/1000)+3600;
  const token=fakeJwt(exp);
  const auth:Auth={
   handler:async()=>new Response("ok"),
   api:{
    getSession:async()=>null,
    verifyMegaSkillToken:async()=>({active:true,iss:"https://example.com/api/auth",aud:"https://example.com",sub:"user-1",exp,scope:MCP_SCOPE,client_id:"client-a"} as any)
   }
  };
  for(const method of ["initialize","tools/list"]){
   const unauthReq=new Request("https://example.com/",{
    method:"POST",
    headers:{"Content-Type":"application/json",Accept:"application/json, text/event-stream"},
    body:JSON.stringify({jsonrpc:"2.0",id:1,method,params:{}})
   });
   const unauthRes=await mcpResponse(unauthReq,env,auth);
   expect(unauthRes.status).toBe(401);
   expect(unauthRes.headers.get("WWW-Authenticate")).toContain("oauth-protected-resource");
  }
  const listReq=new Request("https://example.com/",{
   method:"POST",
   headers:{"Content-Type":"application/json",Accept:"application/json, text/event-stream",Authorization:"Bearer "+token},
   body:JSON.stringify({jsonrpc:"2.0",id:2,method:"tools/list",params:{}})
  });
  const listRes=await mcpResponse(listReq,env,auth);
  expect(listRes.status).toBe(200);
 });
 it("authenticates JSON-RPC batch tools/call once and dispatches calls in parallel",async()=>{
  clearVerifiedTokenCache();
  const exp=Math.floor(Date.now()/1000)+3600;
  const token=fakeJwt(exp);
  let verifyCalls=0;
  const dispatched:string[]=[];
  const platforms:unknown[]=[];
  const mockEnv={
   ...env,
   MCP_CLIENT_PLATFORMS:'{"client-a":"chatgpt"}',
   AGENT_ROOMS:{
    idFromName:(id:string)=>id as any,
    get:()=>({
     fetch:async(req:Request)=>{
      const body=await req.json() as {name:string,platform?:unknown};
      dispatched.push(body.name);platforms.push(body.platform);
      return Response.json({ok:true,tool:body.name});
     }
    })
   }
  } as unknown as Env;
  const auth:Auth={
   handler:async()=>new Response("ok"),
   api:{
    getSession:async()=>null,
    verifyMegaSkillToken:async()=>{
     verifyCalls++;
     return {active:true,iss:"https://example.com/api/auth",aud:"https://example.com",sub:"user-1",exp,scope:MCP_SCOPE,client_id:"client-a"} as any;
    }
   }
  };
  const batch=[
   {jsonrpc:"2.0",id:1,method:"tools/call",params:{name:"browse",arguments:{}}},
   {jsonrpc:"2.0",id:2,method:"tools/call",params:{name:"search",arguments:{query:"test"}}}
  ];
  const req=new Request("https://example.com/",{
   method:"POST",
   headers:{"Content-Type":"application/json",Accept:"application/json, text/event-stream",Authorization:"Bearer "+token},
   body:JSON.stringify(batch)
  });
  const res=await mcpResponse(req,mockEnv,auth);
  expect(res.status).toBe(200);
  expect(verifyCalls).toBe(1);
  expect(dispatched.sort()).toEqual(["browse","search"]);
  expect(platforms).toEqual(["chatgpt","chatgpt"]);
  const payload=await res.json() as any[];
  expect(Array.isArray(payload)).toBe(true);
  expect(payload).toHaveLength(2);
  expect(payload.every(p=>p.result?.isError===false)).toBe(true);
 });
});
