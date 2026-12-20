package win.megaskill;

import java.io.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.regex.Pattern;

/**
 * Bounded, best-effort performance trace. Producers never wait for disk or buffer capacity.
 * Only the daemon serializes JSON and writes/rotates files. No request content or credentials.
 */
final class PerfLog implements AutoCloseable {
 static final int CAPACITY=16384, FILES=4;
 static final long FILE_BYTES=16L*1024*1024, FLUSH_MS=1000;
 private static volatile PerfLog active;
 private static final ThreadLocal<Trace> TRACE=new ThreadLocal<>();
 private static final Trace EMPTY=new Trace("","","","","");
 private static final Pattern UUID=Pattern.compile("[a-f0-9-]{36}");
 private static final Pattern HEX=Pattern.compile("[a-f0-9]{16,64}");
 private static final String SALT=java.util.UUID.randomUUID().toString();
 private final Path dir;
 private final int capacity,files;
 private final long fileBytes,flushMs;
 private final Semaphore slots;
 private final ConcurrentLinkedQueue<Event> queue=new ConcurrentLinkedQueue<>();
 private final AtomicLong dropped=new AtomicLong(),lost=new AtomicLong(),written=new AtomicLong();
 private final AtomicBoolean closing=new AtomicBoolean();
 private final Thread writer;
 private final PerfHealth health;
 private final LongAdder cacheHits=new LongAdder(),cacheMisses=new LongAdder();
 private final ConcurrentHashMap<Long,Watch> watches=new ConcurrentHashMap<>();
 private final String run=java.util.UUID.randomUUID().toString();
 private OutputStream out;
 private long bytes,reportedDropped,reportedLost;
 record Trace(String id,String client,String source,String tool,String target){}
 record Event(long ts,String run,String request,String client,String source,String tool,String target,
              String thread,String phase,long wait_us,long run_us,long count,long queued,long active,String outcome){}
 private PerfLog(Path dir,int capacity,int files,long fileBytes,long flushMs){
  this.dir=dir;this.capacity=capacity;this.files=files;this.fileBytes=fileBytes;this.flushMs=flushMs;
  slots=new Semaphore(capacity);health=new PerfHealth(dir);
  writer=new Thread(this::loop,"megaskill-perf-writer");writer.setDaemon(true);writer.setPriority(Thread.MIN_PRIORITY);
 }
 static PerfLog start(Path home){
  if("0".equals(System.getenv("MEGASKILL_PERF_LOG")))return null;
  return open(home.resolve("diagnostics"),CAPACITY,FILES,FILE_BYTES,FLUSH_MS);
 }
 static synchronized PerfLog open(Path dir,int capacity,int files,long fileBytes,long flushMs){
  if(active!=null)throw new IllegalStateException("Performance logger already running");
  if(capacity<1||files<1||fileBytes<256||flushMs<1)throw new IllegalArgumentException("Invalid diagnostics bounds");
  PerfLog p=new PerfLog(dir,capacity,files,fileBytes,flushMs);active=p;p.writer.start();
  event("logger.start",0,0,capacity,files,fileBytes,"ready");return p;
 }
 static boolean enabled(){return active!=null;}
 static void cache(boolean hit){PerfLog p=active;if(p!=null){if(hit)p.cacheHits.increment();else p.cacheMisses.increment();}}
 static void sqlFailure(Throwable error){
  if(!enabled())return;
  Throwable e=error;for(int i=0;e!=null&&i<6;i++,e=e.getCause())if(e instanceof java.sql.SQLException sql){
   int code=sql.getErrorCode();int primary=code&255;
   event("sqlite.failure",0,0,code,0,0,primary==5?"busy":primary==6?"locked":"sql_error");return;
  }
 }
 static Watch watch(String phase){
  PerfLog p=active;if(p==null)return Watch.DISABLED;
  long id=Thread.currentThread().threadId();Trace trace=TRACE.get();
  Watch w=new Watch(p,id,phase,trace==null?EMPTY:trace,p.watches.get(id));
  p.watches.put(id,w);return w;
 }
 static final class Watch implements AutoCloseable{
  static final Watch DISABLED=new Watch(null,0,"",EMPTY,null);
  final PerfLog owner;final long thread,start;final String phase;final Trace trace;final Watch previous;
  Watch(PerfLog p,long thread,String phase,Trace trace,Watch previous){owner=p;this.thread=thread;this.phase=phase;this.trace=trace;this.previous=previous;start=now();}
  public void close(){if(owner!=null){if(previous==null)owner.watches.remove(thread,this);else owner.watches.replace(thread,this,previous);}}
 }

 static long now(){return System.nanoTime();}
 static long us(long nanos){return Math.max(0,nanos/1000);}
 static long elapsed(long since){return System.nanoTime()-since;}
 static String safeId(String s){return s!=null&&(UUID.matcher(s).matches()||HEX.matcher(s).matches())?s:"";}
 static String toolName(String s){return switch(s==null?"":s){
  case "browse","search","read","write","history","list_skills","get_skill","list_documents","search_knowledge","read_document","write_document","create_skill","delete_document","get_status",
       "get_history","get_version","compare_versions","restore_version","search_at_date","get_knowledge_history","record_knowledge_event"->s;
  default->"unknown";};}
 // Salted process-local fingerprint: useful for repeated edits to the same path, no raw path stored.
 static String target(String s){
  if(!enabled()||s==null||s.isEmpty())return "";
  try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest((SALT+"\0"+s).getBytes(StandardCharsets.UTF_8)),0,8);}
  catch(Exception e){return "";}
 }
 static Scope scope(String id,String client,String source,String tool,String target){
  if(!enabled())return new Scope(null,false);
  Trace old=TRACE.get();TRACE.set(new Trace(safeId(id),safeId(client),source,toolName(tool),target));return new Scope(old,true);
 }
 static Scope background(String source,String target){
  if(!enabled())return new Scope(null,false);
  Trace old=TRACE.get();TRACE.set(new Trace(java.util.UUID.randomUUID().toString(),"",source,"",target));return new Scope(old,true);
 }
 static Scope file(String target){
  if(!enabled())return new Scope(null,false);
  Trace old=TRACE.get(),t=old==null?EMPTY:old;TRACE.set(new Trace(t.id,t.client,t.source,t.tool,target));return new Scope(old,true);
 }
 static final class Scope implements AutoCloseable{
  private final Trace previous;private final boolean set;
  Scope(Trace previous,boolean set){this.previous=previous;this.set=set;}
  public void close(){if(set){if(previous==null)TRACE.remove();else TRACE.set(previous);}}
 }
 static boolean inRequest(){Trace t=TRACE.get();return t!=null&&!t.tool.isEmpty();}
 static String currentTarget(){Trace t=TRACE.get();return t==null?"":t.target;}
 static Span span(String phase){return new Span(phase,0,0);}
 static Span lockSpan(String phase,long started){return new Span(phase,elapsed(started),0);}
 static final class Span implements AutoCloseable{
  private final String phase;private final long wait,start;private long count;
  Span(String phase,long wait,long count){this.phase=phase;this.wait=wait;this.count=count;start=now();}
  void count(long n){count=n;}
  public void close(){event(phase,wait,elapsed(start),count,0,0,"finished");}
 }
 static void event(String phase,long waitNanos,long runNanos,long count,long queued,long busy,String outcome){
  PerfLog p=active;if(p==null||p.closing.get())return;
  if(!p.slots.tryAcquire()){p.dropped.incrementAndGet();return;}
  Trace t=TRACE.get();if(t==null)t=EMPTY;
  p.queue.offer(new Event(System.currentTimeMillis(),p.run,t.id,t.client,t.source,t.tool,t.target,
      Thread.currentThread().getName(),phase,us(waitNanos),us(runNanos),count,queued,busy,outcome));
 }
 static void slow(Watch w,long duration){
  PerfLog p=active;if(p==null||p.closing.get()||p.watches.get(w.thread)!=w)return;
  if(!p.slots.tryAcquire()){p.dropped.incrementAndGet();return;}
  Trace t=w.trace;
  p.queue.offer(new Event(System.currentTimeMillis(),p.run,t.id,t.client,t.source,t.tool,t.target,
      "thread-"+w.thread,"watchdog.slow",0,us(duration),w.thread,0,0,w.phase));
 }
 static String outcome(Object value){
  if(value instanceof Map<?,?> m&&m.containsKey("error")){
   Object err=m.get("error");String s=err instanceof String st?st:"";
   for(String code:List.of("VERSION_CONFLICT","ALREADY_EXISTS","REMOTE_WRITES_DISABLED","AGENT_BUSY","NOT_FOUND","SKILL_NOT_FOUND","OUTCOME_UNKNOWN"))
    if(s.startsWith(code))return code;
   return "error";
  }
  return "ok";
 }
 static Map<String,Object> status(){
  PerfLog p=active;if(p==null)return Map.of("enabled",false);
  return Map.of("enabled",true,"buffered",p.capacity-p.slots.availablePermits(),"dropped",p.dropped.get(),"lost_on_disk_error",p.lost.get(),"written",p.written.get(),"max_bytes",p.fileBytes*p.files,"cache_hits",p.cacheHits.sum(),"cache_misses",p.cacheMisses.sum(),"rollup_errors",p.health.errors());
 }
 private Path path(int generation){return dir.resolve(generation==0?"performance.jsonl":"performance."+generation+".jsonl");}
 private void openFile()throws IOException{
  if(out!=null)return;
  Files.createDirectories(dir);
  bytes=Files.exists(path(0))?Files.size(path(0)):0;
  if(bytes>=fileBytes)rotate();
  else out=new BufferedOutputStream(Files.newOutputStream(path(0),StandardOpenOption.CREATE,StandardOpenOption.APPEND),64*1024);
 }
 private void rotate()throws IOException{
  if(out!=null){try{out.close();}finally{out=null;}}
  Files.deleteIfExists(path(files-1));
  for(int i=files-2;i>=0;i--)if(Files.exists(path(i)))Files.move(path(i),path(i+1),StandardCopyOption.REPLACE_EXISTING);
  bytes=0;out=new BufferedOutputStream(Files.newOutputStream(path(0),StandardOpenOption.CREATE,StandardOpenOption.TRUNCATE_EXISTING),64*1024);
 }
 private void write(Event event)throws IOException{
  byte[] line=(Main.JSON.writeValueAsString(event)+"\n").getBytes(StandardCharsets.UTF_8);
  if(line.length>fileBytes){lost.incrementAndGet();return;}
  openFile();if(bytes+line.length>fileBytes)rotate();out.write(line);bytes+=line.length;
 }
 private void flushBatch(){
  // Drain at most one full buffer per cycle, and report exact totals for missing records.
  long n=0;Event e;
  try{
   while(n<capacity&&(e=queue.poll())!=null){slots.release();n++;health.record(e);write(e);}
   write(new Event(System.currentTimeMillis(),run,"","","","","","megaskill-perf-writer","logger.flush",
     0,0,dropped.get(),capacity-slots.availablePermits(),lost.get(),"cumulative"));
   if(out!=null)out.flush();written.addAndGet(n);reportedDropped=dropped.get();reportedLost=lost.get();
  }catch(Exception ex){
   lost.addAndGet(n); // conservative: entire failed batch may have been lost
   if(out!=null)try{out.close();}catch(IOException ignored){}finally{out=null;}
  }
 }
 private void loop(){
  try{
   while(!closing.get()){
    try{Thread.sleep(flushMs);}catch(InterruptedException ignored){}
    if(!queue.isEmpty()||dropped.get()!=reportedDropped||lost.get()!=reportedLost)flushBatch();
    health.tick(cacheHits.sum(),cacheMisses.sum(),watches.values());
   }
   // Producers are disabled; drain any remaining events on orderly exit.
   while(!queue.isEmpty()){flushBatch();if(out==null&& !queue.isEmpty()){Event e;while((e=queue.poll())!=null){slots.release();lost.incrementAndGet();}break;}}
  }finally{health.close();if(out!=null)try{out.close();}catch(IOException ignored){}}
 }
 @Override public void close(){
  if(!closing.compareAndSet(false,true))return;
  synchronized(PerfLog.class){if(active==this)active=null;}
  writer.interrupt();
  try{writer.join(3000);}catch(InterruptedException e){Thread.currentThread().interrupt();}
 }
}
