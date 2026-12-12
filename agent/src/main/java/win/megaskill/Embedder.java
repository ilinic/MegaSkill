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
 Embedder(Path home)throws Exception{
  Path dir=home.resolve("models/e5-small-"+REV);Files.createDirectories(dir);
  Path tok=download(dir,"tokenizer.json","tokenizer.json","0b44a9d7b51c3c62626640cda0e2c2f70fdacdc25bbbd68038369d14ebdf4c39");
  Path model=download(dir,"model.onnx","onnx/model_quantized.onnx","f80102d3f2a1229f387d3c81909990d8945513e347b0eab049f7de3c6f98c193");
  progress="Loading model";
  tokenizer=HuggingFaceTokenizer.newInstance(tok,Map.of("truncation","false","padding","false"));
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
 int tokens(String input){long waiting=PerfLog.now();synchronized(this){try(var span=PerfLog.lockSpan("onnx.tokenizer",waiting)){int n=tokenizer.encode(input).getIds().length;span.count(n);return n;}}}
 float[] embed(String input)throws Exception{long waiting=PerfLog.now();synchronized(this){try(var span=PerfLog.lockSpan("onnx.embed",waiting)){
  Encoding e=tokenizer.encode(input);long[] ids=e.getIds(),mask=e.getAttentionMask();
  span.count(ids.length);
  if(ids.length>512)throw new IllegalArgumentException("Input exceeds 512 embedding tokens");
  Map<String,OnnxTensor> inputs=new HashMap<>();
  try{
   for(String n:session.getInputNames()){
    long[] data=switch(n){case "input_ids"->ids;case "attention_mask"->mask;case "token_type_ids"->new long[ids.length];default->throw new IllegalStateException("Unexpected model input");};
    inputs.put(n,OnnxTensor.createTensor(env,new long[][]{data}));
   }
   try(var inference=PerfLog.span("onnx.inference");OrtSession.Result r=session.run(inputs)){inference.count(ids.length);
    Object v=r.get(0).getValue();
    if(!(v instanceof float[][][] hidden)||hidden[0].length!=ids.length||hidden[0][0].length!=DIM)throw new IllegalStateException("Unexpected model output");
    float[] out=new float[DIM];int count=0;
    for(int i=0;i<ids.length;i++)if(mask[i]!=0){count++;for(int j=0;j<DIM;j++)out[j]+=hidden[0][i][j];}
    double norm=0;for(int j=0;j<DIM;j++){out[j]/=Math.max(1,count);norm+=out[j]*out[j];}
    if(!Double.isFinite(norm)||norm==0)throw new IllegalStateException("Invalid embedding");
    float scale=(float)Math.sqrt(norm);for(int j=0;j<DIM;j++)out[j]/=scale;return out;
   }
  }finally{for(OnnxTensor t:inputs.values())t.close();}
 }}}
 public void close()throws Exception{session.close();tokenizer.close();}
}
