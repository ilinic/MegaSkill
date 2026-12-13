package win.megaskill;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Real-model ONNX batch correctness, retrieval consistency, cache concurrency,
 * and intra-op thread verification. Uses read-only -Dmegaskill.model.cache when set.
 */
@EnabledIfSystemProperty(named="megaskill.integration",matches="true")
class EmbedderBatchIntegrationTest {
 @TempDir Path temp;

 private static List<String> buildMixedCorpus(){
  List<String> docs=new ArrayList<>();
  // Short Russian, English, mixed, code (reproducing 6-34 token range)
  docs.add("passage: Привет");
  docs.add("passage: Test");
  docs.add("passage: Ok");
  docs.add("passage: SELECT id, body FROM chunks WHERE id = ?");
  docs.add("passage: Быстрый тест пакета эмбеддингов на русском языке.");
  docs.add("passage: Adaptive ONNX batching with foreground priority gate.");
  docs.add("passage: Гибридный поиск: Lucene HNSW + BM25 + RRF.");
  docs.add("passage: Unicode check: αβγ 🚀 café résumé naïve");
  // Medium texts (~64, ~128, ~256 tokens)
  docs.add("passage: "+"Медоносные пчёлы передают координаты источников нектара с помощью виляющего танца. ".repeat(5));
  docs.add("passage: "+"Mixture-of-Experts offloading caches hot experts in VRAM and streams cold experts over PCIe. ".repeat(7));
  docs.add("passage: "+"for(int i=0;i<n;i++){sum+=a[i]*b[i];}\n".repeat(12));
  docs.add("passage: "+"Архитектурный эксперимент по снижению задержки памяти на потребительских GPU с 8 ГБ VRAM. ".repeat(14));
  // Near-boundary ~512-token-safe texts and near-duplicates
  docs.add("passage: "+"Distributed inference relies on predictable expert routing and bounded prefetch windows. ".repeat(24));
  docs.add("passage: "+"Distributed inference relies on predictable expert routing and bounded prefetch window. ".repeat(24));
  docs.add("passage: "+"Локальный поиск по истории сохраняет каждую ревизию файла в SQLite WAL без потерь. ".repeat(22));
  docs.add("passage: "+"Quantized ONNX inference requires verifying padding sensitivity across sequence lengths. ".repeat(10));
  return docs;
 }

 private static void assertValidVector(float[] v){
  assertNotNull(v);
  assertEquals(Embedder.DIM,v.length);
  double normSq=0;
  for(float x:v){
   assertTrue(Float.isFinite(x),"non-finite vector component");
   normSq+=(double)x*x;
  }
  assertEquals(1.0,Math.sqrt(normSq),1e-3,"L2 norm");
 }

 @Test void verifiesBatchSizesLengthsPermutationsAndReproducesMixedPadding()throws Exception{
  Path home=Files.createDirectories(temp.resolve("home"));
  try(Embedder emb=new Embedder(home)){
   List<String> corpus=buildMixedCorpus();
   List<float[]> singles=new ArrayList<>(corpus.size());
   for(String s:corpus){
    float[] v=emb.embed(s);
    assertValidVector(v);
    singles.add(v);
   }

   // 1. Equal-length batches (zero padding) across batch 2, 4, 8, 16, 32
   for(int len:List.of(16,64,128,256)){
    String unit="token ";
    StringBuilder sb=new StringBuilder("passage: ");
    while(emb.tokens(sb.toString())<len)sb.append(unit);
    String fixed=sb.toString();
    int actualTokens=emb.tokens(fixed);
    float[] expected=emb.embed(fixed);
    for(int b:List.of(2,4,8,16,32)){
     if(b*actualTokens>AdaptiveBatch.MAX_PADDED_TOKENS)continue;
     List<String> batch=Collections.nCopies(b,fixed);
     List<float[]> actual=emb.inferUncheckedBatch(batch);
     double minCos=1.0,maxDiff=0.0,maxRmse=0.0;
     for(float[] v:actual){
      assertValidVector(v);
      var cmp=Embedder.compare(expected,v);
      minCos=Math.min(minCos,cmp.cosine());
      maxDiff=Math.max(maxDiff,cmp.maxAbs());
      maxRmse=Math.max(maxRmse,cmp.rmse());
      assertTrue(cmp.compatible(),"Equal-length drift at len="+len+" batch="+b+" cos="+cmp.cosine()+" maxAbs="+cmp.maxAbs());
     }
     System.out.printf(Locale.ROOT,"EQUAL len=%d batch=%d minCos=%.5f maxAbs=%.5f maxRmse=%.5f%n",len,b,minCos,maxDiff,maxRmse);
    }
   }

   // 2. Reproduce live extreme-padding scenario [6, 6, 6, 23, 27, 30, 32, 34] and compare with bounded bucketing
   List<String> extreme=List.of(
       "passage: Ok",
       "passage: Test",
       "passage: Привет",
       "passage: Гибридный поиск Lucene HNSW и BM25 для локальной библиотеки.",
       "passage: Adaptive ONNX batching with foreground priority and bounded cache writes.",
       "passage: Локальный индекс хранит ревизии документов и кеш эмбеддингов в SQLite.",
       "passage: Quantized int8 models may shift activations when padded with many pad tokens.",
       "passage: Verification checks cosine similarity and max component difference against single inference."
   );
   List<float[]> extremeSingle=new ArrayList<>();
   for(String s:extreme)extremeSingle.add(emb.embed(s));
   List<float[]> extremeBatch=emb.inferUncheckedBatch(extreme);
   double extremeMinCos=1.0,extremeMaxDiff=0.0;
   for(int i=0;i<extreme.size();i++){
    var cmp=Embedder.compare(extremeSingle.get(i),extremeBatch.get(i));
    extremeMinCos=Math.min(extremeMinCos,cmp.cosine());
    extremeMaxDiff=Math.max(extremeMaxDiff,cmp.maxAbs());
   }
   System.out.printf(Locale.ROOT,"EXTREME_MIXED batch=8 minCos=%.5f maxAbs=%.5f%n",extremeMinCos,extremeMaxDiff);

   // 3. Production embedBackground on full mixed corpus (after warmup promotion) + reversed permutation
   // Warmup passes so AdaptiveBatch promotes sizes above 1
   for(int w=0;w<4;w++)emb.embedBackground(corpus,()->false);
   List<float[]> bg1=emb.embedBackground(corpus,()->false);
   assertEquals(corpus.size(),bg1.size());
   double bgMinCos=1.0,bgMaxDiff=0.0,bgMaxRmse=0.0;
   for(int i=0;i<corpus.size();i++){
    assertValidVector(bg1.get(i));
    var cmp=Embedder.compare(singles.get(i),bg1.get(i));
    bgMinCos=Math.min(bgMinCos,cmp.cosine());
    bgMaxDiff=Math.max(bgMaxDiff,cmp.maxAbs());
    bgMaxRmse=Math.max(bgMaxRmse,cmp.rmse());
    assertTrue(cmp.compatible(),"Background batch drift at index "+i+" cos="+cmp.cosine()+" maxAbs="+cmp.maxAbs());
   }
   System.out.printf(Locale.ROOT,"PROD_BOUNDED_MIXED n=%d minCos=%.5f maxAbs=%.5f maxRmse=%.5f enabled=%s%n",
       corpus.size(),bgMinCos,bgMaxDiff,bgMaxRmse,emb.adaptiveStatus().get("enabled"));
   assertTrue((Boolean)emb.adaptiveStatus().get("enabled"),"Adaptive batching must remain enabled after recoverable checks");

   // Permutation invariance: reversed input order restores exact vector mapping
   List<String> reversed=new ArrayList<>(corpus);
   Collections.reverse(reversed);
   List<float[]> bgRev=emb.embedBackground(reversed,()->false);
   for(int i=0;i<corpus.size();i++){
    float[] orig=bg1.get(i);
    float[] rev=bgRev.get(corpus.size()-1-i);
    var cmp=Embedder.compare(orig,rev);
    assertTrue(cmp.compatible(),"Permutation mismatch at "+i+" cos="+cmp.cosine()+" maxAbs="+cmp.maxAbs());
   }
  }
 }

 @Test void retrievalConsistencyCacheConcurrencyAndCancellation()throws Exception{
  Path home=Files.createDirectories(temp.resolve("home-ret"));
  Path root=Files.createDirectories(temp.resolve("lib"));
  Path skill=Files.createDirectories(root.resolve("bench"));
  Files.writeString(skill.resolve("SKILL.md"),"---\nname: bench\ndescription: benchmark\n---\n");
  List<String> docs=List.of(
      "Квантовые вычисления используют суперпозицию и запутанность кубитов.",
      "Оптические нейронные сети используют интерференцию света для матричного умножения.",
      "Mixture-of-Experts routing reduces active FLOPs per token by activating top-k experts.",
      "3D NAND Compute-in-Memory exploits flash cell arrays for massive weight storage.",
      "Lucene HNSW combines dense vectors with BM25 lexical ranking via reciprocal rank fusion.",
      "SQLite WAL allows concurrent readers while a writer commits bounded batches.",
      "AlphaFold predicts protein 3D structure from amino acid sequences.",
      "CRISPR-Cas9 edits genomic DNA using a guide RNA.",
      "Спекулятивное декодирование ускоряет генерацию текста при помощи малой черновой модели.",
      "Диффузионные языковые модели генерируют несколько токенов параллельно."
  );
  for(int i=0;i<docs.size();i++){
   Files.writeString(skill.resolve("doc"+i+".md"),docs.get(i));
  }

  try(Embedder emb=new Embedder(home)){
   List<String> passages=docs.stream().map(d->"passage: "+d).toList();
   List<float[]> singleVecs=new ArrayList<>();
   for(String p:passages)singleVecs.add(emb.embed(p));
   List<float[]> batchVecs=emb.embedBackground(passages,()->false);

   List<String> queries=List.of(
       "query: how does MoE routing reduce compute",
       "query: оптические матрицы интерференция света",
       "query: как работает спекулятивное декодирование с черновой моделью",
       "query: SQLite concurrent reads during writes"
   );
   int[] expectedTop={2,1,8,5};
   int top1Matches=0;
   int totalOverlap3=0;
   for(int q=0;q<queries.size();q++){
    float[] qv=emb.embed(queries.get(q));
    int bestSingle=argMaxDot(qv,singleVecs);
    int bestBatch=argMaxDot(qv,batchVecs);
    assertEquals(expectedTop[q],bestSingle,"Single retrieval relevance for query "+q);
    assertEquals(bestSingle,bestBatch,"Batch top-1 diverged from single for query "+q);
    List<Integer> top3Single=topK(qv,singleVecs,3);
    List<Integer> top3Batch=topK(qv,batchVecs,3);
    assertTrue(top3Batch.contains(expectedTop[q]),"Recall@3 failed for query "+q);
    long overlap=top3Single.stream().filter(top3Batch::contains).count();
    assertTrue(overlap>=2,"Top-3 overlap too low for query "+q+": "+top3Single+" vs "+top3Batch);
    top1Matches++;
    totalOverlap3+=(int)overlap;
   }
   System.out.printf(Locale.ROOT,"RETRIEVAL_CONSISTENCY recall_at_1=%.2f recall_at_3=%.2f avg_top3_overlap=%.2f/3%n",
       (double)top1Matches/queries.size(),1.0,(double)totalOverlap3/queries.size());
   assertEquals(queries.size(),top1Matches);

   // Cancellation does not disable adaptive batching
   assertThrows(CancellationException.class,()->emb.embedBackground(passages,()->true));
   assertTrue((Boolean)emb.adaptiveStatus().get("enabled"));

   // Concurrent SQLite reads/writes are NOT blocked while embedBackground is running
   try(History h=new History(home,root,emb::tokens)){
    List<History.EmbeddingInput> inputs=new ArrayList<>();
    var attrs=Files.readAttributes(skill.resolve("doc0.md"),java.nio.file.attribute.BasicFileAttributes.class);
    for(int i=0;i<docs.size();i++){
     var head=h.record("bench","doc"+i+".md",Filesafe.sha(docs.get(i)),docs.get(i),attrs,"scan","test",null,true);
     try(var c=h.open();var p=History.sql(c,"SELECT vc.chunk,ch.body FROM version_chunks vc JOIN chunks ch ON ch.id=vc.chunk WHERE vc.revision=? AND vc.original=0",head.id());var r=p.executeQuery()){
      while(r.next())inputs.add(new History.EmbeddingInput(r.getLong(1),r.getString(2),null));
     }
    }
    ExecutorService ex=Executors.newFixedThreadPool(2);
    AtomicBoolean readerDone=new AtomicBoolean();
    Future<List<float[]>> writerTask=ex.submit(()->{
     try(var c=h.open()){return History.cachedBatch(c,inputs,emb,()->false);}
    });
    Future<?> readerTask=ex.submit(()->{
     try{
      for(int i=0;i<20;i++){assertNotNull(h.head("bench","doc0.md"));Thread.sleep(5);}
      readerDone.set(true);
     }catch(Exception e){throw new RuntimeException(e);}
    });
    readerTask.get(10,TimeUnit.SECONDS);
    assertTrue(readerDone.get());
    assertEquals(inputs.size(),writerTask.get(30,TimeUnit.SECONDS).size());
    ex.shutdownNow();
   }
  }
 }

 @Test void compareIntraOpThreadsAfterWarmup()throws Exception{
  List<String> sample=buildMixedCorpus();
  int maxT=Math.min(8,Runtime.getRuntime().availableProcessors());
  Set<Integer> threadCounts=new LinkedHashSet<>(List.of(1,2,4,maxT));
  for(int t:threadCounts){
   Path h=Files.createDirectories(temp.resolve("threads-"+t));
   try(Embedder emb=new Embedder(h,t)){
    emb.embedBackground(sample,()->false); // warmup
    long t0=System.nanoTime();
    int runs=3;
    for(int r=0;r<runs;r++)emb.inferUncheckedBatch(sample.subList(4,12));
    long ns=System.nanoTime()-t0;
    System.out.printf(Locale.ROOT,"THREADS=%d elapsed_ms=%.1f emb_per_s=%.1f%n",
        t,ns/1e6,(runs*8.0)*1e9/ns);
   }
  }
 }

 private static int argMaxDot(float[] q,List<float[]> docs){
  return topK(q,docs,1).getFirst();
 }
 private static List<Integer> topK(float[] q,List<float[]> docs,int k){
  List<Integer> idx=new ArrayList<>(docs.size());
  double[] scores=new double[docs.size()];
  for(int i=0;i<docs.size();i++){
   idx.add(i);
   double d=0;for(int j=0;j<q.length;j++)d+=q[j]*docs.get(i)[j];
   scores[i]=d;
  }
  idx.sort((a,b)->Double.compare(scores[b],scores[a]));
  return idx.subList(0,Math.min(k,idx.size()));
 }
}
