import {describe,it,expect} from "vitest";
import Ajv from "ajv";
import {tools,names} from "../src/catalog";
import {bearer,digest,secret,origin,readJson,type Env} from "../src/types";
import {authOptions,MCP_AUTH_SCOPES,ACCESS_TOKEN_TTL,REFRESH_TOKEN_TTL} from "../src/auth";

describe("shared MCP contract",()=>{
 const ajv=new Ajv({strict:true});
 const validate=(name:string,body:unknown)=>ajv.compile(tools.find(t=>t.name===name)!.inputSchema)(body);
 it("has unique names and valid schemas",()=>{
  expect(names.size).toBe(tools.length);
  for(const tool of tools)expect(ajv.validateSchema(tool.inputSchema)).toBe(true);
 });
 it("accepts search and rejects additional fields and oversized limits",()=>{
  expect(validate("search_knowledge",{skill:"robotics",query:"water hydraulics"})).toBe(true);
  expect(validate("search_knowledge",{skill:"robotics",query:"x",top_k:21})).toBe(false);
  expect(validate("search_knowledge",{skill:"robotics",query:"x",user_id:"other"})).toBe(false);
 });
 it("checks document mutation options and versions",()=>{
  expect(validate("delete_document",{skill:"x",path:"notes.md"})).toBe(false);
  expect(validate("delete_document",{skill:"x",path:"notes.md",expected_version:"a".repeat(64)})).toBe(true);
  expect(validate("write_document",{skill:"x",path:"notes.md",text:"hi",mode:"bad"})).toBe(false);
 });
});
describe("gateway boundaries",()=>{
 const env={PUBLIC_ORIGIN:"https://example.com",EXTENSION_ORIGINS:"[]",BETTER_AUTH_SECRET:"a".repeat(40)} as Env;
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
});
