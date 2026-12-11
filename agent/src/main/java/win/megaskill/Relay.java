package win.megaskill;
import com.fasterxml.jackson.databind.JsonNode;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

final class Relay implements AutoCloseable {
 private final Knowledge knowledge;private final URI url;private final String token;private volatile boolean writable;
 private volatile String state="Connecting";
 String state(){return state;}
 void setWritable(boolean value){writable=value;}
 private final AtomicBoolean closed=new AtomicBoolean();
 private final ExecutorService calls=new ThreadPoolExecutor(2,4,30,TimeUnit.SECONDS,new ArrayBlockingQueue<>(16));
 private final ScheduledExecutorService heartbeat=Executors.newSingleThreadScheduledExecutor();
 private volatile WebSocket current;private volatile Listener currentListener;private Thread thread;
 // The gateway auto-answers "ping" with "pong"; without any inbound frame for this long the link is treated as dead.
 static final long STALE_MS=65_000;
 private volatile long lastInbound;
 Relay(Knowledge k,JsonNode config,boolean writable){
  knowledge=k;this.writable=writable;URI base=URI.create(config.path("origin").asText());
  if(!"https".equals(base.getScheme())||base.getHost()==null||base.getUserInfo()!=null||base.getQuery()!=null||base.getFragment()!=null||!base.getPath().isEmpty())throw new IllegalArgumentException("Invalid gateway origin");
  url=URI.create("wss://"+base.getAuthority()+"/relay");token=config.path("token").asText();
 }
 void start(){thread=new Thread(this::loop,"megaskill-relay");thread.setDaemon(true);thread.start();
  heartbeat.scheduleWithFixedDelay(this::beat,20,20,TimeUnit.SECONDS);
 }
 private void beat(){
  WebSocket ws=current;Listener l=currentListener;if(ws==null||l==null)return;
  // abort() does not invoke the listener, so release the connection loop explicitly.
  if(System.currentTimeMillis()-lastInbound>STALE_MS||ws.isOutputClosed()){System.err.println("Gateway heartbeat lost; reconnecting");ws.abort();l.done.complete(null);return;}
  ws.sendText("ping",true).exceptionally(e->{ws.abort();l.done.complete(null);return null;});
 }
 private void loop(){
  var client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();long delay=1000;
  while(!closed.get())try{
   Listener listener=new Listener();WebSocket ws=client.newWebSocketBuilder().header("Authorization","Bearer "+token).connectTimeout(Duration.ofSeconds(15)).buildAsync(url,listener).join();
   if(closed.get()){ws.abort();break;}
   lastInbound=System.currentTimeMillis();currentListener=listener;current=ws;state="Connected";System.err.println("Gateway connected");delay=1000;listener.done.get();current=null;currentListener=null;state="Reconnecting";
  }catch(Exception e){int status=handshakeStatus(e);
   if(status==401||status==403){state="Credential refused - pair again";System.err.println("Gateway credential revoked or refused; pair again.");break;}
   state="Reconnecting";System.err.println("Gateway disconnected"+(status>0?" (HTTP "+status+")":"")+"; reconnecting");
  }finally{WebSocket ws=current;current=null;if(ws!=null)ws.abort();if(!closed.get()){try{Thread.sleep(delay+ThreadLocalRandom.current().nextLong(250));}catch(InterruptedException e){Thread.currentThread().interrupt();break;}delay=Math.min(30000,delay*2);}}
 }
 /** HTTP status of a refused WebSocket upgrade. The JDK wraps it: CompletionException -> WebSocketHandshakeException -> CheckFailedException. */
 static int handshakeStatus(Throwable e){for(Throwable t=e;t!=null;t=t.getCause()==t?null:t.getCause())if(t instanceof WebSocketHandshakeException w&&w.getResponse()!=null)return w.getResponse().statusCode();return -1;}
 private final class Listener implements WebSocket.Listener {
  final CompletableFuture<Void> done=new CompletableFuture<>();final StringBuilder buffer=new StringBuilder();final Set<String> seen=new HashSet<>();
  public void onOpen(WebSocket ws){ws.request(1);}
  public CompletionStage<?> onText(WebSocket ws,CharSequence text,boolean last){
   lastInbound=System.currentTimeMillis();
   if(buffer.length()+text.length()>Main.MAX){ws.abort();done.complete(null);return null;}
   buffer.append(text);if(last){String msg=buffer.toString();buffer.setLength(0);if(!msg.equals("pong"))try{
    JsonNode req=Main.JSON.readTree(msg);String id=req.path("id").asText();
    if(!req.path("type").asText().equals("request")||!id.matches("[a-f0-9-]{36}"))throw new IllegalArgumentException();
    if(!seen.add(id)){ws.request(1);return null;}if(seen.size()>10000){ws.abort();done.complete(null);return null;}
    try{calls.submit(()->reply(ws,id,Main.invoke(knowledge,req.path("name").asText(),req.path("arguments"),writable)));}
    catch(RejectedExecutionException e){reply(ws,id,Map.of("error","AGENT_BUSY; request not started"));}
   }catch(Exception e){ws.abort();done.complete(null);return null;}}
   ws.request(1);return null;
  }
  public CompletionStage<?> onClose(WebSocket ws,int code,String reason){done.complete(null);return null;}
  public void onError(WebSocket ws,Throwable e){done.complete(null);}
 }
 private final Object sendLock=new Object();
 private void reply(WebSocket ws,String id,Object result){
  try{String value=Main.JSON.writeValueAsString(Map.of("type","response","id",id,"result",result));
   if(value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>Main.MAX)value=Main.JSON.writeValueAsString(Map.of("type","response","id",id,"result",Map.of("error","Response too large")));
   synchronized(sendLock){if(!ws.isOutputClosed())ws.sendText(value,true).join();}
  }catch(Exception e){ws.abort();}
 }
 public void close(){closed.set(true);state="Disconnected";WebSocket ws=current;if(ws!=null)ws.abort();if(thread!=null)thread.interrupt();heartbeat.shutdownNow();calls.shutdownNow();}
}
