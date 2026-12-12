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
import org.apache.lucene.analysis.CharArraySet;
import org.apache.lucene.analysis.en.EnglishAnalyzer;
import org.apache.lucene.analysis.ru.RussianAnalyzer;

final class Knowledge implements AutoCloseable {
 static final int MAX_TEXT=8_000_000;
 private static final Set<String> TEXT=Set.of("md","txt","json","csv","yaml","yml","xml","html","htm","rst","log","java","py","js","ts","c","cpp","h","sql");
 private static final Set<String> BINARY=Set.of("pdf","docx","doc","pptx","xlsx","odt","rtf","epub");
 final Path root;final Embedder embeddings;
 final StandardAnalyzer analyzer=new StandardAnalyzer();
 // Query-side only: drop English/Russian function words so BM25 does not reward "the", "of", "как".
 // The index analyzer is unchanged, so existing indexes stay valid.
 final StandardAnalyzer queryAnalyzer=new StandardAnalyzer(stopWords());
 private static CharArraySet stopWords(){CharArraySet s=new CharArraySet(EnglishAnalyzer.ENGLISH_STOP_WORDS_SET,true);s.addAll(RussianAnalyzer.getDefaultStopSet());s.addAll(List.of("how","what","which","who","why","where","when","do","does","did"));return CharArraySet.unmodifiableSet(s);}
 final Directory directory;final IndexWriter writer;final SearcherManager manager;
 final ScheduledExecutorService worker=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"megaskill-index");t.setPriority(Thread.MIN_PRIORITY);return t;});
 final Object mutations=new Object();
 private final java.util.concurrent.atomic.AtomicBoolean queued=new java.util.concurrent.atomic.AtomicBoolean();
 private volatile boolean scanning;
 // Cooperative shutdown: interrupting Lucene I/O closes its channels and can leave the IndexWriter unusable.
 private volatile boolean closing;
 private volatile long lastScan;
 // Fast scans trust unchanged size+mtime; a full SHA-256 reconciliation runs at startup, hourly and on explicit request.
 static final long FULL_SCAN_MS=60*60*1000L;
 static final int COMMIT_EVERY=64;
 // Folder changes are picked up through the OS file watcher (debounced); a slow periodic scan remains as a safety net
 // because watchers can miss events (overflow, network drives, cloud-sync folders).
 static final long DEBOUNCE_MS=1500,FALLBACK_SCAN_MS=10*60*1000L,UNWATCHED_SCAN_MS=30_000L;
 private volatile WatchService watcher;
 private final java.util.concurrent.atomic.AtomicBoolean watchQueued=new java.util.concurrent.atomic.AtomicBoolean();
 private volatile long lastFullScan;
 private volatile boolean fullRequested;
 private volatile int errors;
 private volatile String lastError="";
 Knowledge(Path root,Path home)throws Exception{
  Files.createDirectories(root);this.root=root.toRealPath();
  embeddings=new Embedder(home);
  Path ix=home.resolve("indexes").resolve(Filesafe.sha(this.root.toString()+"|"+Embedder.REV+"|chunk-v1"));Files.createDirectories(ix);
  directory=FSDirectory.open(ix);writer=new IndexWriter(directory,new IndexWriterConfig(analyzer).setRAMBufferSizeMB(64));
  manager=new SearcherManager(writer,new SearcherFactory());
  boolean watching=startWatcher();
  worker.scheduleWithFixedDelay(this::scanSafely,0,watching?FALLBACK_SCAN_MS:UNWATCHED_SCAN_MS,TimeUnit.MILLISECONDS);
 }
 boolean watching(){return watcher!=null;}
 private static final WatchEvent.Kind<?>[] KINDS={StandardWatchEventKinds.ENTRY_CREATE,StandardWatchEventKinds.ENTRY_DELETE,StandardWatchEventKinds.ENTRY_MODIFY};
 private boolean startWatcher(){
  try{
   WatchService ws=root.getFileSystem().newWatchService();boolean tree;
   // Windows watches a whole tree natively; elsewhere register each directory and follow new ones.
   try{root.register(ws,KINDS,com.sun.nio.file.ExtendedWatchEventModifier.FILE_TREE);tree=true;}
   catch(UnsupportedOperationException|IllegalArgumentException e){registerTree(ws,root);tree=false;}
   watcher=ws;boolean recursive=tree;
   Thread t=new Thread(()->watchLoop(ws,recursive),"megaskill-watch");t.setDaemon(true);t.start();
   return true;
  }catch(Exception e){System.err.println("Folder watching unavailable ("+e.getClass().getSimpleName()+"); scanning every 30 s");return false;}
 }
 private static void registerTree(WatchService ws,Path start)throws IOException{
  Files.walkFileTree(start,new SimpleFileVisitor<>(){@Override public FileVisitResult preVisitDirectory(Path d,BasicFileAttributes a)throws IOException{
   if(!d.equals(start)&&d.getFileName().toString().startsWith("."))return FileVisitResult.SKIP_SUBTREE;d.register(ws,KINDS);return FileVisitResult.CONTINUE;}});
 }
 private void watchLoop(WatchService ws,boolean recursive){
  try{
   while(!closing){
    WatchKey key=ws.take();
    for(WatchEvent<?> ev:key.pollEvents()){
     if(!recursive&&ev.kind()==StandardWatchEventKinds.ENTRY_CREATE&&ev.context() instanceof Path name){
      Path p=((Path)key.watchable()).resolve(name);if(Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS))try{registerTree(ws,p);}catch(IOException ignored){}
     }
    }
    key.reset();scanSoon();
   }
  }catch(InterruptedException|ClosedWatchServiceException e){/* shutting down */}
 }
 /** Coalesces bursts of file events into one fast scan shortly after the last change. */
 private void scanSoon(){
  if(closing||!watchQueued.compareAndSet(false,true))return;
  try{worker.schedule(()->{watchQueued.set(false);scanSafely();},DEBOUNCE_MS,TimeUnit.MILLISECONDS);}catch(RejectedExecutionException e){watchQueued.set(false);}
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
   String t;
   try{t=Files.readString(p);}catch(java.nio.charset.CharacterCodingException e){t=tika(p);} // legacy encodings such as Windows-1251: Tika detects the charset
   if(t.startsWith("\uFEFF"))t=t.substring(1);
   if(t.length()>=MAX_TEXT)throw new IllegalArgumentException("Extracted text too large; split document");return t;
  }
  if(!accepted(p))throw new IllegalArgumentException("Unsupported file type");
  String t=tika(p);
  if(t.length()>=MAX_TEXT)throw new IllegalArgumentException("Extracted text too large; split document");return t;
 }
 private static String tika(Path p)throws Exception{Tika tika=new Tika();tika.setMaxStringLength(MAX_TEXT);return tika.parseToString(p);}
 /** Path relative to its skill folder: the same form tools accept as input. */
 private static String inSkill(String source,String skill){return source.startsWith(skill+"/")?source.substring(skill.length()+1):source;}
 void requestScan(){requestScan(false);}
 /** full=true re-hashes every file (exact check for edits that keep size and timestamp). */
 void requestScan(boolean full){if(full)fullRequested=true;if(closing||!queued.compareAndSet(false,true))return;try{worker.execute(()->{queued.set(false);scanSafely();});}catch(RejectedExecutionException e){queued.set(false);}}
 private void scanSafely(){scanning=true;errors=0;lastError="";
  long started=System.currentTimeMillis();boolean full=fullRequested||started-lastFullScan>=FULL_SCAN_MS;fullRequested=false;
  try(var trace=PerfLog.background(full?"index.full":"index.fast","");var span=PerfLog.span("index.scan")){scan(full);if(!closing){lastScan=System.currentTimeMillis();if(full)lastFullScan=started;}span.count(errors);}catch(CancellationException e){/* shutting down */}catch(Exception e){error("Scan failed: "+e.getClass().getSimpleName());}
  finally{scanning=false;}
 }
 private void error(String msg){errors++;lastError=msg;System.err.println(msg);}
 private void scan(boolean full)throws Exception{
  int pending=0;
  try(var paths=Files.walk(root)){
   var it=paths.iterator();while(it.hasNext()){
    if(closing)throw new CancellationException();
    Path p=it.next();if(root.relativize(p).getNameCount()<2||!accepted(p)||!visible(p))continue;
    String id=relative(p),s=id.substring(0,id.indexOf('/'));
    try{Filesafe.skill(s);if(!Files.isRegularFile(skillRoot(s).resolve("SKILL.md"),LinkOption.NOFOLLOW_LINKS))continue;}catch(Exception e){continue;}
    long size,mtime;Document st;
    try{BasicFileAttributes at=Files.readAttributes(p,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);size=at.size();mtime=at.lastModifiedTime().toMillis();st=stat(id);}
    catch(Exception e){error("Index error: "+id+" ("+e.getClass().getSimpleName()+")");continue;}
    boolean same=st!=null&&st.getField("size").numericValue().longValue()==size&&st.getField("mtime").numericValue().longValue()==mtime;
    if(same&&!full){if(st.get("error")!=null)error("Index error: "+id+" ("+st.get("error")+")");continue;}
    try(var trace=PerfLog.file(PerfLog.target(id));var span=PerfLog.span("index.file")){span.count(size);if(index(p,id,s,size,mtime,same&&st.get("error")==null))pending++;}
    catch(CancellationException e){throw e;}
    catch(Exception e){String why=e.getClass().getSimpleName();error("Index error: "+id+" ("+why+")");{long mutationWait=PerfLog.now();synchronized(mutations){try(var mutationSpan=PerfLog.lockSpan("mutation.lock",mutationWait)){putStat(id,s,size,mtime,why);}}}pending++;}
    if(pending>=COMMIT_EVERY){{long mutationWait=PerfLog.now();synchronized(mutations){try(var mutationSpan=PerfLog.lockSpan("mutation.lock",mutationWait)){commitIndex();}}}pending=0;}
   }
  }
  // Paginate the source manifest in Lucene rather than holding the entire corpus in RAM.
  IndexSearcher searcher=manager.acquire();
  try{
   // Sources and stat records (stats also cover files whose indexing failed).
   ScoreDoc after=null;Query q=new BooleanQuery.Builder().add(new TermQuery(new Term("kind","source")),BooleanClause.Occur.SHOULD).add(new TermQuery(new Term("kind","stat")),BooleanClause.Occur.SHOULD).build();
   while(true){TopDocs hits=searcher.searchAfter(after,q,256);if(hits.scoreDocs.length==0)break;
    for(ScoreDoc sd:hits.scoreDocs){Document d=searcher.storedFields().document(sd.doc);String id=d.get("source");
     {long mutationWait=PerfLog.now();synchronized(mutations){try(var mutationSpan=PerfLog.lockSpan("mutation.lock",mutationWait)){Path p;try{p=Filesafe.resolve(root,id);}catch(Exception e){p=null;}
      if(p==null||!visible(p)||!Files.isRegularFile(skillRoot(d.get("skill")).resolve("SKILL.md"),LinkOption.NOFOLLOW_LINKS))writer.deleteDocuments(new Term("source",id));}}}
    }after=hits.scoreDocs[hits.scoreDocs.length-1];
   }
  }finally{manager.release(searcher);}
  {long mutationWait=PerfLog.now();synchronized(mutations){try(var mutationSpan=PerfLog.lockSpan("mutation.lock",mutationWait)){commitIndex();refreshIndex();}}}
 }
 private int indexedFiles(){try{IndexSearcher s=manager.acquire();try{return s.count(new TermQuery(new Term("kind","source")));}finally{manager.release(s);}}catch(IOException e){return -1;}}
 private String indexedHash(String id)throws IOException{
  IndexSearcher s=manager.acquire();try{
   Query q=new BooleanQuery.Builder().add(new TermQuery(new Term("source",id)),BooleanClause.Occur.FILTER).add(new TermQuery(new Term("kind","source")),BooleanClause.Occur.FILTER).build();
   TopDocs hits=s.search(q,1);return hits.scoreDocs.length==0?null:s.storedFields().document(hits.scoreDocs[0].doc).get("version");
  }finally{manager.release(s);}
 }
 private Document stat(String id)throws IOException{
  IndexSearcher s=manager.acquire();try{TopDocs hits=s.search(new TermQuery(new Term("stat",id)),1);return hits.scoreDocs.length==0?null:s.storedFields().document(hits.scoreDocs[0].doc);}finally{manager.release(s);}
 }
 /** Caller holds mutations. Shares the "source" term, so replacing or deleting a source also drops its stat. */
 private void putStat(String id,String skill,long size,long mtime,String error)throws IOException{
  Document d=new Document();d.add(new StringField("stat",id,Field.Store.NO));d.add(new StringField("source",id,Field.Store.YES));d.add(new StringField("skill",skill,Field.Store.YES));
  d.add(new StringField("kind","stat",Field.Store.NO));d.add(new StoredField("size",size));d.add(new StoredField("mtime",mtime));if(error!=null)d.add(new StoredField("error",error));
  writer.updateDocument(new Term("stat",id),d);refreshIndex();
 }
 private Document base(String id,String skill,String hash,String kind){
  Document d=new Document();d.add(new StringField("source",id,Field.Store.YES));d.add(new StringField("skill",skill,Field.Store.YES));d.add(new StringField("kind",kind,Field.Store.NO));d.add(new StoredField("version",hash));return d;
 }
 /** Returns true when the index changed. statCurrent: the stored size/mtime already match and record success. */
 private boolean index(Path p,String id,String skill,long size,long mtime,boolean statCurrent)throws Exception{
  String hash;try(var span=PerfLog.span("index.hash")){hash=Filesafe.sha(p);span.count(size);}
  if(hash.equals(indexedHash(id))){if(statCurrent)return false;{long mutationWait=PerfLog.now();synchronized(mutations){try(var mutationSpan=PerfLog.lockSpan("mutation.lock",mutationWait)){putStat(id,skill,size,mtime,null);}}}return true;}
  String text;try(var span=PerfLog.span("index.extract")){text=extract(p);span.count(text.length());}
  if(!hash.equals(Filesafe.sha(p))){PerfLog.event("index.race",0,0,0,0,0,"changed_during_extract");return false;}
  List<Document> block=new ArrayList<>();block.add(base(id,skill,hash,"source"));
  int pos=0;
  while(pos<text.length()){
   if(closing)throw new CancellationException(); // abandon this file uncommitted; the next start reindexes it
   int end=Math.min(text.length(),pos+1400);if(end<text.length()&&Character.isHighSurrogate(text.charAt(end-1)))end--;
   while(embeddings.tokens("passage: "+text.substring(pos,end))>512){end=pos+(end-pos)*3/4;if(end<=pos)throw new IllegalStateException("Token split failed");if(Character.isHighSurrogate(text.charAt(end-1)))end--;}
   String chunk=text.substring(pos,end);
   if(!chunk.isBlank()){
    Document d=base(id,skill,hash,"chunk");d.add(new TextField("text",chunk,Field.Store.YES));d.add(new StoredField("offset",pos));d.add(new KnnFloatVectorField("vector",embeddings.embed("passage: "+chunk),VectorSimilarityFunction.DOT_PRODUCT));block.add(d);
   }
   if(end==text.length())break;pos=Math.max(pos+1,end-Math.min(180,(end-pos)/4));if(Character.isLowSurrogate(text.charAt(pos)))pos++;
  }
  // No commit per file: the scan commits in batches. A crash loses only uncommitted work, which the next scan redoes.
  {long mutationWait=PerfLog.now();synchronized(mutations){try(var mutationSpan=PerfLog.lockSpan("mutation.lock",mutationWait)){if(!visible(p)||!hash.equals(Filesafe.sha(p))){PerfLog.event("index.race",0,0,0,0,0,"changed_before_publish");return false;}try(var span=PerfLog.span("index.publish")){writer.updateDocuments(new Term("source",id),block);putStat(id,skill,size,mtime,null);span.count(block.size()-1);}}}}
  return true;
 }
 private void commitIndex()throws IOException{try(var span=PerfLog.span("lucene.commit")){writer.commit();}}
 private void refreshIndex()throws IOException{try(var span=PerfLog.span("lucene.refresh")){manager.maybeRefreshBlocking();}}
 private void invalidate(Path p)throws Exception{writer.deleteDocuments(new Term("source",relative(p)));commitIndex();refreshIndex();requestScan();}
 private static String arg(JsonNode a,String k){JsonNode n=a.get(k);if(n==null||!n.isTextual())throw new IllegalArgumentException("Required string: "+k);return n.asText();}
 private static int num(JsonNode a,String k,int fallback,int lo,int hi){JsonNode n=a.get(k);if(n==null)return fallback;if(!n.isIntegralNumber()||!n.canConvertToInt()||n.asInt()<lo||n.asInt()>hi)throw new IllegalArgumentException("Invalid "+k);return n.asInt();}
 private Map<String,Object> page(List<?> all,int offset,int limit){int from=Math.min(offset,all.size()),to=(int)Math.min((long)from+limit,all.size());return Map.of("items",all.subList(from,to),"total",all.size(),"next_offset",to<all.size()?to:-1);}
 private Map<String,Object> read(String skill,Path p,int offset,int limit)throws Exception{
  if(!visible(p))throw new IllegalArgumentException("NOT_FOUND");
  String hash,text;try(var span=PerfLog.span("document.read")){hash=Filesafe.sha(p);text=extract(p);span.count(text.length());}if(!hash.equals(Filesafe.sha(p))){PerfLog.event("document.race",0,0,0,0,0,"changed_during_read");throw new IllegalArgumentException("VERSION_CONFLICT");}
  int from=Math.min(offset,text.length()),to=(int)Math.min((long)from+limit,text.length());
  if(to<text.length()&&to>from&&Character.isHighSurrogate(text.charAt(to-1)))to--;
  if(to==from&&from<text.length())to=Math.min(from+2,text.length());
  return Map.of("skill",skill,"path",inSkill(relative(p),skill),"version",hash,"text",text.substring(from,to),"next_offset",to<text.length()?to:-1,"total_chars",text.length());
 }
 Object call(String name,JsonNode a,boolean writable)throws Exception{
  Main.validate(name,a);
  switch(name){
   case "get_status":return Map.ofEntries(Map.entry("indexing",scanning),Map.entry("last_scan_ms",lastScan),Map.entry("last_full_scan_ms",lastFullScan),Map.entry("indexed_files",indexedFiles()),Map.entry("errors",errors),Map.entry("last_error",lastError),Map.entry("embedding_model","multilingual-e5-small"),Map.entry("remote_write_enabled",writable),Map.entry("watching",watching()),Map.entry("diagnostics",PerfLog.status()));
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
   {long mutationWait=PerfLog.now();synchronized(mutations){try(var mutationSpan=PerfLog.lockSpan("mutation.lock",mutationWait)){Path p=doc(s,"SKILL.md");Filesafe.write(p,arg(a,"text"),true,null);invalidate(p);return Map.of("skill",s,"version",Filesafe.sha(p),"index_pending",true);}}}
  }
  if(!visible(doc(s,"SKILL.md")))throw new IllegalArgumentException("SKILL_NOT_FOUND");
  return switch(name){
   case "get_skill"->read(s,doc(s,"SKILL.md"),0,24000);
   case "list_documents"->{
    List<String> items;try(var paths=Files.walk(sr)){items=paths.filter(this::visible).map(p->relative(p).substring(s.length()+1)).sorted().toList();}
    yield page(items,num(a,"offset",0,0,Integer.MAX_VALUE),num(a,"limit",50,1,100));
   }
   case "read_document"->read(s,doc(s,arg(a,"path")),num(a,"offset",0,0,Integer.MAX_VALUE),num(a,"limit",16000,1,24000));
   case "search_knowledge"->search(s,arg(a,"query"),num(a,"top_k",10,1,20));
   case "write_document"->{
    if(!writable)throw new IllegalArgumentException("REMOTE_WRITES_DISABLED");
    {long mutationWait=PerfLog.now();synchronized(mutations){try(var mutationSpan=PerfLog.lockSpan("mutation.lock",mutationWait)){
     Path p=doc(s,arg(a,"path"));if(!TEXT.contains(ext(p)))throw new IllegalArgumentException("Only UTF-8 text file writes are supported; copy binaries locally");
     String mode=arg(a,"mode"),text=arg(a,"text"),expected=a.path("expected_version").asText(null);
     if(mode.equals("append")){Filesafe.version(p,expected);text=extract(p)+text;}
     if(text.length()>=MAX_TEXT)throw new IllegalArgumentException("Document too large");
     Filesafe.write(p,text,mode.equals("create"),expected);invalidate(p);yield Map.of("skill",s,"path",inSkill(relative(p),s),"version",Filesafe.sha(p),"index_pending",true);
    }}}
   }
   case "delete_document"->{
    if(!writable)throw new IllegalArgumentException("REMOTE_WRITES_DISABLED");
    {long mutationWait=PerfLog.now();synchronized(mutations){try(var mutationSpan=PerfLog.lockSpan("mutation.lock",mutationWait)){Path p=doc(s,arg(a,"path"));if(p.getFileName().toString().equals("SKILL.md"))throw new IllegalArgumentException("Delete entire skills locally");
     Filesafe.version(p,arg(a,"expected_version"));Files.delete(p);invalidate(p);yield Map.of("skill",s,"deleted",inSkill(relative(p),s),"index_pending",true);}}}
   }
   default->throw new IllegalArgumentException("Unknown tool");
  };
 }
 private Object search(String skill,String text,int k)throws Exception{
  // Queries may be up to 4000 characters; keep the leading part that fits the 512-token model window.
  String q="query: "+text;
  while(embeddings.tokens(q)>512){int end=q.length()*3/4;if(Character.isHighSurrogate(q.charAt(end-1)))end--;q=q.substring(0,end);}
  float[] vector;try(var span=PerfLog.span("search.embedding")){vector=embeddings.embed(q);}
  Query filter=new BooleanQuery.Builder().add(new TermQuery(new Term("skill",skill)),BooleanClause.Occur.FILTER).add(new TermQuery(new Term("kind","chunk")),BooleanClause.Occur.FILTER).build();
  IndexSearcher s=manager.acquire();
  try{
   int n=Math.min(80,k*4);
   TopDocs dense;try(var span=PerfLog.span("search.vector")){dense=s.search(new KnnFloatVectorQuery("vector",vector,n,filter),n);span.count(dense.scoreDocs.length);}
   Query terms=new QueryParser("text",queryAnalyzer).parse(QueryParser.escape(text));
   boolean hasTerms=terms!=null&&!(terms instanceof BooleanQuery b&&b.clauses().isEmpty());
   TopDocs sparse;try(var span=PerfLog.span("search.bm25")){sparse=hasTerms?s.search(new BooleanQuery.Builder().add(filter,BooleanClause.Occur.FILTER).add(terms,BooleanClause.Occur.MUST).build(),n):new TopDocs(new TotalHits(0,TotalHits.Relation.EQUAL_TO),new ScoreDoc[0]);span.count(sparse.scoreDocs.length);}
   try(var span=PerfLog.span("search.fusion")){
   Map<Integer,Double> rank=new HashMap<>();Map<Integer,List<String>> matched=new HashMap<>();
   int j=0;for(TopDocs hits:List.of(dense,sparse)){String how=j++==0?"semantic":"keyword";int i=0;for(ScoreDoc d:hits.scoreDocs){rank.merge(d.doc,1.0/(60+ ++i),Double::sum);matched.computeIfAbsent(d.doc,x->new ArrayList<>()).add(how);}}
   List<Map<String,Object>> results=new ArrayList<>();
   for(var hit:rank.entrySet().stream().sorted(Map.Entry.<Integer,Double>comparingByValue().reversed()).limit(k).toList()){
    Document d=s.storedFields().document(hit.getKey());
    results.add(Map.of("path",inSkill(d.get("source"),skill),"version",d.get("version"),"offset",d.getField("offset").numericValue(),"text",d.get("text"),"rrf_score",hit.getValue(),"matched_by",matched.get(hit.getKey())));
   }
   span.count(results.size());return Map.of("skill",skill,"results",results,"indexing",scanning,"index_errors",errors);
   }
  }finally{manager.release(s);}
 }
 public void close()throws Exception{closing=true;WatchService w=watcher;if(w!=null)try{w.close();}catch(IOException ignored){}worker.shutdown();if(!worker.awaitTermination(30,TimeUnit.SECONDS)){System.err.println("Indexing did not stop within 30 s; index left for recovery on next start");return;}manager.close();writer.close();directory.close();analyzer.close();queryAnalyzer.close();embeddings.close();}
}
