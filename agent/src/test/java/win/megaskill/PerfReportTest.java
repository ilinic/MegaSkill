package win.megaskill;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class PerfReportTest {
 @TempDir Path dir;
 @Test void reportIncludesQueueDropsAndStructuredSummaries()throws Exception{
  try(PerfLog p=PerfLog.open(dir,64,4,16384,60000)){
   try(var scope=PerfLog.scope(UUID.randomUUID().toString(),UUID.randomUUID().toString(),"local","search_knowledge","")){
    PerfLog.event("request.run",0,2000000,0,0,1,"ok");
    PerfLog.event("request.total",1000000,2000000,0,0,1,"ok");
    PerfLog.event("mutation.lock",1000000,4000000,0,0,1,"finished");
    PerfLog.event("sqlite.head.lock",500_000,100_000,0,0,0,"finished");
    PerfLog.event("sqlite.commit",0,3_000_000,0,0,0,"finished");
    PerfLog.event("onnx.batch.throughput",0,10_000_000,200,4,64,"ok");
    PerfLog.event("index.availability",0,5_000_000,1,1,0,"agent_write");
    PerfLog.event("index.preempt",0,0,1,6,0,"yield_to_urgent");
    PerfLog.event("index.queue",0,0,12,2,250,"scanning");
    PerfLog.event("temporal.retrieval",0,0,3,0,0,"temporal_ann");
    PerfLog.event("temporal.deferred",0,0,1,0,0,"foreground_waiting");
    PerfLog.event("temporal.ack",0,0,4,0,0,"cooperative");
    PerfLog.event("temporal.queue.depth",0,0,9,4,4,"Catching up");
   }
  }
  var r=Main.JSON.valueToTree(PerfReport.report(dir));
  assertEquals(1,r.path("completed_requests").asInt());assertEquals(1,r.path("distinct_observed_clients").asInt());
  assertEquals(3.0,r.path("request_latency_including_queue").path("local | search_knowledge").path("run_p95_ms").asDouble());
  assertEquals(1.0,r.path("phases").path("mutation.lock | local").path("wait_p95_ms").asDouble());

  var batch4=r.path("embedding_batch_throughput").path("4");
  assertEquals(200,batch4.path("tokens").asLong());
  assertEquals(256,batch4.path("padded_tokens").asLong());
  assertEquals(200.0/256.0,batch4.path("padding_efficiency").asDouble(),1e-6);

  assertEquals(1,r.path("foreground_vs_background").path("foreground").path("samples").asInt());
  assertEquals(5.0,r.path("index_priority").path("availability").path("run_p95_ms").asDouble());
  assertEquals(1,r.path("index_priority").path("preempt_count").asLong());
  assertEquals(12,r.path("index_priority").path("queue_max_depth").asLong());
  assertEquals(250,r.path("index_priority").path("queue_max_oldest_ms").asLong());

  assertEquals(1,r.path("temporal_summary").path("retrieval_modes").path("temporal_ann").asLong());
  assertEquals(1,r.path("temporal_summary").path("deferred_reasons").path("foreground_waiting").asLong());
  assertEquals(4,r.path("temporal_summary").path("acked_documents").asLong());
  assertEquals(9,r.path("temporal_summary").path("queue_depth_last").asLong());

  assertEquals(1,r.path("sqlite_summary").path("monitor_locks").path("sqlite.head.lock").path("samples").asInt());
  assertEquals(1,r.path("sqlite_summary").path("sql_operations").path("sqlite.commit").path("samples").asInt());
 }
}
