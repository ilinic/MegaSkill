package win.megaskill;
import ai.onnxruntime.*;
import ai.djl.huggingface.tokenizers.*;
import java.nio.file.*;
import java.net.*;
import java.net.http.*;
import java.util.*;
final class Embedder implements AutoCloseable {
 static final String REV="761b726dd34fb83930e26aab4e9ac3899aa1fa78";
 static final int DIM=384;
 // Human-readable model state for the tray before Knowledge is ready (first start downloads ~135 MB).
 private static volatile String progress="Loading model";
 static String progress(){return progress;}
 private final OrtEnvironment env=OrtEnvironment.getEnvironment();
 private final OrtSession session;
 private final HuggingFaceTokenizer tokenizer;
 private final InferenceGate gate=new InferenceGate();
 private final AdaptiveBatch adaptive;
 private final long padId;
 private final Set<Integer> validated=java.util.concurrent.ConcurrentHashMap.newKeySet();
 private final java.util.concurrent.atomic.AtomicLong batchRuns=new java.util.concurrent.atomic.AtomicLong();
 Embedder(Path home)throws Exception{
  Path dir=home.resolve("models/e5-small-"+REV);Files.createDirectories(dir);
  Path tok=download(dir,"tokenizer.json","tokenizer.json","0b44a9d7b51c3c62626640cda0e2c2f70fdacdc25bbbd68038369d14ebdf4c39");
  Path model=download(dir,"model.onnx","onnx/model_quantized.onnx","f80102d3f2a1229f387d3c81909990d8945513e347b0eab049f7de3c6f98c193");
  progress="Loading model";
  tokenizer=HuggingFaceTokenizer.newInstance(tok,Map.of("truncation","false","padding","false"));
  adaptive=new AdaptiveBatch(home.resolve("adaptive-batch.json"));
  long pad=-1;
  for(var item:Main.JSON.readTree(tok.toFile()).path("added_tokens"))if(Set.of("<pad>","[PAD]").contains(item.path("content").asText())){pad=item.path("id").asLong(-1);break;}
  padId=pad;if(padId<0)adaptive.disable();
  try(OrtSession.SessionOptions options=new OrtSession.SessionOptions()){
   options.setIntraOpNumThreads(Math.max(1,Math.min(4,Runtime.getRuntime().availableProcessors()/2)));
   options.setInterOpNumThreads(1);session=env.createSession(model.toString(),options);
  }
  progress="Model ready";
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
  Encoding e=tokenizer.encode(input);return new Encoded(position,e.getIds(),e.getAttentionMask());
 }
 int tokens(String input){return tokens(input,false);}
 int queryTokens(String input){return tokens(input,true);}
 private int tokens(String input,boolean priority){
  long waiting=PerfLog.now();gate.enter(priority);
  try(var span=PerfLog.lockSpan("onnx.tokenizer",waiting)){
   if(priority)adaptive.foregroundWait(PerfLog.elapsed(waiting));
   int n=tokenizer.encode(input).getIds().length;span.count(n);return n;
  }finally{gate.leave();}
 }
 private static void check(Encoded e){if(e.ids.length<1||e.ids.length>512||e.mask.length!=e.ids.length)throw new IllegalArgumentException("Input exceeds 512 embedding tokens or has invalid mask");}
 static long[][] padded(List<long[]> rows,int width,long value){
  long[][] out=new long[rows.size()][width];
  for(int i=0;i<out.length;i++){Arrays.fill(out[i],value);System.arraycopy(rows.get(i),0,out[i],0,rows.get(i).length);}
  return out;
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
  }finally{for(OnnxTensor t:inputs.values())t.close();}
 }
 static float[] pool(float[][] hidden,long[] mask){
  float[] out=new float[DIM];int count=0;
  for(int i=0;i<mask.length;i++)if(mask[i]!=0){count++;for(int j=0;j<DIM;j++)out[j]+=hidden[i][j];}
  double norm=0;for(int j=0;j<DIM;j++){out[j]/=Math.max(1,count);norm+=out[j]*out[j];}
  if(!Double.isFinite(norm)||norm==0)throw new IllegalStateException("Invalid embedding");
  float scale=(float)Math.sqrt(norm);for(int j=0;j<DIM;j++)out[j]/=scale;return out;
 }
 static boolean compatible(float[] expected,float[] actual){
  double dot=0,aa=0,bb=0,max=0;
  for(int i=0;i<expected.length;i++){double a=expected[i],b=actual[i];dot+=a*b;aa+=a*a;bb+=b*b;max=Math.max(max,Math.abs(a-b));}
  return aa>0&&bb>0&&dot/Math.sqrt(aa*bb)>=.995&&max<=.04;
 }
 float[] embed(String input)throws Exception{
  long waiting=PerfLog.now();gate.enter(true);
  try(var span=PerfLog.lockSpan("onnx.embed",waiting)){
   adaptive.foregroundWait(PerfLog.elapsed(waiting));
   Encoded encoded=encode(input,0);span.count(encoded.ids.length);return infer(List.of(encoded)).getFirst();
  }finally{gate.leave();}
 }
 private record BatchRun(List<float[]> vectors,long elapsed){}
 private BatchRun backgroundInference(List<Encoded> batch)throws Exception{
  long waiting=PerfLog.now();gate.enter(false);
  try(var span=PerfLog.lockSpan("onnx.background.batch",waiting)){
   span.count(batch.size());
   long began=PerfLog.now();
   List<float[]> result=infer(batch);long elapsed=PerfLog.elapsed(began);
   return new BatchRun(result,elapsed);
  }finally{gate.leave();}
 }
 private BatchRun backgroundRun(List<Encoded> batch,java.util.function.BooleanSupplier cancelled)throws Exception{
  BatchRun run=backgroundInference(batch);
  int max=batch.stream().mapToInt(x->x.ids.length).max().orElse(1);
  int band=max<=64?0:max<=128?1:max<=256?2:3;
  int key=batch.size()*4+band;
  if(batch.size()>1&&(!validated.contains(key)||batchRuns.incrementAndGet()%128==0)){
   // Re-enter the priority gate separately for each check: a query can run
   // between the batch and either reference inference.
   try(var validation=PerfLog.span("onnx.batch.validate")){
    if(cancelled.getAsBoolean())throw new java.util.concurrent.CancellationException();
    var first=backgroundInference(List.of(batch.getFirst())).vectors.getFirst();
    if(cancelled.getAsBoolean())throw new java.util.concurrent.CancellationException();
    var last=backgroundInference(List.of(batch.getLast())).vectors.getFirst();
    if(!compatible(first,run.vectors.getFirst())||!compatible(last,run.vectors.getLast()))
     throw new IllegalStateException("Batch embedding drift");
    validated.add(key);
   }
  }
  long tokens=batch.stream().mapToLong(x->x.ids.length).sum();
  PerfLog.event("onnx.batch.throughput",0,run.elapsed,tokens,batch.size(),max,"ok");
  return run;
 }
 /** Caller supplies a bounded window of real cache misses. Length-sort only within it;
  * restore original order. No waiting to fill a batch, no synthetic workloads. */
 List<float[]> embedBackground(List<String> texts,java.util.function.BooleanSupplier cancelled)throws Exception{
  if(texts.size()>AdaptiveBatch.MAX_ITEMS)throw new IllegalArgumentException("Embedding window too large");
  List<Encoded> enc=new ArrayList<>(texts.size());
  for(int i=0;i<texts.size();i++){
   if(cancelled.getAsBoolean())throw new java.util.concurrent.CancellationException();
   long wait=PerfLog.now();gate.enter(false);
   try(var span=PerfLog.lockSpan("onnx.background.tokenize",wait)){Encoded x=encode(texts.get(i),i);check(x);span.count(x.ids.length);enc.add(x);}
   finally{gate.leave();}
  }
  enc.sort(Comparator.comparingInt(x->x.ids.length));
  float[][] result=new float[texts.size()][];
  for(int i=0;i<enc.size();){
   if(cancelled.getAsBoolean())throw new java.util.concurrent.CancellationException();
   // Keep similar lengths together; cap total padded tokens regardless of tuning.
   int length=enc.get(i).ids.length,selected=adaptive.select(length);
   int end=i+1;
   while(end<enc.size()&&end-i<selected&&
         enc.get(end).ids.length<=Math.max(64,Integer.highestOneBit(length-1)*2)&&
         (end-i+1)*enc.get(end).ids.length<=AdaptiveBatch.MAX_PADDED_TOKENS)end++;
   List<Encoded> batch=enc.subList(i,end);
   int max=batch.getLast().ids.length;
   long tokens=batch.stream().mapToLong(x->x.ids.length).sum();
   List<float[]> vectors;long elapsed;
   try{
    var run=backgroundRun(batch,cancelled);vectors=run.vectors;elapsed=run.elapsed;
   }catch(java.util.concurrent.CancellationException cancelledWork){throw cancelledWork;}
   catch(Exception failure){
    if(batch.size()==1)throw failure;
    adaptive.disable();
    PerfLog.event("onnx.batch.fallback",0,0,batch.size(),0,0,failure.getClass().getSimpleName());
    System.err.println("Embedding batching disabled; falling back to individual inference ("+failure.getClass().getSimpleName()+")");
    vectors=new ArrayList<>(batch.size());elapsed=0;
    for(Encoded x:batch){if(cancelled.getAsBoolean())throw new java.util.concurrent.CancellationException();var single=backgroundRun(List.of(x),cancelled);vectors.add(single.vectors.getFirst());elapsed+=single.elapsed;}
   }
   // Compare actual inference/pooling time, not queue delays or one-off validation.
   // Foreground wait is independently fed back into the controller.
   adaptive.observe(max,selected,batch.size(),tokens,elapsed);
   for(int j=0;j<batch.size();j++)result[batch.get(j).position]=vectors.get(j);
   i=end;
  }
  return Arrays.asList(result);
 }
 Map<String,Object> adaptiveStatus(){return adaptive.status();}
 void storagePressure(){adaptive.storagePressure();}
 public void close()throws Exception{adaptive.save();session.close();tokenizer.close();}
}
