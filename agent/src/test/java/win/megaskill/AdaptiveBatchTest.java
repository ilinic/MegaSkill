package win.megaskill;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class AdaptiveBatchTest {
 @TempDir Path temp;

 @Test void learnsFromUsefulWorkAndBacksOff(){
  AdaptiveBatch a=new AdaptiveBatch(null);
  assertEquals(1,a.select(100,false));
  for(int i=0;i<4;i++)a.observe(100,1,1,100,40_000_000);
  assertEquals(2,a.select(100,false));
  for(int i=0;i<4;i++)a.observe(100,2,2,200,60_000_000);
  assertEquals(4,a.select(100,false));
  for(int i=0;i<4;i++)a.observe(100,4,4,400,150_000_000);
  assertEquals(2,a.select(100,false));
  assertEquals(1,a.select(100,true));
  for(int i=0;i<100;i++){int n=a.select(512,false);assertTrue(n*512<=AdaptiveBatch.MAX_PADDED_TOKENS);a.observe(512,n,n,(long)n*512,40_000_000);}
  a.disable();assertEquals(1,a.select(512,false));
 }

 @Test void driftBackoffIsolatesSingleBandAndPinsAfterRepeatedDrift(){
  AdaptiveBatch a=new AdaptiveBatch(null);
  // Promote both band 0 (<=64) and band 2 (<=256) to size 4.
  for(int i=0;i<4;i++){a.observe(32,1,1,32,40_000_000);a.observe(200,1,1,200,40_000_000);}
  assertEquals(4,a.select(32,false)==2?growTo4(a,32):a.select(32,false));
  assertEquals(4,growTo4(a,200));
  // Drift on band 0 at batch=4: band 0 drops to 2, band 2 stays at 4 and enabled!
  a.driftBackoff(0,4);
  assertFalse(a.disabled());
  assertEquals(2,a.select(32,false));
  assertEquals(4,a.select(200,false));
  // Repeated drift pins band 0 at 2.
  a.driftBackoff(0,4);
  a.driftBackoff(0,4);
  @SuppressWarnings("unchecked")
  int[] maxAllowed=(int[])a.status().get("max_allowed");
  assertEquals(2,maxAllowed[0]);
  assertEquals(AdaptiveBatch.MAX_ITEMS,maxAllowed[2]);
 }

 private static int growTo4(AdaptiveBatch a,int len){
  assertEquals(2,a.select(len,false));
  for(int i=0;i<4;i++)a.observe(len,2,2,2L*len,50_000_000);
  return a.select(len,false);
 }

 @Test void sustainedRegressionHysteresisAndPressureSignals(){
  AdaptiveBatch a=new AdaptiveBatch(null);
  for(int i=0;i<4;i++)a.observe(64,1,1,64,60_000_000);
  assertEquals(2,a.select(64,false));
  for(int i=0;i<4;i++)a.observe(64,2,2,128,40_000_000);
  assertEquals(4,a.select(64,false));
  // Reject trial to 4 -> slow_batch backs off to 2.
  a.observe(64,4,4,256,200_000_000);
  assertEquals(2,a.select(64,false));
  // Foreground wait & storage pressure step down size.
  a.foregroundWait(AdaptiveBatch.FOREGROUND_WAIT_NS);
  assertEquals(1,a.select(64));
  for(int i=0;i<30;i++){int s=a.select(64,false);a.observe(64,s,s,64L*s,20_000_000);}
  assertTrue(a.select(64,false)>=2);
  a.storagePressure();
  assertEquals(1,a.select(64));
 }

 @Test void persistsAndResetsOnHardwareOrModelMismatch()throws Exception{
  Path file=temp.resolve("adaptive-batch.json");
  AdaptiveBatch a=new AdaptiveBatch(file);
  for(int i=0;i<4;i++)a.observe(64,1,1,64,60_000_000);
  assertEquals(2,a.select(64,false));
  for(int i=0;i<4;i++)a.observe(64,2,2,128,50_000_000);
  assertEquals(4,a.select(64,false));
  for(int i=0;i<4;i++)a.observe(64,4,4,256,40_000_000);
  a.driftBackoff(1,8);
  a.save();

  AdaptiveBatch reloaded=new AdaptiveBatch(file);
  assertEquals(4,reloaded.select(64,false));
  @SuppressWarnings("unchecked")
  int[] maxAllowed=(int[])reloaded.status().get("max_allowed");
  assertEquals(4,maxAllowed[1]);

  // Simulate different CPU count -> resets to 1.
  var node=Main.JSON.readTree(Files.readString(file));
  ((com.fasterxml.jackson.databind.node.ObjectNode)node).put("cpus",9999);
  Files.writeString(file,Main.JSON.writeValueAsString(node));
  AdaptiveBatch mismatched=new AdaptiveBatch(file);
  assertEquals(1,mismatched.select(64,false));
 }

 @Test void paddingBucketingAndComparison(){
  assertEquals(14,Embedder.maxBatchLength(6));
  assertEquals(34,Embedder.maxBatchLength(23));
  assertEquals(64,Embedder.maxBatchLength(60));
  assertEquals(128,Embedder.maxBatchLength(100));
  assertEquals(256,Embedder.maxBatchLength(200));

  long[][] p=Embedder.padded(List.of(new long[]{5,6},new long[]{7}),2,1);
  assertArrayEquals(new long[]{7,1},p[1]);
  float[][] v=new float[2][Embedder.DIM];v[0][0]=1;v[1][1]=1000;
  float[] out=Embedder.pool(v,new long[]{1,0});
  assertEquals(1f,out[0]);assertEquals(0f,out[1]);
  var cmp=Embedder.compare(out,out.clone());
  assertTrue(cmp.compatible());
  assertEquals(1.0,cmp.cosine(),1e-6);
  assertEquals(0.0,cmp.maxAbs(),1e-6);
  assertFalse(Embedder.compare(out,new float[Embedder.DIM]).compatible());
 }

 @Test void foregroundWinsAtBatchBoundary()throws Exception{
  InferenceGate g=new InferenceGate();
  g.enter(false);
  try(var executor=Executors.newFixedThreadPool(2)){
   var order=new ConcurrentLinkedQueue<String>();
   Future<?> bg=executor.submit(()->{g.enter(false);try{order.add("background");}finally{g.leave();}});
   Future<?> fg=executor.submit(()->{g.enter(true);try{order.add("foreground");}finally{g.leave();}});
   long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
   while(g.waitingForeground()==0&&System.nanoTime()<until)Thread.sleep(1);
   int waiting=g.waitingForeground();g.leave();
   fg.get(3,TimeUnit.SECONDS);bg.get(3,TimeUnit.SECONDS);
   assertEquals(1,waiting);assertEquals(List.of("foreground","background"),new ArrayList<>(order));
  }
 }
}
