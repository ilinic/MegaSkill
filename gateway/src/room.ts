import { DurableObject } from "cloudflare:workers";
import { type Env, json, readJson, PublicError, errorResponse, MAX_BYTES } from "./types";
import { names } from "./catalog";
type Pending={socket:WebSocket,resolve:(v:unknown)=>void,reject:(e:Error)=>void,timer:ReturnType<typeof setTimeout>};
export class AgentRoom extends DurableObject<Env>{
 private pending=new Map<string,Pending>();
 private fail(ws:WebSocket){for(const [id,p] of this.pending)if(p.socket===ws){clearTimeout(p.timer);this.pending.delete(id);p.reject(new PublicError("OUTCOME_UNKNOWN","Connection lost after dispatch. Inspect state before retrying.",504));}}
 async fetch(req:Request):Promise<Response>{
  try{
   const path=new URL(req.url).pathname, user=req.headers.get("X-User-Id");
   if(!user)throw new PublicError("INVALID_ROUTE","Missing account.",403);
   const row=await this.env.DB.prepare("SELECT id FROM ms_device WHERE user_id=?").bind(user).first<{id:string}>();
   if(path==="/connect"){
    if(!row||row.id!==req.headers.get("X-Device-Id"))throw new PublicError("DEVICE_REVOKED","Pair the local agent again.",401);
    for(const ws of this.ctx.getWebSockets()){this.fail(ws);try{ws.close(1000,"Replaced");}catch{}}
    const pair=new WebSocketPair();const client=pair[0],server=pair[1];
    this.ctx.acceptWebSocket(server,[row.id]);server.serializeAttachment({device:row.id});
    this.ctx.setWebSocketAutoResponse(new WebSocketRequestResponsePair("ping","pong"));
    return new Response(null,{status:101,webSocket:client});
   }
   if(path==="/revoke"){for(const ws of this.ctx.getWebSockets())if(!row||!(this.ctx.getTags(ws).includes(row.id))){this.fail(ws);try{ws.close(1000,"Revoked");}catch{}}return json({ok:true});}
   if(path!=="/dispatch")return new Response(null,{status:404});
   const body=await readJson(req) as {name:string,arguments:Record<string,unknown>,client?:string,platform?:string|null};
   if(!names.has(body.name)||!body.arguments||typeof body.arguments!=="object")throw new PublicError("INVALID_TOOL","Unknown tool or arguments.");
   const sockets=row?this.ctx.getWebSockets(row.id).filter(ws=>ws.readyState===1):[];
   if(sockets.length!==1)throw new PublicError("AGENT_OFFLINE","Start the paired MegaSkill agent. No request dispatched.",503);
   if(this.pending.size>=32)throw new PublicError("AGENT_BUSY","Too many requests.",429);
   const socket=sockets[0],id=crypto.randomUUID();
   const result=await new Promise<unknown>((resolve,reject)=>{
    const timer=setTimeout(()=>{this.pending.delete(id);reject(new PublicError("OUTCOME_UNKNOWN","Agent did not reply. Do not blindly retry writes.",504));},25000);
    this.pending.set(id,{socket,resolve,reject,timer});
    try{socket.send(JSON.stringify({type:"request",id,name:body.name,arguments:body.arguments,client:typeof body.client==="string"&&/^[a-f0-9]{16}$/.test(body.client)?body.client:"",platform:typeof body.platform==="string"?body.platform:null,gateway_pending:this.pending.size}));}catch{clearTimeout(timer);this.pending.delete(id);reject(new PublicError("OUTCOME_UNKNOWN","Dispatch failed.",504));}
   });
   return json(result);
  }catch(e){return errorResponse(e);}
 }
 webSocketMessage(ws:WebSocket,message:string|ArrayBuffer){
  if(typeof message!=="string"||new TextEncoder().encode(message).length>MAX_BYTES){this.fail(ws);ws.close(1009,"Invalid response");return;}
  try{const m=JSON.parse(message);if(m.type!=="response"||typeof m.id!=="string")return;const p=this.pending.get(m.id);if(!p||p.socket!==ws)return;
   clearTimeout(p.timer);this.pending.delete(m.id);p.resolve(m.result??{error:"Invalid agent response"});
  }catch{this.fail(ws);ws.close(1007,"Invalid JSON");}
 }
 webSocketClose(ws:WebSocket){this.fail(ws);}
 webSocketError(ws:WebSocket){this.fail(ws);}
}
