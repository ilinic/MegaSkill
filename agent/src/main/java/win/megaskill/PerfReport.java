package win.megaskill;
import java.nio.file.*;
import java.io.*;
import java.util.*;
import com.fasterxml.jackson.databind.JsonNode;

/** Offline summary; never runs on the serving agent or blocks the index. */
final class PerfReport {
 private static final class Stats{
  final ArrayList<Long> waits=new ArrayList<>(),runs=new ArrayList<>();
  long count,sumWait;
  void add(long wait,long run){waits.add(wait);runs.add(run);count++;sumWait+=wait;}
  static double percentile(ArrayList<Long> sorted,double p){if(sorted.isEmpty())return 0;return sorted.get(Math.max(0,(int)Math.ceil(p*sorted.size())-1))/1000.0;}
  Map<String,Object> result(){waits.sort(null);runs.sort(null);return Map.of("samples",count,"wait_p50_ms",percentile(waits,.5),"wait_p95_ms",percentile(waits,.95),"wait_p99_ms",percentile(waits,.99),"wait_max_ms",percentile(waits,1),"wait_sum_ms",sumWait/1000.0,"run_p50_ms",percentile(runs,.5),"run_p95_ms",percentile(runs,.95),"run_p99_ms",percentile(runs,.99),"run_max_ms",percentile(runs,1));}
 }
 private static final Set<String> SQL_OPS=Set.of(
     "sqlite.revision.transaction","sqlite.embedding.transaction","sqlite.chunk.batch",
     "sqlite.commit","sqlite.rollback","sqlite.update","sqlite.open");

 static Map<String,Object> report(Path dir)throws IOException{
  Map<String,Stats> phases=new TreeMap<>(),requests=new TreeMap<>();
  Map<String,Stats> sqliteMonitor=new TreeMap<>(),sqliteOps=new TreeMap<>();
  Stats fgStats=new Stats(),bgStats=new Stats(),availStats=new Stats();
  Map<String,Long> outcomes=new TreeMap<>(),sqliteFailures=new TreeMap<>();
  Map<String,Long> temporalRetrieval=new TreeMap<>(),temporalDeferred=new TreeMap<>();
  Map<String,long[]> samples=new TreeMap<>();Map<String,Long> healthOutcomes=new TreeMap<>();
  Map<Integer,long[]> batches=new TreeMap<>();
  Map<String,long[]> loss=new HashMap<>();Set<String> clients=new HashSet<>();
  long records=0,bad=0,earliest=Long.MAX_VALUE,latest=0,completed=0;
  long preempts=0,queueMaxDepth=0,queueLastDepth=0,queueMaxAgeMs=0;
  long temporalAcked=0,temporalDepthLast=0,temporalDepthMax=0;
  for(int i=PerfLog.FILES-1;i>=0;i--){
   Path f=dir.resolve(i==0?"performance.jsonl":"performance."+i+".jsonl");
   if(!Files.isRegularFile(f))continue;
   try(BufferedReader in=Files.newBufferedReader(f)){
    String line;while((line=in.readLine())!=null){
     JsonNode e;
     try{e=Main.JSON.readTree(line);if(e==null||!e.isObject()||!e.has("phase")){bad++;continue;}}
     catch(Exception malformed){bad++;continue;}
     records++;
     String phase=e.path("phase").asText(),source=e.path("source").asText(),tool=e.path("tool").asText(),run=e.path("run").asText(),outcome=e.path("outcome").asText("unknown");
     long ts=e.path("ts").asLong(),wait=e.path("wait_us").asLong(),duration=e.path("run_us").asLong(),count=e.path("count").asLong(),queued=e.path("queued").asLong(),active=e.path("active").asLong();
     if(ts>0){earliest=Math.min(earliest,ts);latest=Math.max(latest,ts);}
     if(phase.equals("logger.flush")){
      long[] v=loss.computeIfAbsent(run,x->new long[2]);v[0]=Math.max(v[0],count);v[1]=Math.max(v[1],active);continue;
     }
     if(phase.startsWith("resource.")||phase.startsWith("cache.")){
      long[] a=samples.computeIfAbsent(phase,x->new long[]{0,0,Long.MAX_VALUE,Long.MIN_VALUE,0});
      a[0]++;a[1]+=count;a[2]=Math.min(a[2],count);a[3]=Math.max(a[3],count);a[4]=count;
     }
     if(phase.equals("onnx.batch.throughput")){
      int n=(int)queued;if(n>0&&n<=AdaptiveBatch.MAX_ITEMS){long[] v=batches.computeIfAbsent(n,x->new long[5]);v[0]++;v[1]+=n;v[2]+=count;v[3]+=duration;v[4]+=(long)n*active;}
     }
     if(phase.equals("onnx.adaptive.change")||phase.equals("onnx.batch.fallback")||phase.equals("sqlite.failure")||phase.startsWith("watchdog.")||phase.equals("temporal.deferred")||phase.equals("temporal.failure")||phase.equals("index.failure"))healthOutcomes.merge(phase+" | "+outcome,1L,Long::sum);
     if(phase.startsWith("sqlite.")&&phase.endsWith(".lock"))sqliteMonitor.computeIfAbsent(phase,x->new Stats()).add(wait,duration);
     else if(SQL_OPS.contains(phase))sqliteOps.computeIfAbsent(phase,x->new Stats()).add(wait,duration);
     else if(phase.equals("sqlite.failure"))sqliteFailures.merge(outcome,1L,Long::sum);
     if(phase.equals("index.availability"))availStats.add(wait,duration);
     else if(phase.equals("index.preempt"))preempts+=Math.max(1L,count);
     else if(phase.equals("index.queue")){queueLastDepth=count;queueMaxDepth=Math.max(queueMaxDepth,count);queueMaxAgeMs=Math.max(queueMaxAgeMs,active);}
     if(phase.equals("temporal.retrieval"))temporalRetrieval.merge(outcome,1L,Long::sum);
     else if(phase.equals("temporal.deferred"))temporalDeferred.merge(outcome,1L,Long::sum);
     else if(phase.equals("temporal.ack"))temporalAcked+=count;
     else if(phase.equals("temporal.queue.depth")){temporalDepthLast=count;temporalDepthMax=Math.max(temporalDepthMax,count);}
     if(phase.equals("index.file")||phase.equals("temporal.document")||phase.equals("analysis.inference"))bgStats.add(wait,duration);
     phases.computeIfAbsent(phase+" | "+source,x->new Stats()).add(wait,duration);
     if(phase.equals("request.run")||phase.equals("relay.rejected"))outcomes.merge(outcome,1L,Long::sum);
     if(phase.equals("request.total")){
      completed++;String client=e.path("client").asText();if(!client.isEmpty())clients.add(source+":"+client);
      requests.computeIfAbsent(source+" | "+tool,x->new Stats()).add(wait,wait+duration);
      fgStats.add(wait,wait+duration);
     }
    }
   }catch(NoSuchFileException ignored){/* rotation during read; snapshot is recommended */}
  }
  Map<String,Object> phaseStats=new TreeMap<>(),requestStats=new TreeMap<>();
  phases.forEach((k,v)->phaseStats.put(k,v.result()));requests.forEach((k,v)->requestStats.put(k,v.result()));
  Map<String,Object> resourceStats=new TreeMap<>();samples.forEach((key,a)->resourceStats.put(key,Map.of("samples",a[0],"sum",a[1],"min",a[2],"max",a[3],"last",a[4])));
  Map<String,Object> batchStats=new TreeMap<>();
  batches.forEach((size,v)->{
   long padded=v[4];double eff=padded>0?(double)v[2]/padded:0;
   batchStats.put(Integer.toString(size),Map.of("batches",v[0],"embeddings",v[1],"tokens",v[2],"padded_tokens",padded,"padding_efficiency",eff,"inference_ms",v[3]/1000.0,"embeddings_per_second",v[3]>0?v[1]*1_000_000.0/v[3]:0,"tokens_per_second",v[3]>0?v[2]*1_000_000.0/v[3]:0));
  });
  Map<String,Object> monStats=new TreeMap<>(),opStats=new TreeMap<>();
  sqliteMonitor.forEach((k,v)->monStats.put(k,v.result()));sqliteOps.forEach((k,v)->opStats.put(k,v.result()));
  Map<String,Object> sqliteSummary=Map.of("monitor_locks",monStats,"sql_operations",opStats,"failures",sqliteFailures);
  Map<String,Object> fgVsBg=Map.of("foreground",fgStats.result(),"background",bgStats.result());
  Map<String,Object> indexPriority=Map.of("availability",availStats.result(),"preempt_count",preempts,"queue_last_depth",queueLastDepth,"queue_max_depth",queueMaxDepth,"queue_max_oldest_ms",queueMaxAgeMs);
  Map<String,Object> temporalSummary=Map.of("retrieval_modes",temporalRetrieval,"deferred_reasons",temporalDeferred,"acked_documents",temporalAcked,"queue_depth_last",temporalDepthLast,"queue_depth_max",temporalDepthMax);
  long dropped=0,lost=0;for(long[] v:loss.values()){dropped+=v[0];lost+=v[1];}
  return Map.ofEntries(Map.entry("records",records),Map.entry("malformed_lines",bad),Map.entry("completed_requests",completed),Map.entry("distinct_observed_clients",clients.size()),Map.entry("first_ts",earliest==Long.MAX_VALUE?0:earliest),Map.entry("last_ts",latest),Map.entry("observed_requests_per_second",latest>earliest?completed*1000.0/(latest-earliest):0),Map.entry("reported_drops",dropped),Map.entry("reported_disk_loss",lost),Map.entry("request_outcomes",outcomes),Map.entry("resource_and_cache_samples",resourceStats),Map.entry("health_outcomes",healthOutcomes),Map.entry("embedding_batch_throughput",batchStats),Map.entry("foreground_vs_background",fgVsBg),Map.entry("index_priority",indexPriority),Map.entry("temporal_summary",temporalSummary),Map.entry("sqlite_summary",sqliteSummary),Map.entry("phases",phaseStats),Map.entry("request_latency_including_queue",requestStats));
 }
 static void print(Path dir)throws Exception{System.out.println(Main.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report(dir)));}
}
