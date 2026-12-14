package win.megaskill;
import ai.onnxruntime.*;
import ai.djl.huggingface.tokenizers.*;
import java.nio.file.*;
import java.net.*;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

final class Embedder implements AutoCloseable {
 static final String REV="761b726dd34fb83930e26aab4e9ac3899aa1fa78";
 static final int DIM=384;
 static final String MODEL_CACHE_PROPERTY="megaskill.model.cache";
 // Human-readable model state for the tray before Knowledge is ready (first start downloads ~135 MB).
 private static volatile String progress="Loading model";
 static String progress(){return progress;}
 private final OrtEnvironment env=OrtEnvironment.getEnvironment();
 private final OrtSession session;
 private final HuggingFaceTokenizer tokenizer;
 private final InferenceGate gate=new InferenceGate();
 private final Object tokenizerLock=new Object();
 private final AdaptiveBatch adaptive;
 private final long padId;
 private final int intraOpThreads;
 private final Set<Integer> validated=ConcurrentHashMap.newKeySet();
 private final AtomicLong batchRuns=new AtomicLong();
 private final AtomicInteger consecutiveRuntimeFailures=new AtomicInteger();
 private final ConcurrentHashMap<String,Long> diagLogAt=new ConcurrentHashMap<>();
 private volatile boolean closed;

 record Comparison(double cosine,double maxAbs,double rmse,boolean compatible){}
 private static final class BatchDriftException extends IllegalStateException{
  final int band,batchSize,minLen,maxLen,checkedIndex;
  final long paddedTokens;
  final Comparison comparison;
  BatchDriftException(int band,int batchSize,int minLen,int maxLen,long paddedTokens,int checkedIndex,Comparison comparison){
   super("Batch embedding drift");
   this.band=band;this.batchSize=batchSize;this.minLen=minLen;this.maxLen=maxLen;
   this.paddedTokens=paddedTokens;this.checkedIndex=checkedIndex;this.comparison=comparison;
  }
 }

 Embedder(Path home)throws Exception{
  this(home,defaultThreads());
 }
 Embedder(Path home,int intraOpThreads)throws Exception{
  this.intraOpThreads=Math.max(1,intraOpThreads);
  Path tok=cachedModelFile("tokenizer.json","0b44a9d7b51c3c62626640cda0e2c2f70fdacdc25bbbd68038369d14ebdf4c39");
  Path model=cachedModelFile("model.onnx","f80102d3f2a1229f387d3c81909990d8945513e347b0eab049f7de3c6f98c193");
  if(tok==null||model==null){
   Path dir=home.resolve("models/e5-small-"+REV);Files.createDirectories(dir);
   if(tok==null)tok=download(dir,"tokenizer.json","tokenizer.json","0b44a9d7b51c3c62626640cda0e2c2f70fdacdc25bbbd68038369d14ebdf4c39");
   if(model==null)model=download(dir,"model.onnx","onnx/model_quantized.onnx","f80102d3f2a1229f387d3c81909990d8945513e347b0eab049f7de3c6f98c193");
  }
  progress="Loading model";
  tokenizer=HuggingFaceTokenizer.newInstance(tok,Map.of("truncation","false","padding","false"));
  adaptive=new AdaptiveBatch(home.resolve("adaptive-batch.json"));
  long pad=-1;
  for(var item:Main.JSON.readTree(tok.toFile()).path("added_tokens"))if(Set.of("<pad>","[PAD]").contains(item.path("content").asText())){pad=item.path("id").asLong(-1);break;}
  padId=pad;if(padId<0)adaptive.disable("missing_pad_token");
  try(OrtSession.SessionOptions options=new OrtSession.SessionOptions()){
   options.setIntraOpNumThreads(this.intraOpThreads);
   options.setInterOpNumThreads(1);session=env.createSession(model.toString(),options);
  }
  progress="Model ready";
 }

 static int defaultThreads(){return Math.max(1,Math.min(4,Runtime.getRuntime().availableProcessors()/2));}
 int intraOpThreads(){return intraOpThreads;}

 private static Path cachedModelFile(String local,String hash)throws Exception{
  String prop=System.getProperty(MODEL_CACHE_PROPERTY);
  if(prop==null||prop.isBlank())return null;
  Path base=Path.of(prop.trim());
  Path candidate=base.resolve("e5-small-"+REV).resolve(local);
  if(!Files.isRegularFile(candidate))candidate=base.resolve(local);
  if(Files.isRegularFile(candidate)&&Filesafe.sha(candidate).equals(hash))return candidate;
  return null;
 }

 private static Path download(Path dir,String local,String remote,String hash)throws Exception{
  Path dest=dir.resolve(local);
  if(Files.exists(dest)){if(!Filesafe.sha(dest).equals(hash))throw new IllegalStateException("Model checksum mismatch: "+local);return dest;}
  Path tmp=Files.createTempFile(dir,"download-",".tmp");
  try{
   System.err.println("Downloading model component "+local);
   var client=HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(java.time.Duration.ofSeconds(20)).build();
   String what=local.startsWith("tokenizer")?"tokenizer":"model";progress="Downloading "+what;
   var r=client.send(HttpRequest.newBuilder(URI.create("https://huggingface.co/Xenova/multilingual-e5-small/resolve/"+REV+"/"+remote)).timeout(java.time.Duration.ofMinutes(15)).GET().build(),HttpResponse.BodyHandlers.ofInputStream());
   long total=r.headers().firstValueAsLong("Content-Length").orElse(-1),done=0;
   try(var in=r.body();var out=Files.newOutputStream(tmp,StandardOpenOption.WRITE,StandardOpenOption.TRUNCATE_EXISTING)){
    if(r.statusCode()!=200)throw new IllegalStateException("Model download failed: HTTP "+r.statusCode());
    byte[] buf=new byte[1<<16];int n;long mib=1L<<20;
    while((n=in.read(buf))!=-1){out.write(buf,0,n);done+=n;progress="Downloading "+what+" "+(total>0?(done*100/total)+"%":(done/mib)+" MB");}
   }
   if(!Filesafe.sha(tmp).equals(hash))throw new IllegalStateException("Model checksum failed: "+local);
   Files.move(tmp,dest,StandardCopyOption.ATOMIC_MOVE);return dest;
  }finally{Files.deleteIfExists(tmp);}
 }

 private record Encoded(int position,long[] ids,long[] mask){}
 private Encoded encode(String input,int position){
  synchronized(tokenizerLock){
   if(closed)throw new CancellationException();
   Encoding e=tokenizer.encode(input);
   return new Encoded(position,e.getIds(),e.getAttentionMask());
  }
 }
 int tokens(String input){return tokens(input,false);}
 int queryTokens(String input){return tokens(input,true);}
 private int tokens(String input,boolean priority){
  long waiting=PerfLog.now();
  synchronized(tokenizerLock){
   if(closed)throw new CancellationException();
   try(var span=PerfLog.lockSpan("onnx.tokenizer",waiting)){
    int n=tokenizer.encode(input).getIds().length;
    span.count(n);
    return n;
   }
  }
 }
 private static void check(Encoded e){if(e.ids.length<1||e.ids.length>512||e.mask.length!=e.ids.length)throw new IllegalArgumentException("Input exceeds 512 embedding tokens or has invalid mask");}
 static long[][] padded(List<long[]> rows,int width,long value){
  long[][] out=new long[rows.size()][width];
  for(int i=0;i<out.length;i++){Arrays.fill(out[i],value);System.arraycopy(rows.get(i),0,out[i],0,rows.get(i).length);}
  return out;
 }
 static int bandCeiling(int length){return length<=64?64:length<=128?128:length<=256?256:512;}
 static int maxBatchLength(int minLength){
  int clamped=Math.max(1,minLength);
  return Math.min(bandCeiling(clamped),Math.max(clamped+8,clamped+clamped/2));
 }

 private List<float[]> infer(List<Encoded> batch)throws Exception{
  int width=0;for(Encoded e:batch){check(e);width=Math.max(width,e.ids.length);}
  if(batch.size()>AdaptiveBatch.MAX_ITEMS||batch.size()*width>AdaptiveBatch.MAX_PADDED_TOKENS)throw new IllegalArgumentException("Embedding batch exceeds safety limit");
  long[][] ids=padded(batch.stream().map(Encoded::ids).toList(),width,padId<0?0:padId);
  long[][] masks=padded(batch.stream().map(Encoded::mask).toList(),width,0);
  Map<String,OnnxTensor> inputs=new HashMap<>();
  try{
   for(String n:session.getInputNames()){
    long[][] data=switch(n){case "input_ids"->ids;case "attention_mask"->masks;case "token_type_ids"->new long[batch.size()][width];default->throw new IllegalStateException("Unexpected model input");};
    inputs.put(n,OnnxTensor.createTensor(env,data));
   }
   try(var inference=PerfLog.span("onnx.inference");OrtSession.Result r=session.run(inputs)){
    inference.count((long)batch.size()*width);
    Object v=r.get(0).getValue();
    if(!(v instanceof float[][][] hidden)||hidden.length!=batch.size())throw new IllegalStateException("Unexpected model output");
    List<float[]> result=new ArrayList<>(batch.size());
    for(int row=0;row<batch.size();row++){
     if(hidden[row].length!=width||hidden[row][0].length!=DIM)throw new IllegalStateException("Unexpected model output shape");
     result.add(pool(hidden[row],masks[row]));
    }
    return result;
   }
  }finally{
   for(OnnxTensor t:inputs.values()){
    try{t.close();}catch(Exception ignored){}
   }
  }
 }

 static float[] pool(float[][] hidden,long[] mask){
  float[] out=new float[DIM];int count=0;
  for(int i=0;i<mask.length;i++)if(mask[i]!=0){count++;for(int j=0;j<DIM;j++)out[j]+=hidden[i][j];}
  double norm=0;for(int j=0;j<DIM;j++){out[j]/=Math.max(1,count);norm+=out[j]*out[j];}
  if(!Double.isFinite(norm)||norm==0)throw new IllegalStateException("Invalid embedding");
  float scale=(float)Math.sqrt(norm);for(int j=0;j<DIM;j++)out[j]/=scale;return out;
 }

 static Comparison compare(float[] expected,float[] actual){
  if(expected==null||actual==null||expected.length!=actual.length)return new Comparison(Double.NaN,Double.NaN,Double.NaN,false);
  double dot=0,aa=0,bb=0,max=0,sq=0;
  for(int i=0;i<expected.length;i++){
   double a=expected[i],b=actual[i];
   if(!Double.isFinite(a)||!Double.isFinite(b))return new Comparison(Double.NaN,Double.NaN,Double.NaN,false);
   dot+=a*b;aa+=a*a;bb+=b*b;
   double diff=Math.abs(a-b);
   max=Math.max(max,diff);
   sq+=diff*diff;
  }
  double cos=(aa>0&&bb>0)?dot/Math.sqrt(aa*bb):Double.NaN;
  double rmse=Math.sqrt(sq/Math.max(1,expected.length));
  boolean ok=Double.isFinite(cos)&&cos>=.995&&max<=.04;
  return new Comparison(cos,max,rmse,ok);
 }
 static boolean compatible(float[] expected,float[] actual){return compare(expected,actual).compatible();}

 /** Package-private helper for real-ONNX batch verification tests. */
 List<float[]> inferUncheckedBatch(List<String> texts)throws Exception{
  List<Encoded> enc=new ArrayList<>(texts.size());
  for(int i=0;i<texts.size();i++){Encoded x=encode(texts.get(i),i);check(x);enc.add(x);}
  return infer(enc);
 }

 float[] embed(String input)throws Exception{
  Encoded encoded=encode(input,0);
  long waiting=PerfLog.now();gate.enter(true);
  try(var span=PerfLog.lockSpan("onnx.embed",waiting)){
   adaptive.foregroundWait(PerfLog.elapsed(waiting));
   span.count(encoded.ids.length);return infer(List.of(encoded)).getFirst();
  }finally{gate.leave();}
 }

 private record BatchRun(List<float[]> vectors,long elapsed,boolean split){}
 private BatchRun backgroundInference(List<Encoded> batch)throws Exception{
  long waiting=PerfLog.now();gate.enter(false);
  try(var span=PerfLog.lockSpan("onnx.background.batch",waiting)){
   span.count(batch.size());
   long began=PerfLog.now();
   List<float[]> result=infer(batch);long elapsed=PerfLog.elapsed(began);
   return new BatchRun(result,elapsed,false);
  }finally{gate.leave();}
 }

 private BatchRun backgroundRun(List<Encoded> batch,java.util.function.BooleanSupplier cancelled)throws Exception{
  BatchRun run=backgroundInference(batch);
  int min=batch.stream().mapToInt(x->x.ids.length).min().orElse(1);
  int max=batch.stream().mapToInt(x->x.ids.length).max().orElse(1);
  int band=AdaptiveBatch.band(max);
  int key=batch.size()*4+band;
  if(batch.size()>1&&(!validated.contains(key)||batchRuns.incrementAndGet()%128==0)){
   // Re-enter the priority gate separately for each check: a query can run
   // between the batch and any reference inference.
   long valStart=PerfLog.now();
   double minCos=1.0;
   boolean drift=false;
   Comparison worstCmp=null;
   int worstIdx=-1;
   try{
    List<Integer> indices=batch.size()>=4?List.of(0,batch.size()/2,batch.size()-1):List.of(0,batch.size()-1);
    for(int idx:indices){
     if(cancelled.getAsBoolean())throw new CancellationException();
     var ref=backgroundInference(List.of(batch.get(idx))).vectors.getFirst();
     Comparison cmp=compare(ref,run.vectors.get(idx));
     if(Double.isFinite(cmp.cosine))minCos=Math.min(minCos,cmp.cosine);
     else minCos=0.0;
     if(!cmp.compatible){
      drift=true;
      if(worstCmp==null||cmp.maxAbs>worstCmp.maxAbs){worstCmp=cmp;worstIdx=idx;}
     }
    }
   }finally{
    PerfLog.event("onnx.batch.validate",0,PerfLog.elapsed(valStart),Math.round(Math.max(0.0,minCos)*10_000L),
        batch.size(),max,drift?"drift":"ok");
   }
   if(drift){
    throw new BatchDriftException(band,batch.size(),min,max,(long)batch.size()*max,worstIdx,worstCmp);
   }
   validated.add(key);
  }
  long tokens=batch.stream().mapToLong(x->x.ids.length).sum();
  PerfLog.event("onnx.batch.throughput",0,run.elapsed,tokens,batch.size(),max,"ok");
  return run;
 }

 private BatchRun runWithFallback(List<Encoded> batch,int depth,java.util.function.BooleanSupplier cancelled)throws Exception{
  try{
   BatchRun run=backgroundRun(batch,cancelled);
   if(batch.size()>1)consecutiveRuntimeFailures.set(0);
   return run;
  }catch(CancellationException cancelledWork){
   throw cancelledWork;
  }catch(BatchDriftException drift){
   adaptive.driftBackoff(drift.band,batch.size());
   PerfLog.event("onnx.batch.fallback",0,0,batch.size(),drift.band,drift.maxLen,"drift_split");
   logBatchDiagnostic("validate",drift.band,drift.batchSize,drift.minLen,drift.maxLen,drift.paddedTokens,drift.comparison,drift);
   return splitAndRecover(batch,depth,cancelled);
  }catch(Exception failure){
   if(batch.size()==1)throw failure;
   int min=batch.stream().mapToInt(x->x.ids.length).min().orElse(1);
   int max=batch.stream().mapToInt(x->x.ids.length).max().orElse(1);
   int band=AdaptiveBatch.band(max);
   PerfLog.event("onnx.batch.fallback",0,0,batch.size(),band,max,failure.getClass().getSimpleName());
   logBatchDiagnostic("infer",band,batch.size(),min,max,(long)batch.size()*max,null,failure);
   if(closed||consecutiveRuntimeFailures.incrementAndGet()>=3){
    adaptive.disable("runtime_failures:"+failure.getClass().getSimpleName());
    PerfLog.event("onnx.batch.fallback",0,0,batch.size(),band,max,"global_disable");
   }
   return splitAndRecover(batch,depth,cancelled);
  }
 }

 private BatchRun splitAndRecover(List<Encoded> batch,int depth,java.util.function.BooleanSupplier cancelled)throws Exception{
  if(batch.size()<=1)return backgroundRun(batch,cancelled);
  if(depth>=6){
   List<float[]> singles=new ArrayList<>(batch.size());long elapsed=0;
   for(Encoded x:batch){
    if(cancelled.getAsBoolean())throw new CancellationException();
    var single=backgroundRun(List.of(x),cancelled);
    singles.add(single.vectors.getFirst());elapsed+=single.elapsed;
   }
   return new BatchRun(singles,elapsed,true);
  }
  int mid=batch.size()/2;
  BatchRun left=runWithFallback(batch.subList(0,mid),depth+1,cancelled);
  BatchRun right=runWithFallback(batch.subList(mid,batch.size()),depth+1,cancelled);
  List<float[]> combined=new ArrayList<>(batch.size());
  combined.addAll(left.vectors);combined.addAll(right.vectors);
  return new BatchRun(combined,left.elapsed+right.elapsed,true);
 }

 private void logBatchDiagnostic(String stage,int band,int batchSize,int minLen,int maxLen,long paddedTokens,Comparison cmp,Throwable failure){
  String key=stage+":"+band+":"+(failure==null?"drift":failure.getClass().getSimpleName());
  long now=System.currentTimeMillis();
  Long prev=diagLogAt.get(key);
  if(prev!=null&&now-prev<10_000L)return;
  if(diagLogAt.size()>128)diagLogAt.clear();
  diagLogAt.put(key,now);
  StringBuilder sb=new StringBuilder();
  sb.append("Embedding batch fallback [stage=").append(stage)
    .append(", band=").append(band)
    .append(", shape=[").append(batchSize).append(",").append(maxLen).append("]")
    .append(", len=").append(minLen).append("..").append(maxLen)
    .append(", paddedTokens=").append(paddedTokens);
  String target=PerfLog.currentTarget();
  if(!target.isEmpty())sb.append(", target=").append(target);
  if(cmp!=null){
   sb.append(String.format(Locale.ROOT,", cos=%.5f, maxAbs=%.5f, rmse=%.5f",cmp.cosine,cmp.maxAbs,cmp.rmse));
  }
  if(failure!=null){
   sb.append(", cause=");
   Throwable c=failure;
   for(int d=0;c!=null&&d<3;d++,c=c.getCause()){
    if(d>0)sb.append(" <- ");
    sb.append(c.getClass().getSimpleName());
   }
  }
  sb.append("]");
  System.err.println(sb.toString());
 }

 /** Caller supplies a bounded window of real cache misses. Length-sort only within it;
  * restore original order. No waiting to fill a batch, no synthetic workloads. */
 List<float[]> embedBackground(List<String> texts,java.util.function.BooleanSupplier cancelled)throws Exception{
  if(texts.size()>AdaptiveBatch.MAX_ITEMS)throw new IllegalArgumentException("Embedding window too large");
  List<Encoded> enc=new ArrayList<>(texts.size());
  try(var span=PerfLog.span("onnx.background.tokenize")){
   long totalTokens=0;
   for(int i=0;i<texts.size();i++){
    if(cancelled.getAsBoolean())throw new CancellationException();
    Encoded x=encode(texts.get(i),i);check(x);totalTokens+=x.ids.length;enc.add(x);
   }
   span.count(totalTokens);
  }
  enc.sort(Comparator.comparingInt(x->x.ids.length));
  float[][] result=new float[texts.size()][];
  for(int i=0;i<enc.size();){
   if(cancelled.getAsBoolean())throw new CancellationException();
   // Keep similar lengths together with bounded padding ratio; cap total padded tokens regardless of tuning.
   int length=enc.get(i).ids.length,selected=adaptive.select(length),ceiling=maxBatchLength(length);
   int end=i+1;
   while(end<enc.size()&&end-i<selected&&
         enc.get(end).ids.length<=ceiling&&
         (end-i+1)*enc.get(end).ids.length<=AdaptiveBatch.MAX_PADDED_TOKENS)end++;
   List<Encoded> batch=enc.subList(i,end);
   int max=batch.getLast().ids.length;
   long tokens=batch.stream().mapToLong(x->x.ids.length).sum();
   var run=runWithFallback(batch,0,cancelled);
   // Compare actual inference/pooling time, not queue delays, validation or split fallbacks.
   // Foreground wait is independently fed back into the controller.
   if(!run.split)adaptive.observe(max,selected,batch.size(),tokens,run.elapsed);
   for(int j=0;j<batch.size();j++)result[batch.get(j).position]=run.vectors.get(j);
   i=end;
  }
  return Arrays.asList(result);
 }

 int waitingForeground(){return gate.waitingForeground();}
 boolean underResourcePressure(){return adaptive.isUnderPressure();}
 Map<String,Object> adaptiveStatus(){return adaptive.status();}
 void storagePressure(){adaptive.storagePressure();}
 public void close()throws Exception{closed=true;adaptive.save();try{session.close();}finally{synchronized(tokenizerLock){tokenizer.close();}}}
}
