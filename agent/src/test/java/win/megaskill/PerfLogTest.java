package win.megaskill;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class PerfLogTest {
 @TempDir Path dir;
 @Test void boundedConcurrentBufferAndPrivacy()throws Exception{
  try(PerfLog p=PerfLog.open(dir,128,4,16384,60000)){
   try(var pool=Executors.newFixedThreadPool(8)){
    List<Future<?>> jobs=new ArrayList<>();
    for(int i=0;i<8;i++)jobs.add(pool.submit(()->{
     try(var scope=PerfLog.scope(UUID.randomUUID().toString(),"bad secret","local","search_knowledge",PerfLog.target("private/path.md"))){
      for(int j=0;j<1000;j++)PerfLog.event("test.event",1000,2000,j,0,0,"ok");
     }
    }));
    for(var f:jobs)f.get(5,TimeUnit.SECONDS);
   }
   var status=PerfLog.status();assertTrue(((Number)status.get("buffered")).intValue()<=128);
   assertTrue(((Number)status.get("dropped")).longValue()>0);
  }
  assertFalse(PerfLog.enabled());
  try(var paths=Files.list(dir)){
   var all=paths.toList();var logs=all.stream().filter(f->f.getFileName().toString().startsWith("performance.")).toList();
   var rollups=all.stream().filter(f->f.getFileName().toString().startsWith("rollup-")).toList();
   assertTrue(rollups.size()<=6);assertFalse(rollups.isEmpty());
   for(Path f:rollups){assertTrue(Files.size(f)<=PerfHealth.LIMIT);for(String line:Files.readAllLines(f)){assertFalse(line.contains("private/path.md"));assertFalse(line.contains("bad secret"));assertTrue(Main.JSON.readTree(line).has("phases"));}}assertTrue(logs.size()<=4);assertFalse(logs.isEmpty());
   for(Path f:logs){assertTrue(Files.size(f)<=16384);for(String line:Files.readAllLines(f)){
    assertFalse(line.contains("bad secret"));assertFalse(line.contains("private/path.md"));
    assertTrue(Main.JSON.readTree(line).has("phase"));
   }}
  }
 }
 @Test void recordsWaitAndVersionConflict(){
  try(PerfLog p=PerfLog.open(dir,32,2,4096,60000)){
   try(var scope=PerfLog.scope(UUID.randomUUID().toString(),"","local","write_document",PerfLog.target("test/a.md"))){
    PerfLog.event("mutation.lock",3500,5000,0,0,0,"finished");
    assertEquals("VERSION_CONFLICT",PerfLog.outcome(Map.of("error","VERSION_CONFLICT: reread")));
    assertEquals("error",PerfLog.outcome(Map.of("error","secret error details")));
   }
  }
  assertTrue(Files.exists(dir.resolve("performance.jsonl")));
 }
}
