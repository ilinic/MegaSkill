package win.megaskill;

import java.nio.file.*;
import java.util.*;
import java.lang.management.ManagementFactory;
import java.util.concurrent.atomic.AtomicBoolean;

/** Online hill-climbing on actual cache misses. No synthetic throughput benchmark. */
final class AdaptiveBatch {
 static final int MAX_ITEMS=32, MAX_PADDED_TOKENS=4096;
 static final long TARGET_NS=180_000_000L, FOREGROUND_WAIT_NS=100_000_000L;
 private static final int SAMPLES=4, COOLDOWN=24;
 private final Band[] bands=new Band[4];
 private final Path state;
 private final int cpus=Runtime.getRuntime().availableProcessors();
 private final AtomicBoolean pressure=new AtomicBoolean();
 private final com.sun.management.OperatingSystemMXBean os=
     ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean bean?bean:null;
 private volatile boolean disabled;
 private long sampleAt;
 private boolean resourcePressure;
 private static final class Band{
  int size=1,accepted=1,previous=1,samples,cooldown;
  long tokens,nanos;
  double baseline;
  boolean trial;
  void clear(){samples=0;tokens=0;nanos=0;}
 }
 AdaptiveBatch(Path state){
  this.state=state;for(int i=0;i<bands.length;i++)bands[i]=new Band();
  if(state==null)return;
  try{
   var n=Main.JSON.readTree(Files.readString(state));
   if(n.path("schema").asInt()!=1||n.path("cpus").asInt()!=cpus||!Embedder.REV.equals(n.path("model").asText()))return;
   for(int i=0;i<bands.length;i++){
    int v=n.path("sizes").path(i).asInt(1);
    if(v>0&&v<=MAX_ITEMS&&(v&(v-1))==0){bands[i].size=Math.min(v,8);bands[i].accepted=bands[i].size;}
   }
  }catch(Exception ignored){/* advisory state, never blocks startup */}
 }
 private static int band(int length){return length<=64?0:length<=128?1:length<=256?2:3;}
 private static int cap(int length){return Integer.highestOneBit(Math.max(1,Math.min(MAX_ITEMS,MAX_PADDED_TOKENS/Math.max(1,length))));}
 void foregroundWait(long nanos){if(nanos>=FOREGROUND_WAIT_NS)pressure.set(true);}
 void storagePressure(){pressure.set(true);}
 void disable(){disabled=true;}
 boolean disabled(){return disabled;}
 /** Sample resources at most once per five seconds, not per chunk. */
 private boolean underPressure(){
  long now=System.nanoTime();
  if(os!=null&&(sampleAt==0||now-sampleAt>=5_000_000_000L)){
   sampleAt=now;
   try{
    long free=os.getFreeMemorySize(),total=os.getTotalMemorySize();
    double system=os.getCpuLoad(),process=os.getProcessCpuLoad();
    resourcePressure=(free>=0&&total>0&&free<Math.max(256L<<20,total/25))
        ||(system>=.95&&process>=0&&process<.55);
   }catch(RuntimeException ignored){resourcePressure=false;}
  }
  return resourcePressure||pressure.getAndSet(false);
 }
 synchronized int select(int length){return select(length,underPressure());}
 synchronized int select(int length,boolean pressured){
  if(disabled)return 1;
  Band b=bands[band(length)];int cap=cap(length);
  if(b.size>cap){b.size=cap;b.accepted=Math.min(b.accepted,cap);b.trial=false;b.baseline=0;b.clear();}
  if(pressured){
   int old=b.size;b.size=Math.max(1,b.size/2);
   if(old!=b.size)PerfLog.event("onnx.adaptive.change",0,0,b.size,old,length,"resource_or_wait_pressure");b.accepted=b.size;b.trial=false;b.baseline=0;b.cooldown=COOLDOWN;b.clear();
  }
  return b.size;
 }
 /** Compare actual non-padding tokens per second in the same length band.
  * Only full batches inform throughput; slow tails can still cause backoff. */
 synchronized void observe(int length,int selected,int items,long tokens,long nanos){
  if(disabled||items<1||nanos<=0)return;
  Band b=bands[band(length)];
  if(selected!=b.size)return;
  if(nanos>TARGET_NS&&items>1){
   int old=b.size;b.size=Math.max(1,b.size/2);b.accepted=b.size;b.trial=false;b.baseline=0;b.cooldown=COOLDOWN;b.clear();
   PerfLog.event("onnx.adaptive.change",0,0,b.size,old,length,"slow_batch");return;
  }
  if(items!=selected)return;
  b.tokens+=tokens;b.nanos+=nanos;b.samples++;
  if(b.samples<SAMPLES)return;
  double rate=(double)b.tokens/Math.max(1,b.nanos);b.clear();
  if(b.trial){
   if(rate<b.baseline*1.05){
    int old=b.size;b.size=b.previous;b.accepted=b.previous;b.cooldown=COOLDOWN;
    PerfLog.event("onnx.adaptive.change",0,0,b.size,old,length,"throughput_regression");
    b.trial=false;b.baseline=0;return;
   }
   b.accepted=b.size;b.trial=false;
  }
  b.baseline=rate;
  if(b.cooldown>0){b.cooldown=Math.max(0,b.cooldown-SAMPLES);return;}
  if(b.size<cap(length)){
   b.previous=b.size;b.size=Math.min(cap(length),b.size*2);b.trial=true;
   PerfLog.event("onnx.adaptive.change",0,0,b.size,b.previous,length,"trial");
  }
 }
 synchronized Map<String,Object> status(){
  return Map.of("enabled",!disabled,"sizes",Arrays.stream(bands).mapToInt(b->disabled?1:b.size).toArray(),
    "accepted_sizes",Arrays.stream(bands).mapToInt(b->disabled?1:b.accepted).toArray(),"max_items",MAX_ITEMS,
    "max_padded_tokens",MAX_PADDED_TOKENS,"target_batch_ms",TARGET_NS/1_000_000L);
 }
 /** At graceful close only. Persist accepted sizes, not an unproven trial. */
 void save(){
  if(state==null)return;
  Map<String,Object> snapshot;
  synchronized(this){snapshot=Map.of("schema",1,"model",Embedder.REV,"cpus",cpus,
       "sizes",Arrays.stream(bands).mapToInt(b->disabled?1:b.accepted).toArray());}
  Path tmp=null;
  try{
   tmp=Files.createTempFile(state.getParent(),"batch-",".tmp");
   Files.writeString(tmp,Main.JSON.writeValueAsString(snapshot));
   Files.move(tmp,state,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
  }catch(Exception ignored){/* best effort; use safe defaults next launch */}
  finally{if(tmp!=null)try{Files.deleteIfExists(tmp);}catch(Exception ignored){}}
 }
}
