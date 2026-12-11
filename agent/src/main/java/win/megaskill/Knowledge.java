package win.megaskill;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.*;
import org.apache.lucene.index.*;
import org.apache.lucene.search.*;
import org.apache.lucene.store.*;
import org.apache.lucene.queryparser.classic.QueryParser;
import org.apache.tika.Tika;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.*;
import java.io.*;
import java.util.stream.*;
import com.fasterxml.jackson.databind.JsonNode;

final class Knowledge implements AutoCloseable {
 static final int MAX_TEXT=8_000_000;
 private static final Set<String> TEXT=Set.of("md","txt","json","csv","yaml","yml","xml","html","htm","rst","log","java","py","js","ts","c","cpp","h","sql");
 private static final Set<String> BINARY=Set.of("pdf","docx","doc","pptx","xlsx","odt","rtf","epub");
 final Path root;final Embedder embeddings;
 final StandardAnalyzer analyzer=new StandardAnalyzer();
 final Directory directory;final IndexWriter writer;final SearcherManager manager;
 final ScheduledExecutorService worker=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"megaskill-index");t.setPriority(Thread.MIN_PRIORITY);return t;});
 final Object mutations=new Object();
 private final java.util.concurrent.atomic.AtomicBoolean queued=new java.util.concurrent.atomic.AtomicBoolean();
 private volatile boolean scanning;
 private volatile long lastScan;
 private volatile int errors;
 private volatile String lastError="";
 Knowledge(Path root,Path home)throws Exception{
  Files.createDirectories(root);this.root=root.toRealPath();
  embeddings=new Embedder(home);
  Path ix=home.resolve("indexes").resolve(Filesafe.sha(this.root.toString()+"|"+Embedder.REV+"|chunk-v1"));Files.createDirectories(ix);
  directory=FSDirectory.open(ix);writer=new IndexWriter(directory,new IndexWriterConfig(analyzer).setRAMBufferSizeMB(64));
  manager=new SearcherManager(writer,new SearcherFactory());
  worker.scheduleWithFixedDelay(this::scanSafely,0,30,TimeUnit.SECONDS);
 }
 private static String ext(Path p){String n=p.getFileName().toString();int i=n.lastIndexOf('.');return i<0?"":n.substring(i+1).toLowerCase(Locale.ROOT);}
 private boolean accepted(Path p){return TEXT.contains(ext(p))||BINARY.contains(ext(p));}
 private String relative(Path p){return root.relativize(p).toString().replace(File.separatorChar,'/');}
 private Path skillRoot(String s)throws IOException{return Filesafe.resolve(root,Filesafe.skill(s));}
 private Path doc(String s,String p)throws IOException{return Filesafe.resolve(root,Filesafe.skill(s)+"/"+p);}
 private boolean visible(Path p){try{return Filesafe.resolve(root,relative(p)).equals(p)&&Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS);}catch(Exception e){return false;}}
 private String extract(Path p)throws Exception{
  if(Files.size(p)>128L*1024*1024)throw new IllegalArgumentException("Individual document exceeds 128 MiB safety limit; split it");
  if(TEXT.contains(ext(p))&& !Set.of("html","htm").contains(ext(p))){
   if(Files.size(p)>MAX_TEXT*4L)throw new IllegalArgumentException("Document too large; split it");
   String t=Files.readString(p);if(t.length()>=MAX_TEXT)throw new IllegalArgumentException("Extracted text too large; split document");return t;
  }
  if(!accepted(p))throw new IllegalArgumentException("Unsupported file type");
  Tika tika=new Tika();tika.setMaxStringLength(MAX_TEXT);String t=tika.parseToString(p);
  if(t.length()>=MAX_TEXT)throw new IllegalArgumentException("Extracted text too large; split document");return t;
 }
 void requestScan(){if(queued.compareAndSet(false,true))worker.execute(()->{queued.set(false);scanSafely();});}
 private void scanSafely(){scanning=true;errors=0;lastError="";
  try{scan();lastScan=System.currentTimeMillis();}catch(Exception e){error("Scan failed: "+e.getClass().getSimpleName());}
  finally{scanning=false;}
 }
 private void error(String msg){errors++;lastError=msg;System.err.println(msg);}
 private void scan()throws Exception{
  // Hash every accepted source: external editors may preserve file size and timestamp.
  try(var paths=Files.walk(root)){
   var it=paths.iterator();while(it.hasNext()){
    Path p=it.next();if(root.relativize(p).getNameCount()<2||!accepted(p)||!visible(p))continue;
    String id=relative(p),s=id.substring(0,id.indexOf('/'));
    try{Filesafe.skill(s);if(!Files.isRegularFile(skillRoot(s).resolve("SKILL.md"),LinkOption.NOFOLLOW_LINKS))continue;index(p,id,s);}catch(Exception e){error("Index error: "+id+" ("+e.getClass().getSimpleName()+")");}
   }
  }
  // Paginate the source manifest in Lucene rather than holding the entire corpus in RAM.
  IndexSearcher searcher=manager.acquire();
  try{
   ScoreDoc after=null;Query q=new TermQuery(new Term("kind","source"));
   while(true){TopDocs hits=searcher.searchAfter(after,q,256);if(hits.scoreDocs.length==0)break;
    for(ScoreDoc sd:hits.scoreDocs){Document d=searcher.storedFields().document(sd.doc);String id=d.get("source");
     synchronized(mutations){Path p;try{p=Filesafe.resolve(root,id);}catch(Exception e){p=null;}
      if(p==null||!visible(p)||!Files.isRegularFile(skillRoot(d.get("skill")).resolve("SKILL.md"),LinkOption.NOFOLLOW_LINKS))writer.deleteDocuments(new Term("source",id));}
    }after=hits.scoreDocs[hits.scoreDocs.length-1];
   }
  }finally{manager.release(searcher);}
  synchronized(mutations){writer.commit();manager.maybeRefreshBlocking();}
 }
 private String indexedHash(String id)throws IOException{
  IndexSearcher s=manager.acquire();try{
   Query q=new BooleanQuery.Builder().add(new TermQuery(new Term("source",id)),BooleanClause.Occur.FILTER).add(new TermQuery(new Term("kind","source")),BooleanClause.Occur.FILTER).build();
   TopDocs hits=s.search(q,1);return hits.scoreDocs.length==0?null:s.storedFields().document(hits.scoreDocs[0].doc).get("version");
  }finally{manager.release(s);}
 }
 private Document base(String id,String skill,String hash,String kind){
  Document d=new Document();d.add(new StringField("source",id,Field.Store.YES));d.add(new StringField("skill",skill,Field.Store.YES));d.add(new StringField("kind",kind,Field.Store.NO));d.add(new StoredField("version",hash));return d;
 }
 private void index(Path p,String id,String skill)throws Exception{
  String hash=Filesafe.sha(p);if(hash.equals(indexedHash(id)))return;
  String text=extract(p);
  if(!hash.equals(Filesafe.sha(p)))return;
  List<Document> block=new ArrayList<>();block.add(base(id,skill,hash,"source"));
  int pos=0;
  while(pos<text.length()){
   int end=Math.min(text.length(),pos+1400);if(end<text.length()&&Character.isHighSurrogate(text.charAt(end-1)))end--;
   while(embeddings.tokens("passage: "+text.substring(pos,end))>512){end=pos+(end-pos)*3/4;if(end<=pos)throw new IllegalStateException("Token split failed");if(Character.isHighSurrogate(text.charAt(end-1)))end--;}
   String chunk=text.substring(pos,end);
   if(!chunk.isBlank()){
    Document d=base(id,skill,hash,"chunk");d.add(new TextField("text",chunk,Field.Store.YES));d.add(new StoredField("offset",pos));d.add(new KnnFloatVectorField("vector",embeddings.embed("passage: "+chunk),VectorSimilarityFunction.DOT_PRODUCT));block.add(d);
   }
   if(end==text.length())break;pos=Math.max(pos+1,end-Math.min(180,(end-pos)/4));if(Character.isLowSurrogate(text.charAt(pos)))pos++;
  }
  synchronized(mutations){if(!visible(p)||!hash.equals(Filesafe.sha(p)))return;writer.updateDocuments(new Term("source",id),block);writer.commit();manager.maybeRefreshBlocking();}
 }
 private void invalidate(Path p)throws Exception{writer.deleteDocuments(new Term("source",relative(p)));writer.commit();manager.maybeRefreshBlocking();requestScan();}
 private static String arg(JsonNode a,String k){JsonNode n=a.get(k);if(n==null||!n.isTextual())throw new IllegalArgumentException("Required string: "+k);return n.asText();}
 private static int num(JsonNode a,String k,int fallback,int lo,int hi){JsonNode n=a.get(k);if(n==null)return fallback;if(!n.isIntegralNumber()||!n.canConvertToInt()||n.asInt()<lo||n.asInt()>hi)throw new IllegalArgumentException("Invalid "+k);return n.asInt();}
 private Map<String,Object> page(List<?> all,int offset,int limit){int from=Math.min(offset,all.size()),to=(int)Math.min((long)from+limit,all.size());return Map.of("items",all.subList(from,to),"total",all.size(),"next_offset",to<all.size()?to:-1);}
 private Map<String,Object> read(Path p,int offset,int limit)throws Exception{
  if(!visible(p))throw new IllegalArgumentException("NOT_FOUND");
  String hash=Filesafe.sha(p),text=extract(p);if(!hash.equals(Filesafe.sha(p)))throw new IllegalArgumentException("VERSION_CONFLICT");
  int from=Math.min(offset,text.length()),to=(int)Math.min((long)from+limit,text.length());
  if(to<text.length()&&to>from&&Character.isHighSurrogate(text.charAt(to-1)))to--;
  if(to==from&&from<text.length())to=Math.min(from+2,text.length());
  return Map.of("path",relative(p),"version",hash,"text",text.substring(from,to),"next_offset",to<text.length()?to:-1,"total_chars",text.length());
 }
 Object call(String name,JsonNode a,boolean writable)throws Exception{
  Main.validate(name,a);
  switch(name){
   case "get_status":return Map.of("indexing",scanning,"last_scan_ms",lastScan,"errors",errors,"last_error",lastError,"embedding_model","multilingual-e5-small","remote_write_enabled",writable);
   case "list_skills":{
    List<Map<String,String>> items=new ArrayList<>();try(var paths=Files.list(root)){for(Path p:paths.sorted().toList()){
     try{String s=Filesafe.skill(p.getFileName().toString());Path f=doc(s,"SKILL.md");if(visible(f)){
      String snippet;try(Reader r=Files.newBufferedReader(f)){char[] buf=new char[600];int n=r.read(buf);snippet=n<0?"":new String(buf,0,n);}
      items.add(Map.of("skill",s,"preview",snippet));}}catch(IllegalArgumentException ignored){}
    }}return page(items,num(a,"offset",0,0,Integer.MAX_VALUE),num(a,"limit",50,1,100));
   }
  }
  String s=Filesafe.skill(arg(a,"skill"));Path sr=skillRoot(s);
  if(name.equals("create_skill")){
   if(!writable)throw new IllegalArgumentException("REMOTE_WRITES_DISABLED");
   synchronized(mutations){Path p=doc(s,"SKILL.md");Filesafe.write(p,arg(a,"text"),true,null);invalidate(p);return Map.of("skill",s,"version",Filesafe.sha(p),"index_pending",true);}
  }
  if(!visible(doc(s,"SKILL.md")))throw new IllegalArgumentException("SKILL_NOT_FOUND");
  return switch(name){
   case "get_skill"->read(doc(s,"SKILL.md"),0,24000);
   case "list_documents"->{
    List<String> items;try(var paths=Files.walk(sr)){items=paths.filter(this::visible).map(p->relative(p).substring(s.length()+1)).sorted().toList();}
    yield page(items,num(a,"offset",0,0,Integer.MAX_VALUE),num(a,"limit",50,1,100));
   }
   case "read_document"->read(doc(s,arg(a,"path")),num(a,"offset",0,0,Integer.MAX_VALUE),num(a,"limit",16000,1,24000));
   case "search_knowledge"->search(s,arg(a,"query"),num(a,"top_k",10,1,20));
   case "write_document"->{
    if(!writable)throw new IllegalArgumentException("REMOTE_WRITES_DISABLED");
    synchronized(mutations){
     Path p=doc(s,arg(a,"path"));if(!TEXT.contains(ext(p)))throw new IllegalArgumentException("Only UTF-8 text file writes are supported; copy binaries locally");
     String mode=arg(a,"mode"),text=arg(a,"text"),expected=a.path("expected_version").asText(null);
     if(mode.equals("append")){Filesafe.version(p,expected);text=extract(p)+text;}
     if(text.length()>=MAX_TEXT)throw new IllegalArgumentException("Document too large");
     Filesafe.write(p,text,mode.equals("create"),expected);invalidate(p);yield Map.of("path",relative(p),"version",Filesafe.sha(p),"index_pending",true);
    }
   }
   case "delete_document"->{
    if(!writable)throw new IllegalArgumentException("REMOTE_WRITES_DISABLED");
    synchronized(mutations){Path p=doc(s,arg(a,"path"));if(p.getFileName().toString().equals("SKILL.md"))throw new IllegalArgumentException("Delete entire skills locally");
     Filesafe.version(p,arg(a,"expected_version"));Files.delete(p);invalidate(p);yield Map.of("deleted",relative(p),"index_pending",true);}
   }
   default->throw new IllegalArgumentException("Unknown tool");
  };
 }
 private Object search(String skill,String text,int k)throws Exception{
  float[] vector=embeddings.embed("query: "+text);
  Query filter=new BooleanQuery.Builder().add(new TermQuery(new Term("skill",skill)),BooleanClause.Occur.FILTER).add(new TermQuery(new Term("kind","chunk")),BooleanClause.Occur.FILTER).build();
  IndexSearcher s=manager.acquire();
  try{
   int n=Math.min(80,k*4);
   TopDocs dense=s.search(new KnnFloatVectorQuery("vector",vector,n,filter),n);
   Query lexical=new BooleanQuery.Builder().add(filter,BooleanClause.Occur.FILTER).add(new QueryParser("text",analyzer).parse(QueryParser.escape(text)),BooleanClause.Occur.MUST).build();
   TopDocs sparse=s.search(lexical,n);
   Map<Integer,Double> rank=new HashMap<>();
   for(TopDocs hits:List.of(dense,sparse)){int i=0;for(ScoreDoc d:hits.scoreDocs)rank.merge(d.doc,1.0/(60+ ++i),Double::sum);}
   List<Map<String,Object>> results=new ArrayList<>();
   for(var hit:rank.entrySet().stream().sorted(Map.Entry.<Integer,Double>comparingByValue().reversed()).limit(k).toList()){
    Document d=s.storedFields().document(hit.getKey());
    results.add(Map.of("path",d.get("source"),"version",d.get("version"),"offset",d.getField("offset").numericValue(),"text",d.get("text"),"rrf_score",hit.getValue()));
   }
   return Map.of("skill",skill,"results",results,"indexing",scanning,"index_errors",errors);
  }finally{manager.release(s);}
 }
 public void close()throws Exception{worker.shutdownNow();if(!worker.awaitTermination(30,TimeUnit.SECONDS))return;manager.close();writer.close();directory.close();analyzer.close();embeddings.close();}
}
