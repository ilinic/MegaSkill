package win.megaskill;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
class PerfReportTest {
 @TempDir Path dir;
 @Test void reportIncludesQueueAndDrops()throws Exception{
  try(PerfLog p=PerfLog.open(dir,32,4,16384,60000)){
   try(var scope=PerfLog.scope(UUID.randomUUID().toString(),UUID.randomUUID().toString(),"local","search_knowledge","")){
    PerfLog.event("request.run",0,2000000,0,0,1,"ok");
    PerfLog.event("request.total",1000000,2000000,0,0,1,"ok");
    PerfLog.event("mutation.lock",1000000,4000000,0,0,1,"finished");
   }
  }
  var r=Main.JSON.valueToTree(PerfReport.report(dir));
  assertEquals(1,r.path("completed_requests").asInt());assertEquals(1,r.path("distinct_observed_clients").asInt());
  assertEquals(3.0,r.path("request_latency_including_queue").path("local | search_knowledge").path("run_p95_ms").asDouble());
  assertEquals(1.0,r.path("phases").path("mutation.lock | local").path("wait_p95_ms").asDouble());
 }
}
