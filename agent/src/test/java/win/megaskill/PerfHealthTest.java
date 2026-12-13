package win.megaskill;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;

class PerfHealthTest {
 @TempDir Path dir;
 @Test void aggregateAndWatch()throws Exception{
  PerfHealth h=new PerfHealth(dir);
  h.record(new PerfLog.Event(60_000,"run","","","index.fast","","","worker","sqlite.commit",2,10,1,0,0,"finished"));
  h.record(new PerfLog.Event(60_001,"run","","","index.fast","","","worker","sqlite.commit",4,20,1,0,0,"finished"));
  h.close();
  var row=Main.JSON.readTree(Files.readString(dir.resolve("rollup-minute.jsonl"))).path("phases").path("sqlite.commit|index.fast|finished");
  assertEquals(2,row.path("events").asLong());assertEquals(30,row.path("run_us_sum").asLong());assertEquals(4,row.path("wait_us_max").asLong());
 }

 @Test void cacheAndSqlCounters()throws Exception{
  try(var p=PerfLog.open(dir,128,4,16384,60000)){
   PerfLog.cache(true);PerfLog.cache(false);PerfLog.sqlFailure(new java.sql.SQLException("private",null,5));
   try(var w=PerfLog.watch("index.file")){assertNotNull(w);}
   assertEquals(1L,PerfLog.status().get("cache_hits"));assertEquals(1L,PerfLog.status().get("cache_misses"));
  }
  String log=Files.readString(dir.resolve("performance.jsonl"));assertTrue(log.contains("sqlite.failure"));assertFalse(log.contains("private"));
 }

 @Test void survivesUnwritableDiagnosticsPathAndQueueOverflowWithoutBlocking()throws Exception{
  Path blocked=Files.writeString(dir.resolve("not-a-directory"),"occupied");
  long t0=System.nanoTime();
  try(var p=PerfLog.open(blocked,8,2,1024,10)){
   for(int i=0;i<500;i++)PerfLog.event("test.flood",0,10,i,0,0,"ok");
   Thread.sleep(50);
   var st=PerfLog.status();
   assertTrue(((Number)st.get("dropped")).longValue()>0,"Overflow must drop without blocking");
   assertTrue(((Number)st.get("lost_on_disk_error")).longValue()>0||((Number)st.get("rollup_errors")).longValue()>0,
       "Disk write failure must be accounted, not thrown");
  }
  assertTrue((System.nanoTime()-t0)<3_000_000_000L);
 }
}
