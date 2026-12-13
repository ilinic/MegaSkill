package win.megaskill;

import java.lang.management.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/** Only the existing diagnostics writer calls this class. No SQL, no producer I/O. */
final class PerfHealth {
 static final long LIMIT=4L*1024*1024;
 private final Path dir;
 private final Bucket[] buckets={new Bucket("minute",60_000),new Bucket("hour",3_600_000),new Bucket("day",86_400_000)};
 private final AtomicLong failures=new AtomicLong();
 private long lastSample,lastDeadlock,previousHits,previousMisses;
 private final Runtime runtime=Runtime.getRuntime();
 PerfHealth(Path dir){this.dir=dir;}
 long errors(){return failures.get();}
 private static final class Stats{
  long n,wait,run,maxWait,maxRun,count,minCount=Long.MAX_VALUE,maxCount=Long.MIN_VALUE,lastCount;
  void add(PerfLog.Event e){n++;wait+=e.wait_us();run+=e.run_us();maxWait=Math.max(maxWait,e.wait_us());maxRun=Math.max(maxRun,e.run_us());count+=e.count();minCount=Math.min(minCount,e.count());maxCount=Math.max(maxCount,e.count());lastCount=e.count();}
  Map<String,Long> value(){return Map.of("events",n,"wait_us_sum",wait,"run_us_sum",run,"wait_us_max",maxWait,"run_us_max",maxRun,"count_sum",count,"count_min",minCount,"count_max",maxCount,"count_last",lastCount);}
 }
 private static final class Bucket{
  final String name;final long period;long start=-1;
  final Map<String,Stats> rows=new HashMap<>();
  Bucket(String name,long period){this.name=name;this.period=period;}
 }
 void record(PerfLog.Event e){
  for(Bucket b:buckets){
   long at=e.ts()/b.period*b.period;
   if(b.start<0)b.start=at;
   if(at>b.start){flush(b,false);b.start=at;}
   // Use a bounded set of phase/source/outcome combinations, never file names or IDs.
   String key=e.phase()+"|"+e.source()+"|"+e.outcome();
   if(!b.rows.containsKey(key)&&b.rows.size()>=255)key="other";
   b.rows.computeIfAbsent(key,x->new Stats()).add(e);
  }
 }
 private void flush(Bucket b,boolean partial){
  if(b.rows.isEmpty())return;
  try{
   Files.createDirectories(dir);
   Path file=dir.resolve("rollup-"+b.name+".jsonl"),old=dir.resolve("rollup-"+b.name+".1.jsonl");
   Map<String,Object> rows=new TreeMap<>();b.rows.forEach((k,v)->rows.put(k,v.value()));
   byte[] bytes=(Main.JSON.writeValueAsString(Map.of("start_ms",b.start,"period_ms",b.period,"partial",partial,"phases",rows))+"\n").getBytes(StandardCharsets.UTF_8);
   if(bytes.length>LIMIT){failures.incrementAndGet();return;}
   if(Files.exists(file)&&Files.size(file)+bytes.length>LIMIT)Files.move(file,old,StandardCopyOption.REPLACE_EXISTING);
   Files.write(file,bytes,StandardOpenOption.CREATE,StandardOpenOption.APPEND);
  }catch(Exception e){failures.incrementAndGet();}
  finally{b.rows.clear();}
 }
 void tick(long hits,long misses,Collection<PerfLog.Watch> watches){
  long now=System.currentTimeMillis();
  for(Bucket b:buckets)if(b.start>=0&&now/b.period*b.period>b.start){flush(b,false);b.start=now/b.period*b.period;}
  if(now-lastSample<10_000)return;
  lastSample=now;
  try{
   var os=ManagementFactory.getOperatingSystemMXBean();
   if(os instanceof com.sun.management.OperatingSystemMXBean x){
    double cpu=x.getProcessCpuLoad(),system=x.getCpuLoad();
    if(cpu>=0)metric("resource.process_cpu_bp",Math.round(cpu*10000));
    if(system>=0)metric("resource.system_cpu_bp",Math.round(system*10000));
    metric("resource.free_ram_bytes",x.getFreeMemorySize());
    metric("resource.total_ram_bytes",x.getTotalMemorySize());
   }
   metric("resource.heap_used_bytes",runtime.totalMemory()-runtime.freeMemory());
   metric("resource.heap_max_bytes",runtime.maxMemory());
   long gcCount=0,gcMs=0;
   for(var gc:ManagementFactory.getGarbageCollectorMXBeans()){gcCount+=Math.max(0,gc.getCollectionCount());gcMs+=Math.max(0,gc.getCollectionTime());}
   metric("resource.gc_count_total",gcCount);metric("resource.gc_ms_total",gcMs);
   var threads=ManagementFactory.getThreadMXBean();metric("resource.threads",threads.getThreadCount());
   metric("cache.hits_delta",Math.max(0,hits-previousHits));metric("cache.misses_delta",Math.max(0,misses-previousMisses));previousHits=hits;previousMisses=misses;
   for(var w:watches){
    long duration=PerfLog.elapsed(w.start);
    if(duration>=30_000_000_000L)
     PerfLog.slow(w,duration);
   }
   if(now-lastDeadlock>=30_000){
    lastDeadlock=now;long[] dead=threads.findDeadlockedThreads();
    if(dead!=null)PerfLog.event("watchdog.deadlock",0,0,dead.length,0,0,"jvm_detected");
   }
  }catch(Exception e){failures.incrementAndGet();}
 }
 private static void metric(String phase,long value){PerfLog.event(phase,0,0,value,0,0,"sample");}
 void close(){for(Bucket b:buckets)flush(b,true);}
}
