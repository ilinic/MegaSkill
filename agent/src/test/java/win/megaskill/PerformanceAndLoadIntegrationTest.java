package win.megaskill;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Isolated A/B telemetry overhead measurement and concurrent MCP load test
 * during background indexing. Uses read-only -Dmegaskill.model.cache when set.
 */
@EnabledIfSystemProperty(named="megaskill.integration",matches="true")
class PerformanceAndLoadIntegrationTest {
 @TempDir Path temp;

 private void runWorkload(Path root,Path home)throws Exception{
  try(Knowledge k=new Knowledge(root,home)){
   KnowledgeIntegrationTest.awaitScan(k,0);
   for(int q=0;q<8;q++){
    var res=Main.JSON.valueToTree(Main.invoke(k,"search_knowledge",
        Main.JSON.createObjectNode().put("skill","lab").put("query","superconducting resonator phase "+q).put("top_k",5),true));
    assertFalse(res.has("error"));
   }
  }
 }

 @Test void telemetryOverheadABAndConcurrentMcpLoadDuringIndexing()throws Exception{
  // 1. Telemetry overhead A/B on identical isolated corpus (12 docs + 8 queries)
  Path rootOff=Files.createDirectories(temp.resolve("ab-lib-off"));
  Path homeOff=Files.createDirectories(temp.resolve("ab-home-off"));
  Path rootOn=Files.createDirectories(temp.resolve("ab-lib-on"));
  Path homeOn=Files.createDirectories(temp.resolve("ab-home-on"));
  for(Path r:List.of(rootOff,rootOn)){
   Path lab=Files.createDirectories(r.resolve("lab"));
   Files.writeString(lab.resolve("SKILL.md"),"---\nname: lab\ndescription: ab\n---\n");
   for(int i=0;i<12;i++){
    Files.writeString(lab.resolve("doc-"+i+".md"),
        "Superconducting fluxonium resonator phase measurement "+i+"\n\n"+
        "Cryogenic microwave readout achieves high fidelity across repeated runs.\n\n".repeat(4));
   }
  }

  assertFalse(PerfLog.enabled());
  long tOffStart=System.nanoTime();
  runWorkload(rootOff,homeOff);
  long offNs=System.nanoTime()-tOffStart;

  long onNs;
  try(PerfLog perf=PerfLog.open(homeOn.resolve("diagnostics"),PerfLog.CAPACITY,PerfLog.FILES,PerfLog.FILE_BYTES,PerfLog.FLUSH_MS)){
   long tOnStart=System.nanoTime();
   runWorkload(rootOn,homeOn);
   onNs=System.nanoTime()-tOnStart;
  }
  double offMs=offNs/1e6, onMs=onNs/1e6;
  double deltaPct=(onMs-offMs)/Math.max(1.0,offMs)*100.0;
  System.out.printf(Locale.ROOT,"TELEMETRY_AB perf_off_ms=%.1f perf_on_ms=%.1f diff_pct=%.2f%%%n",offMs,onMs,deltaPct);

  // 2. Concurrent MCP load (16 parallel logical clients, 64 requests) during background indexing
  Path loadRoot=Files.createDirectories(temp.resolve("load-lib"));
  Path loadHome=Files.createDirectories(temp.resolve("load-home"));
  Path loadLab=Files.createDirectories(loadRoot.resolve("lab"));
  Files.writeString(loadLab.resolve("SKILL.md"),"---\nname: lab\ndescription: load\n---\n");
  Files.writeString(loadLab.resolve("target.md"),"Optical interferometry baseline for phase stability.");
  Path bgFolder=Files.createDirectories(temp.resolve("load-bg"));
  String bgText="Background archive section on steam thermodynamics and classical mechanics.\n\n".repeat(25);
  for(int i=0;i<30;i++){
   Files.writeString(bgFolder.resolve(String.format("bg-%02d.txt",i)),"Archive "+i+"\n\n"+bgText);
  }
  var settings=new FolderSettings(loadHome,loadRoot);
  settings.save(bgFolder.toString(),false);

  Path diagDir=loadHome.resolve("diagnostics");
  try(PerfLog perf=PerfLog.open(diagDir,PerfLog.CAPACITY,PerfLog.FILES,PerfLog.FILE_BYTES,200);
      Knowledge k=new Knowledge(loadRoot,loadHome)){
   // Wait briefly for target.md in managed lab to be searchable while background folder is indexing
   long waitStart=System.currentTimeMillis();
   while(System.currentTimeMillis()-waitStart<15_000){
    var s=Main.JSON.valueToTree(Main.invoke(k,"search_knowledge",
        Main.JSON.createObjectNode().put("skill","lab").put("query","interferometry").put("top_k",1),true));
    if(s.path("results").size()>0)break;
    Thread.sleep(50);
   }

   int clients=16, totalReqs=64;
   ExecutorService pool=Executors.newFixedThreadPool(clients);
   CountDownLatch go=new CountDownLatch(1);
   AtomicInteger errors=new AtomicInteger();
   List<Future<?>> futures=new ArrayList<>(totalReqs);
   for(int i=0;i<totalReqs;i++){
    final int idx=i;
    final String clientId=UUID.nameUUIDFromBytes(("client-"+(i%clients)).getBytes()).toString();
    futures.add(pool.submit(()->{
     go.await();
     String tool=switch(idx%4){
      case 0->"search_knowledge";
      case 1->"read_document";
      case 2->"list_documents";
      default->"get_status";
     };
     var args=switch(idx%4){
      case 0->Main.JSON.createObjectNode().put("skill","lab").put("query","optical interferometry "+idx).put("top_k",3);
      case 1->Main.JSON.createObjectNode().put("skill","lab").put("path","target.md");
      case 2->Main.JSON.createObjectNode().put("skill","lab").put("limit",20);
      default->Main.JSON.createObjectNode();
     };
     long arrived=PerfLog.now();
     try(var trace=PerfLog.scope(UUID.randomUUID().toString(),clientId,"local",tool,"")){
      long began=PerfLog.now();
      Object val=Main.invoke(k,tool,args,true);
      PerfLog.event("request.run",0,PerfLog.elapsed(began),0,0,0,PerfLog.outcome(val));
      PerfLog.event("request.total",0,PerfLog.elapsed(arrived),0,0,0,PerfLog.outcome(val));
      if(Main.JSON.valueToTree(val).has("error"))errors.incrementAndGet();
     }
     return null;
    }));
   }
   go.countDown();
   for(var f:futures)f.get(30,TimeUnit.SECONDS);
   pool.shutdownNow();
   assertEquals(0,errors.get(),"Zero errors under concurrent MCP load");
   KnowledgeIntegrationTest.awaitScan(k,waitStart);
  }finally{
   settings.save("",false);
  }

  var report=Main.JSON.valueToTree(PerfReport.report(diagDir));
  assertEquals(64,report.path("completed_requests").asInt());
  assertEquals(16,report.path("distinct_observed_clients").asInt());
  assertEquals(0,report.path("reported_drops").asLong());
  var fg=report.path("foreground_vs_background").path("foreground");
  System.out.printf(Locale.ROOT,
      "CONCURRENT_LOAD clients=16 reqs=64 rps=%.1f fg_p50_ms=%.2f fg_p95_ms=%.2f fg_p99_ms=%.2f drops=%d%n",
      report.path("observed_requests_per_second").asDouble(),
      fg.path("run_p50_ms").asDouble(),
      fg.path("run_p95_ms").asDouble(),
      fg.path("run_p99_ms").asDouble(),
      report.path("reported_drops").asLong());
 }
}
