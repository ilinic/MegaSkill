package win.megaskill;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
class AdaptiveBatchTest {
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
 @Test void paddingAndPoolingIgnorePadding(){
  long[][] p=Embedder.padded(List.of(new long[]{5,6},new long[]{7}),2,1);
  assertArrayEquals(new long[]{7,1},p[1]);
  float[][] v=new float[2][Embedder.DIM];v[0][0]=1;v[1][1]=1000;
  float[] out=Embedder.pool(v,new long[]{1,0});
  assertEquals(1f,out[0]);assertEquals(0f,out[1]);assertTrue(Embedder.compatible(out,out.clone()));
 }
 @Test void foregroundWinsAtBatchBoundary()throws Exception{
  InferenceGate g=new InferenceGate();
  g.enter(false);
  try(var executor=Executors.newFixedThreadPool(2)){
   var order=new java.util.concurrent.ConcurrentLinkedQueue<String>();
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
