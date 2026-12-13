package win.megaskill;

import java.nio.file.*;
import java.util.*;
import java.lang.management.ManagementFactory;
import java.util.concurrent.atomic.AtomicBoolean;

/** Online hill-climbing on actual cache misses. No synthetic throughput benchmark. */
final class AdaptiveBatch {
 static final int MAX_ITEMS=32, MAX_PADDED_TOKENS=4096;
 static final long TARGET_NS=180_000_000L, FOREGROUND_WAIT_NS=100_000_000L;
 private static final int SAMPLES=4, COOLDOWN=24, DRIFT_COOLDOWN=64, MAX_DRIFT_PIN=3;
 private final Band[] bands=new Band[4];
 private final Path state;
 private final int cpus=Runtime.getRuntime().availableProcessors();
 private final com.sun.management.OperatingSystemMXBean os=
     ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean bean?bean:null;
 private final long ramGb=os!=null?Math.max(1L,os.getTotalMemorySize()/(1024L*1024L*1024L)):0L;
 private final AtomicBoolean foregroundPressure=new AtomicBoolean();
 private final AtomicBoolean storagePressure=new AtomicBoolean();
 private volatile boolean disabled;
 private volatile String disabledReason="";
 private long sampleAt;
 private boolean resourcePressure;

 private static final class Band{
  int size=1,accepted=1,previous=1,maxAllowed=MAX_ITEMS,samples,cooldown,driftCount,consecutiveRegressions;
  long tokens,nanos;
  double baseline,emaRate;
  boolean trial;
  void clear(){samples=0;tokens=0;nanos=0;}
 }

 AdaptiveBatch(Path state){
  this.state=state;for(int i=0;i<bands.length;i++)bands[i]=new Band();
  if(state==null)return;
  try{
   var n=Main.JSON.readTree(Files.readString(state));
   int schema=n.path("schema").asInt();
   if((schema!=1&&schema!=2)||n.path("cpus").asInt()!=cpus||!Embedder.REV.equals(n.path("model").asText()))return;
   if(schema>=2&&ramGb>0&&n.path("ram_gb").asLong(ramGb)!=ramGb)return;
   for(int i=0;i<bands.length;i++){
    int v=n.path("sizes").path(i).asInt(1);
    int max=schema>=2?n.path("max_allowed").path(i).asInt(MAX_ITEMS):MAX_ITEMS;
    if(max>=1&&max<=MAX_ITEMS&&(max&(max-1))==0)bands[i].maxAllowed=max;
    if(v>0&&v<=MAX_ITEMS&&(v&(v-1))==0){
     bands[i].size=Math.min(Math.min(v,8),bands[i].maxAllowed);
     bands[i].accepted=bands[i].size;
    }
   }
  }catch(Exception ignored){/* advisory state, never blocks startup */}
 }

 static int band(int length){return length<=64?0:length<=128?1:length<=256?2:3;}
 static int cap(int length){return Integer.highestOneBit(Math.max(1,Math.min(MAX_ITEMS,MAX_PADDED_TOKENS/Math.max(1,length))));}

 void foregroundWait(long nanos){if(nanos>=FOREGROUND_WAIT_NS)foregroundPressure.set(true);}
 void storagePressure(){storagePressure.set(true);}
 void disable(){disable("manual");}
 void disable(String reason){disabled=true;disabledReason=reason==null||reason.isBlank()?"unknown":reason;}
 boolean disabled(){return disabled;}
 String disabledReason(){return disabledReason;}

 /** Sample OS resources at most once per five seconds, without consuming wait/storage pressure flags. */
 private boolean sampleResourcePressure(){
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
  return resourcePressure;
 }
 boolean isUnderPressure(){return sampleResourcePressure();}

 synchronized int select(int length){
  boolean rp=sampleResourcePressure();
  boolean fg=foregroundPressure.getAndSet(false);
  boolean sp=storagePressure.getAndSet(false);
  String reason=fg?"foreground_wait":sp?"storage_pressure":rp?"resource_pressure":null;
  return selectWithReason(length,reason);
 }

 synchronized int select(int length,boolean pressured){
  return selectWithReason(length,pressured?"resource_or_wait_pressure":null);
 }

 private int selectWithReason(int length,String pressureReason){
  if(disabled)return 1;
  Band b=bands[band(length)];
  int limit=Math.min(cap(length),b.maxAllowed);
  if(b.size>limit){b.size=limit;b.accepted=Math.min(b.accepted,limit);b.trial=false;b.baseline=0;b.emaRate=0;b.consecutiveRegressions=0;b.clear();}
  if(pressureReason!=null){
   int old=b.size;b.size=Math.max(1,b.size/2);
   if(old!=b.size)PerfLog.event("onnx.adaptive.change",0,0,b.size,old,length,pressureReason);
   b.accepted=b.size;b.trial=false;b.baseline=0;b.emaRate=0;b.consecutiveRegressions=0;b.cooldown=COOLDOWN;b.clear();
  }
  return b.size;
 }

 /** Per-band drift isolation: reduce only the failing band's ceiling and apply cooldown. */
 synchronized void driftBackoff(int bandIdx,int failedSize){
  if(disabled||bandIdx<0||bandIdx>=bands.length)return;
  Band b=bands[bandIdx];
  int nextMax=Math.max(1,failedSize/2);
  b.driftCount++;
  b.maxAllowed=Math.min(b.maxAllowed,nextMax);
  int old=b.size;
  b.size=Math.min(b.size,b.maxAllowed);
  b.accepted=Math.min(b.accepted,b.maxAllowed);
  b.trial=false;b.baseline=0;b.emaRate=0;b.consecutiveRegressions=0;b.cooldown=DRIFT_COOLDOWN;b.clear();
  PerfLog.event("onnx.adaptive.change",0,0,b.size,old,bandIdx,"drift_backoff");
 }

 /** Compare actual non-padding tokens per second in the same length band.
  * Only full batches inform throughput; slow tails can still cause backoff. */
 synchronized void observe(int length,int selected,int items,long tokens,long nanos){
  if(disabled||items<1||nanos<=0)return;
  Band b=bands[band(length)];
  if(selected!=b.size)return;
  if(nanos>TARGET_NS&&items>1){
   int old=b.size;b.size=Math.max(1,b.size/2);b.accepted=b.size;b.trial=false;b.baseline=0;b.emaRate=0;b.consecutiveRegressions=0;b.cooldown=COOLDOWN;b.clear();
   PerfLog.event("onnx.adaptive.change",0,0,b.size,old,length,"slow_batch");return;
  }
  if(items!=selected)return;
  b.tokens+=tokens;b.nanos+=nanos;b.samples++;
  if(b.samples<SAMPLES)return;
  double rate=(double)b.tokens/Math.max(1,b.nanos);b.clear();
  b.emaRate=b.emaRate<=0?rate:(0.35*rate+0.65*b.emaRate);
  if(b.trial){
   if(rate<b.baseline*1.05){
    int old=b.size;b.size=b.previous;b.accepted=b.previous;b.cooldown=COOLDOWN;
    PerfLog.event("onnx.adaptive.change",0,0,b.size,old,length,"throughput_regression");
    b.trial=false;b.baseline=0;b.emaRate=0;b.consecutiveRegressions=0;return;
   }
   b.accepted=b.size;b.trial=false;b.baseline=rate;b.emaRate=rate;b.consecutiveRegressions=0;
  }else{
   if(b.baseline<=0){b.baseline=rate;b.emaRate=rate;}
   else if(b.emaRate<b.baseline*0.90){
    b.consecutiveRegressions++;
    if(b.consecutiveRegressions>=2&&b.size>1){
     int old=b.size;b.size=Math.max(1,b.size/2);b.accepted=b.size;b.cooldown=COOLDOWN;
     PerfLog.event("onnx.adaptive.change",0,0,b.size,old,length,"sustained_regression");
     b.baseline=0;b.emaRate=0;b.consecutiveRegressions=0;return;
    }
   }else{
    b.consecutiveRegressions=0;
    b.baseline=0.5*b.baseline+0.5*b.emaRate;
   }
  }
  if(b.cooldown>0){
   b.cooldown=Math.max(0,b.cooldown-SAMPLES);
   if(b.cooldown==0&&b.driftCount>0&&b.driftCount<MAX_DRIFT_PIN&&b.maxAllowed<MAX_ITEMS){
    b.maxAllowed=Math.min(MAX_ITEMS,b.maxAllowed*2);
   }
   return;
  }
  int limit=Math.min(cap(length),b.maxAllowed);
  if(b.size<limit){
   b.previous=b.size;b.size=Math.min(limit,b.size*2);b.trial=true;
   PerfLog.event("onnx.adaptive.change",0,0,b.size,b.previous,length,"trial");
  }
 }

 synchronized Map<String,Object> status(){
  Map<String,Object> out=new LinkedHashMap<>();
  out.put("enabled",!disabled);
  if(disabled&&!disabledReason.isEmpty())out.put("disabled_reason",disabledReason);
  out.put("sizes",Arrays.stream(bands).mapToInt(b->disabled?1:b.size).toArray());
  out.put("accepted_sizes",Arrays.stream(bands).mapToInt(b->disabled?1:b.accepted).toArray());
  out.put("max_allowed",Arrays.stream(bands).mapToInt(b->disabled?1:b.maxAllowed).toArray());
  out.put("max_items",MAX_ITEMS);
  out.put("max_padded_tokens",MAX_PADDED_TOKENS);
  out.put("target_batch_ms",TARGET_NS/1_000_000L);
  return out;
 }

 /** At graceful close only. Persist accepted sizes and drift caps, not unproven trials. */
 void save(){
  if(state==null)return;
  Map<String,Object> snapshot;
  synchronized(this){snapshot=Map.of("schema",2,"model",Embedder.REV,"cpus",cpus,"ram_gb",ramGb,
       "sizes",Arrays.stream(bands).mapToInt(b->disabled?1:b.accepted).toArray(),
       "max_allowed",Arrays.stream(bands).mapToInt(b->b.maxAllowed).toArray());}
  Path tmp=null;
  try{
   if(state.getParent()!=null)Files.createDirectories(state.getParent());
   tmp=Files.createTempFile(state.getParent(),"batch-",".tmp");
   Files.writeString(tmp,Main.JSON.writeValueAsString(snapshot));
   Files.move(tmp,state,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
  }catch(Exception ignored){/* best effort; use safe defaults next launch */}
  finally{if(tmp!=null)try{Files.deleteIfExists(tmp);}catch(Exception ignored){}}
 }
}
