import {describe,it,expect} from "vitest";
import {page} from "../src/pages";
import {guides,sitemap} from "../src/guides";
import type {Env} from "../src/types";
const env={PUBLIC_ORIGIN:"https://megaskill.onmcp.run"} as Env;
describe("public discovery pages",()=>{
 it("renders indexable home and links to all guides",async()=>{const html=await page("home",env).text();expect(html).toContain('name="google-site-verification"');expect(html).toContain('rel="canonical"');expect(html).not.toContain('noindex');for(const g of guides)expect(html).toContain('/guides/'+g.slug);});
 it("renders canonical guide pages and sitemap",async()=>{const xml=sitemap(env);for(const g of guides){const url="https://megaskill.onmcp.run/guides/"+g.slug;expect(xml).toContain(url);const html=await page("guide:"+g.slug,env).text();expect(html).toContain(url);expect(html).toContain(g.description);}});
 it("marks sign-in and account pages noindex",async()=>{for(const kind of ["sign-in","account","consent"])expect(await page(kind,env).text()).toContain('noindex,nofollow');});
});
