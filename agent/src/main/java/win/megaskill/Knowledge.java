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
 final History history;
 final FolderSettings folders;
 final AnalysisWorker analysis;
 final TemporalIndex temporal;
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
 private volatile boolean watchCoverage;
 private volatile long lastReconcile;
 private final Set<Path> changedFiles=ConcurrentHashMap.newKeySet();
 private final java.util.concurrent.atomic.AtomicBoolean reconcileNeeded=new java.util.concurrent.atomic.AtomicBoolean();
 private static final int MAX_CHANGED_FILES=8192;
 private final java.util.concurrent.atomic.AtomicBoolean watchQueued=new java.util.concurrent.atomic.AtomicBoolean();
 private volatile long lastFullScan;
 private volatile boolean fullRequested;
 private volatile int errors;
 private volatile String lastError="";
 Knowledge(Path root,Path home)throws Exception{
  Files.createDirectories(root);Files.createDirectories(home);this.root=root.toRealPath();
  folders=new FolderSettings(home,this.root);
  embeddings=new Embedder(home);
  history=new History(home,this.root,embeddings::tokens);
  history.registerSources(folders.get().sources());
  Path ix=home.resolve("indexes").resolve(Filesafe.sha(this.root.toString()+"|"+Embedder.REV+"|chunk-v2"));Files.createDirectories(ix);
  directory=FSDirectory.open(ix);writer=new IndexWriter(directory,new IndexWriterConfig(analyzer).setRAMBufferSizeMB(64));
  manager=new SearcherManager(writer,new SearcherFactory());
  analysis=new AnalysisWorker(history,folders,home);
  TemporalIndex historical=null;
  try{historical=new TemporalIndex(home,this.root,history,embeddings,queryAnalyzer,()->scanning||lastScan==0,()->folders.get().sources().stream().map(FolderSettings.Source::id).toList());}
  catch(Exception e){System.err.println("Historical index unavailable ("+e.getClass().getSimpleName()+"); exact history search remains available");}
  temporal=historical;
  startWatcher();
  worker.scheduleWithFixedDelay(()->{if(System.currentTimeMillis()-lastReconcile>=(watchCoverage?FALLBACK_SCAN_MS:UNWATCHED_SCAN_MS))scanSafely();},0,UNWATCHED_SCAN_MS,TimeUnit.MILLISECONDS);
 }
 boolean watching(){return watcher!=null&&watchCoverage;}
 private static final WatchEvent.Kind<?>[] KINDS={StandardWatchEventKinds.ENTRY_CREATE,StandardWatchEventKinds.ENTRY_DELETE,StandardWatchEventKinds.ENTRY_MODIFY};
 private synchronized void startWatcher(){
  if(closing)return;
  WatchService old=watcher;watcher=null;watchCoverage=false;
  if(old!=null)try{old.close();}catch(IOException ignored){}
  WatchService ws=null;
  try{
   ws=root.getFileSystem().newWatchService();
   boolean recursive;
   try{root.register(ws,KINDS,com.sun.nio.file.ExtendedWatchEventModifier.FILE_TREE);recursive=true;}
   catch(UnsupportedOperationException|IllegalArgumentException e){registerTree(ws,root);recursive=false;}
   boolean covered=true;
   for(var source:folders.get().sources()){
    try{
     if(!Files.isDirectory(source.path())||!source.path().toRealPath().equals(source.path())){covered=false;continue;}
     if(recursive)source.path().register(ws,KINDS,com.sun.nio.file.ExtendedWatchEventModifier.FILE_TREE);
     else registerTree(ws,source.path());
    }catch(Exception e){covered=false;}
   }
   watcher=ws;watchCoverage=covered;
   WatchService service=ws;boolean tree=recursive;
   Thread t=new Thread(()->watchLoop(service,tree),"megaskill-watch");t.setDaemon(true);t.start();
  }catch(Exception e){if(ws!=null)try{ws.close();}catch(IOException ignored){}System.err.println("Folder watching unavailable ("+e.getClass().getSimpleName()+"); using reconciliation");}
 }
 private boolean watchAllowed(Path p){
  if(p.startsWith(root)){
   for(Path part:root.relativize(p))if(part.toString().startsWith("."))return false;
   return true;
  }
  var src=external(p);
  return src!=null&&FolderSettings.allowed(src.path().relativize(p));
 }
 private void registerTree(WatchService ws,Path start)throws IOException{
  Files.walkFileTree(start,new SimpleFileVisitor<>(){
   @Override public FileVisitResult preVisitDirectory(Path d,BasicFileAttributes a)throws IOException{
    if(!watchAllowed(d)||Files.isSymbolicLink(d)||!d.toRealPath().equals(d))return FileVisitResult.SKIP_SUBTREE;
    d.register(ws,KINDS);return FileVisitResult.CONTINUE;
   }
   @Override public FileVisitResult visitFileFailed(Path p,IOException e){return FileVisitResult.CONTINUE;}
  });
 }
 private void watchLoop(WatchService ws,boolean recursive){
  try{
   while(!closing&&watcher==ws){
    WatchKey key=ws.take();
    for(WatchEvent<?> ev:key.pollEvents()){
     if(ev.kind()==StandardWatchEventKinds.OVERFLOW){queueReconcile();continue;}
     if(!(ev.context() instanceof Path name))continue;
     Path p=((Path)key.watchable()).resolve(name).normalize();
     if(!watchAllowed(p))continue;
     if(ev.kind()==StandardWatchEventKinds.ENTRY_CREATE&&Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS)){
      if(!recursive)try{registerTree(ws,p);}catch(IOException e){watchCoverage=false;}
      // New trees may already contain files before the OS reports their creation.
      queueReconcile();continue;
     }
     if(p.startsWith(root)&&p.getFileName().toString().equals("SKILL.md")&&ev.kind()!=StandardWatchEventKinds.ENTRY_MODIFY){queueReconcile();continue;}
     if(accepted(p))queueChanged(p);
     else if(ev.kind()==StandardWatchEventKinds.ENTRY_DELETE&&ext(p).isEmpty())queueReconcile();
    }
    if(!key.reset()){if(watcher==ws)watchCoverage=false;queueReconcile();}
   }
  }catch(InterruptedException|ClosedWatchServiceException e){/* shutting down or replacing the watcher */}
  catch(Exception e){if(watcher==ws){watchCoverage=false;queueReconcile();}}
 }
 private void queueReconcile(){reconcileNeeded.set(true);scanSoon();}
 private void queueChanged(Path p){
  if(closing)return;
  if(changedFiles.size()>=MAX_CHANGED_FILES){reconcileNeeded.set(true);}
  else changedFiles.add(p);
  scanSoon();
 }
 /** One bounded dirty-file batch, not a complete filesystem walk, for ordinary edits. */
 private void scanSoon(){
  if(closing||!watchQueued.compareAndSet(false,true))return;
  try{worker.schedule(()->{
   try{
    if(reconcileNeeded.getAndSet(false)){
     for(Path p:changedFiles)changedFiles.remove(p);scanSafely();
    }else{
     List<Path> batch=new ArrayList<>();
     for(Path p:changedFiles){if(changedFiles.remove(p))batch.add(p);if(batch.size()>=MAX_CHANGED_FILES)break;}
     scanChanged(batch);
    }
   }finally{watchQueued.set(false);if(!changedFiles.isEmpty()||reconcileNeeded.get())scanSoon();}
  },DEBOUNCE_MS,TimeUnit.MILLISECONDS);}catch(RejectedExecutionException e){watchQueued.set(false);}
 }
 private void scanChanged(List<Path> paths){
  if(paths.isEmpty()||closing)return;
  scanning=true;
  int[] pending={0};
  try(var trace=PerfLog.background("index.changed","");var span=PerfLog.span("index.changed")){
   for(Path p:paths){
    if(closing)break;
    var src=external(p);
    if(src==null&&!p.startsWith(root))continue;
    if(Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)){scanFile(p,src,false,pending);continue;}
    if(!Files.notExists(p,LinkOption.NOFOLLOW_LINKS))continue;
    String id=relative(p);int slash=id.indexOf('/');if(slash<0)continue;
    String skill=id.substring(0,slash),path=inSkill(id,skill);
    synchronized(mutations){
     if(!Files.notExists(p,LinkOption.NOFOLLOW_LINKS))continue;
     history.delete(skill,path,"filesystem");
     writer.deleteDocuments(new Term("source",id));
     pending[0]++;
    }
   }
   if(pending[0]>0)synchronized(mutations){commitIndex();refreshIndex();}
   lastScan=System.currentTimeMillis();span.count(paths.size());
  }catch(CancellationException e){/* closing */}
  catch(Exception e){error("Incremental scan failed: "+e.getClass().getSimpleName(),e);queueReconcile();}
  finally{scanning=false;}
 }
 private static String ext(Path p){String n=p.getFileName().toString();int i=n.lastIndexOf('.');return i<0?"":n.substring(i+1).toLowerCase(Locale.ROOT);}
 private boolean accepted(Path p){return TEXT.contains(ext(p))||BINARY.contains(ext(p));}
 private FolderSettings.Source external(Path p){return folders.get().sources().stream().filter(s->p.startsWith(s.path())&&!s.excludes(p)).findFirst().orElse(null);}
 private String relative(Path p){var s=external(p);return s==null?root.relativize(p).toString().replace(File.separatorChar,'/'):s.id()+"/"+s.path().relativize(p).toString().replace(File.separatorChar,'/');}
 void saveSettings(String paths,boolean model)throws Exception{
  var before=folders.get().sources();synchronized(mutations){folders.save(paths,model);history.registerSources(folders.get().sources());}analysis.settingsChanged();
  if(!before.equals(folders.get().sources())){startWatcher();requestScan(true);}
 }
 private Path skillRoot(String s)throws IOException{var x=folders.get().get(s);if(x!=null)return x.path();if(s.startsWith(FolderSettings.PREFIX))throw new IllegalArgumentException("FOLDER_NOT_CONNECTED");return Filesafe.resolve(root,Filesafe.skill(s));}
 private Path doc(String s,String p)throws IOException{var x=folders.get().get(s);if(x!=null){Path f=Filesafe.resolve(x.path(),p);if(x.excludes(f)||!FolderSettings.allowed(x.path().relativize(f)))throw new IllegalArgumentException("Excluded path");return f;}return Filesafe.resolve(root,Filesafe.skill(s)+"/"+p);}
 private boolean visible(Path p){try{var x=external(p);if(x!=null)return FolderSettings.safeFile(x,p)&&accepted(p);return p.startsWith(root)&&Filesafe.resolve(root,relative(p)).equals(p)&&Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS);}catch(Exception e){return false;}}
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
  try(var trace=PerfLog.background(full?"index.full":"index.fast","");var span=PerfLog.span("index.scan")){scan(full);if(!closing){lastScan=System.currentTimeMillis();lastReconcile=lastScan;if(full)lastFullScan=started;}span.count(errors);}catch(CancellationException e){/* shutting down */}catch(Exception e){error("Scan failed: "+e.getClass().getSimpleName(),e);}
  finally{scanning=false;}
 }
 // Connected-folder paths and failure details must not cross the remote MCP boundary.
 static String publicIndexError(String msg){return msg.startsWith("Index error: folder-")?"Connected folder indexing error":msg;}
 private void error(String msg){error(msg,null);}
 private void error(String msg,Exception cause){
  errors++;lastError=publicIndexError(msg);
  // agent.log is local only. Preserve the file ID and diagnostic class locally,
  // but don't dump arbitrary parser messages or extracted document content.
  System.err.println(msg);
  if(cause!=null){
   Throwable c=cause;
   for(int depth=0;c!=null&&depth<5;depth++,c=c.getCause()){
    var frames=c.getStackTrace();String location=frames.length==0?"":(" at "+frames[0]);
    String detail=c instanceof java.sql.SQLException sql?" SQLState="+sql.getSQLState()+" vendorCode="+sql.getErrorCode():"";
    if(c instanceof IllegalArgumentException&&Set.of("Document too large","Document too large; split it","Individual document exceeds 128 MiB safety limit; split it","Extracted text too large; split document","Unsupported file type").contains(java.util.Objects.toString(c.getMessage(),"")))detail+=" "+c.getMessage();
    System.err.println("  Index cause: "+c.getClass().getName()+location+detail);
   }
  }
 }
 private void scanFile(Path p,FolderSettings.Source source,boolean full,int[] pending)throws Exception{
    if(closing)throw new CancellationException();
    if((source==null&&(!p.startsWith(root)||root.relativize(p).getNameCount()<2))||!accepted(p)||!visible(p))return;
    String id=relative(p),s=id.substring(0,id.indexOf('/'));
    try{Filesafe.skill(s);if(source==null&&(!Files.isRegularFile(skillRoot(s).resolve("SKILL.md"),LinkOption.NOFOLLOW_LINKS)))return;if(source!=null&&!s.equals(source.id()))return;}catch(Exception e){return;}
    long size,mtime;Document st;
    try{BasicFileAttributes at=Files.readAttributes(p,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);size=at.size();mtime=at.lastModifiedTime().toMillis();st=stat(id);}
    catch(Exception e){error("Index error: "+id+" ("+e.getClass().getSimpleName()+")",e);return;}
    boolean same=st!=null&&st.getField("size").numericValue().longValue()==size&&st.getField("mtime").numericValue().longValue()==mtime;
    if(same&&!full){if(st.get("error")!=null)error("Index error: "+id+" ("+st.get("error")+")");return;}
    try(var trace=PerfLog.file(PerfLog.target(id));var span=PerfLog.span("index.file");var watch=PerfLog.watch("index.file")){span.count(size);if(index(p,id,s,size,mtime,same&&st.get("error")==null))pending[0]++;}
    catch(CancellationException e){throw e;}
    catch(Exception e){String why=e.getClass().getSimpleName();PerfLog.sqlFailure(e);PerfLog.event("index.failure",0,0,0,0,0,why);error("Index error: "+id+" ("+why+")",e);{long mutationWait=PerfLog.now();synchronized(mutations){try(var mutationSpan=PerfLog.lockSpan("mutation.lock",mutationWait)){putStat(id,s,size,mtime,why);}}}pending[0]++;}
    if(pending[0]>=COMMIT_EVERY){{long mutationWait=PerfLog.now();synchronized(mutations){try(var mutationSpan=PerfLog.lockSpan("mutation.lock",mutationWait)){commitIndex();refreshIndex();}}}pending[0]=0;}

 }
 private void scan(boolean full)throws Exception{
  int[] pending={0};
  try(var paths=Files.walk(root)){var it=paths.iterator();while(it.hasNext())scanFile(it.next(),null,full,pending);}
  for(var source:folders.get().sources())FolderSettings.visitFiles(source,p->scanFile(p,source,full,pending));
  try(var span=PerfLog.span("history.reconcile");var watch=PerfLog.watch("history.reconcile")){reconcileHistory();}
  // Paginate the source manifest in Lucene rather than holding the entire corpus in RAM.
  IndexSearcher searcher=manager.acquire();
  try{
   // Sources and stat records (stats also cover files whose indexing failed).
   ScoreDoc after=null;Query q=new BooleanQuery.Builder().add(new TermQuery(new Term("kind","source")),BooleanClause.Occur.SHOULD).add(new TermQuery(new Term("kind","stat")),BooleanClause.Occur.SHOULD).build();
   while(true){TopDocs hits=searcher.searchAfter(after,q,256);if(hits.scoreDocs.length==0)break;
    for(ScoreDoc sd:hits.scoreDocs){Document d=searcher.storedFields().document(sd.doc);String id=d.get("source");
     {long mutationWait=PerfLog.now();synchronized(mutations){try(var mutationSpan=PerfLog.lockSpan("mutation.lock",mutationWait)){String skill=d.get("skill");Path p;try{p=doc(skill,inSkill(id,skill));}catch(Exception e){p=null;}
      if(p==null||!visible(p)||!relative(p).equals(id)||(!skill.startsWith(FolderSettings.PREFIX)&&!Files.isRegularFile(skillRoot(skill).resolve("SKILL.md"),LinkOption.NOFOLLOW_LINKS)))writer.deleteDocuments(new Term("source",id));}}}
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
  writer.updateDocument(new Term("stat",id),d);
 }
 private Document base(String id,String skill,String hash,String kind){
  Document d=new Document();d.add(new StringField("source",id,Field.Store.YES));d.add(new StringField("skill",skill,Field.Store.YES));d.add(new StringField("kind",kind,Field.Store.NO));d.add(new StoredField("version",hash));return d;
 }
 /** Returns true when the index changed. statCurrent: the stored size/mtime already match and record success. */
 private boolean index(Path p,String id,String skill,long size,long mtime,boolean statCurrent)throws Exception{
  String hash;try(var span=PerfLog.span("index.hash")){hash=Filesafe.sha(p);span.count(size);}
  String path=inSkill(id,skill);
  History.Head head=history.head(skill,path);
  if(head==null&&skill.startsWith(FolderSettings.PREFIX))synchronized(mutations){
   if(visible(p)&&relative(p).equals(id)){
    var active=folders.get().sources().stream().map(FolderSettings.Source::id).collect(Collectors.toSet());
    if(history.adoptExternal(skill,path,p,active))head=history.head(skill,path);
   }
  }
  if(head!=null && hash.equals(head.version()) && hash.equals(indexedHash(id))){
   if(statCurrent)return false;
   long wait=PerfLog.now();
   synchronized(mutations){try(var lock=PerfLog.lockSpan("mutation.lock",wait)){
    if(!head.equals(history.head(skill,path)))return false;
    putStat(id,skill,size,mtime,null);
   }}
   return true;
  }
  if(head==null || !hash.equals(head.version())){
   String text;
   try(var span=PerfLog.span("index.extract")){text=archiveText(p);span.count(text.length());}
   long wait=PerfLog.now();
   synchronized(mutations){try(var lock=PerfLog.lockSpan("mutation.lock",wait)){
    if(!visible(p)||!hash.equals(Filesafe.sha(p))){PerfLog.event("index.race",0,0,0,0,0,"changed_during_extract");return false;}
    head=capture(skill,p,hash,text,"scan","filesystem",null);
   }}
  }
  List<Document> block=new ArrayList<>();
  try(var chunks=PerfLog.span("index.chunks")){
  Document source=base(id,skill,hash,"source");
  source.add(new StoredField("revision",head.id()));
  block.add(source);
  try(var db=history.open();var cache=history.open();
      var parts=History.sql(db,"SELECT vc.pos,vc.chunk,ch.body,e.vector FROM version_chunks vc JOIN chunks ch ON vc.chunk=ch.id LEFT JOIN embeddings e ON e.chunk=vc.chunk AND e.model=? WHERE vc.revision=? AND vc.original=0 ORDER BY vc.pos",History.MODEL,head.id());
      var rows=parts.executeQuery()){
   List<History.EmbeddingInput> window=new ArrayList<>(AdaptiveBatch.MAX_ITEMS);
   List<Integer> offsets=new ArrayList<>(AdaptiveBatch.MAX_ITEMS);
   while(rows.next()){
    if(closing)throw new CancellationException();
    String chunk=rows.getString("body");
    if(chunk.isBlank())continue;
    window.add(new History.EmbeddingInput(rows.getLong("chunk"),chunk,rows.getBytes("vector")));offsets.add(rows.getInt("pos"));
    if(window.size()==AdaptiveBatch.MAX_ITEMS){appendChunks(cache,block,window,offsets,id,skill,hash,head);window.clear();offsets.clear();}
   }
   if(!window.isEmpty())appendChunks(cache,block,window,offsets,id,skill,hash,head);
  }
  chunks.count(block.size()-1);}
  // No commit per file: the scan commits in batches. A crash loses only uncommitted work, which the next scan redoes.
  {long mutationWait=PerfLog.now();synchronized(mutations){try(var mutationSpan=PerfLog.lockSpan("mutation.lock",mutationWait)){if(!visible(p)||!hash.equals(Filesafe.sha(p))||!head.equals(history.head(skill,path))){PerfLog.event("index.race",0,0,0,0,0,"changed_before_publish");return false;}try(var span=PerfLog.span("index.publish")){writer.updateDocuments(new Term("source",id),block);putStat(id,skill,size,mtime,null);span.count(block.size()-1);}}}}
  return true;
 }
 private void appendChunks(java.sql.Connection cache,List<Document> block,List<History.EmbeddingInput> window,List<Integer> offsets,
                           String id,String skill,String hash,History.Head head)throws Exception{
  var vectors=History.cachedBatch(cache,window,embeddings,()->closing);
  for(int i=0;i<window.size();i++){
   Document d=base(id,skill,hash,"chunk");
   d.add(new TextField("text",window.get(i).text(),Field.Store.YES));
   d.add(new StoredField("offset",offsets.get(i)));
   d.add(new StoredField("revision",head.id()));
   d.add(new StoredField("observed_at",History.instant(head.time())));
   d.add(new KnnFloatVectorField("vector",vectors.get(i),VectorSimilarityFunction.DOT_PRODUCT));
   block.add(d);
  }
 }
 // Archive exact UTF-8 (including BOM) so a restored file has the same SHA. Other formats retain extracted text only.
 private String archiveText(Path p)throws Exception{
  if(TEXT.contains(ext(p))){
   if(Files.size(p)>MAX_TEXT*4L)throw new IllegalArgumentException("Document too large");
   try{
    String text=Files.readString(p);
    if(text.length()>=MAX_TEXT)throw new IllegalArgumentException("Document too large");
    return text;
   }catch(java.nio.charset.CharacterCodingException ignored){/* use Tika for legacy encodings */}
  }
  return extract(p);
 }
 private History.Head capture(String skill,Path p,String hash,String text,String action,String author,Integer restored)throws Exception{
  boolean restorable=TEXT.contains(ext(p))&&hash.equals(Filesafe.sha(text));
  String searchable=text;
  if(restorable && Set.of("html","htm").contains(ext(p))){
   searchable=extract(p);
   Filesafe.version(p,hash);
  }else if(restorable && text.startsWith("\uFEFF")) searchable=text.substring(1);
  var attrs=Files.readAttributes(p,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
  return history.record(skill,inSkill(relative(p),skill),hash,text,attrs,action,author,restored,restorable,searchable);
 }
 private void beforeChange(String skill,Path p,String expected)throws Exception{
  Filesafe.version(p,expected);
  var head=history.head(skill,inSkill(relative(p),skill));
  if(head!=null&&head.version().equals(expected))return;
  String text=archiveText(p);
  Filesafe.version(p,expected);
  capture(skill,p,expected,text,"scan","filesystem",null);
 }
 private Object save(String skill,Path p,String text,boolean create,String expected,String action,String author,Integer restored)throws Exception{
  if(!TEXT.contains(ext(p)))throw new IllegalArgumentException("Only UTF-8 text file writes are supported");
  if(text.length()>=MAX_TEXT)throw new IllegalArgumentException("Document too large");
  if(!java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(text))throw new IllegalArgumentException("Invalid Unicode");
  if(!create)beforeChange(skill,p,expected);
  Filesafe.write(p,text,create,expected);
  try{
   String hash=Filesafe.sha(text);
   Filesafe.version(p,hash);
   var v=capture(skill,p,hash,text,action,author,restored);
   return Map.of("skill",skill,"path",inSkill(relative(p),skill),"version",hash,
                 "revision",v.id(),"observed_at",History.instant(v.time()),"index_pending",true);
  }finally{invalidate(p);}
 }
 private Object restore(String skill,Path p,JsonNode a)throws Exception{
  String path=inSkill(relative(p),skill);
  var target=history.revision(skill,path,a.get("revision").asInt());
  if(!target.restorable()||target.deleted())throw new IllegalArgumentException("REVISION_NOT_RESTORABLE");
  String expected=arg(a,"expected_version");
  var current=history.head(skill,path);
  if(current==null||!current.version().equals(expected)||current.id()!=a.get("expected_revision").asInt())
   throw new IllegalArgumentException("VERSION_CONFLICT: reread history before restoring");
  return save(skill,p,target.text(),current.deleted(),expected,"restore",a.path("author").asText("mcp"),target.id());
 }
 private void reconcileHistory()throws Exception{
  // Also handles removals before first Lucene publish, or while the derived index was absent.
  long after=0;
  while(!closing){
   var page=history.liveAfter(after);
   if(page.isEmpty())return;
   for(var row:page){
    after=row.id();
    Path file;
    try{if(row.skill().startsWith(FolderSettings.PREFIX)){var source=folders.get().get(row.skill());if(source==null||!Files.isDirectory(source.path()))continue;}file=doc(row.skill(),row.path());}catch(IllegalArgumentException invalid){continue;}
    if(!Files.notExists(file,LinkOption.NOFOLLOW_LINKS))continue;
    long wait=PerfLog.now();
    synchronized(mutations){try(var lock=PerfLog.lockSpan("mutation.lock",wait)){
     if(Files.notExists(file,LinkOption.NOFOLLOW_LINKS))history.delete(row.skill(),row.path(),"filesystem");
    }}
   }
  }
 }
 private void commitIndex()throws IOException{try(var span=PerfLog.span("lucene.commit")){writer.commit();}}
 private void refreshIndex()throws IOException{try(var span=PerfLog.span("lucene.refresh")){manager.maybeRefreshBlocking();}}
 private void invalidate(Path p)throws Exception{writer.deleteDocuments(new Term("source",relative(p)));commitIndex();refreshIndex();queueChanged(p);}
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
 Object call(String name,JsonNode a,boolean writable)throws Exception{return call(name,a,writable,false);}
 Object callRemote(String name,JsonNode a,boolean writable)throws Exception{return call(name,a,writable,true);}
 private Object call(String name,JsonNode a,boolean writable,boolean remote)throws Exception{try(var watch=PerfLog.watch("request."+PerfLog.toolName(name))){
  Main.validate(name,a);
  if(remote&&a.path("skill").asText().startsWith(FolderSettings.PREFIX))throw new IllegalArgumentException("LOCAL_FOLDER_ONLY");
  switch(name){
   case "get_status":return Map.ofEntries(Map.entry("indexing",scanning),Map.entry("last_scan_ms",lastScan),Map.entry("last_full_scan_ms",lastFullScan),Map.entry("last_reconcile_ms",lastReconcile),Map.entry("historical_index",temporal==null?"Exact fallback":temporal.status()),Map.entry("indexed_files",indexedFiles()),Map.entry("errors",errors),Map.entry("last_error",lastError),Map.entry("embedding_model","multilingual-e5-small"),Map.entry("remote_write_enabled",writable),Map.entry("watching",watching()),Map.entry("local_analysis",remote?"Local only":analysis.status()),Map.entry("adaptive_batch",embeddings.adaptiveStatus()),Map.entry("diagnostics",PerfLog.status()));
   case "list_skills":{
    List<Map<String,String>> items=new ArrayList<>();try(var paths=Files.list(root)){for(Path p:paths.sorted().toList()){
     try{String s=Filesafe.skill(p.getFileName().toString());if(s.startsWith(FolderSettings.PREFIX))continue;Path f=doc(s,"SKILL.md");if(visible(f)){
      String snippet;try(Reader r=Files.newBufferedReader(f)){char[] buf=new char[600];int n=r.read(buf);snippet=n<0?"":new String(buf,0,n);}
      items.add(Map.of("skill",s,"preview",snippet));}}catch(IllegalArgumentException ignored){}
    }}if(!remote)for(var source:folders.get().sources())items.add(Map.of("skill",source.id(),"preview","Read-only folder: "+source.path().getFileName()));return page(items,num(a,"offset",0,0,Integer.MAX_VALUE),num(a,"limit",50,1,100));
   }
  }
  String s=Filesafe.skill(arg(a,"skill"));Path sr=skillRoot(s);
  boolean external=s.startsWith(FolderSettings.PREFIX);
  if(external&&Set.of("create_skill","write_document","delete_document","restore_version","record_knowledge_event").contains(name))throw new IllegalArgumentException("READ_ONLY_FOLDER");
  if(name.equals("create_skill")){
   if(!writable)throw new IllegalArgumentException("REMOTE_WRITES_DISABLED");
   {long mutationWait=PerfLog.now();synchronized(mutations){try(var mutationSpan=PerfLog.lockSpan("mutation.lock",mutationWait)){Path p=doc(s,"SKILL.md");return save(s,p,arg(a,"text"),true,null,"create",a.path("author").asText("mcp"),null);}}}
  }
  if(!external&&(!visible(doc(s,"SKILL.md")) || !sr.toRealPath().getFileName().toString().equals(s)))
   throw new IllegalArgumentException("SKILL_NOT_FOUND");
  if(a.has("path")){
   Path input=doc(s,arg(a,"path"));
   if(Files.exists(input,LinkOption.NOFOLLOW_LINKS)&&!relative(input.toRealPath()).equals(s+"/"+arg(a,"path")))
    throw new IllegalArgumentException("Use the exact skill and document name returned by list_documents");
  }
  return switch(name){
   case "get_skill"->{if(!external)yield read(s,doc(s,"SKILL.md"),0,24000);String description="Read-only connected folder. Use list_documents and search_knowledge.";yield Map.of("skill",s,"path","SKILL.md","text",description,"version",Filesafe.sha(description),"total_chars",description.length(),"next_offset",-1);}
   case "list_documents"->{
    var result=Catalog.page(history,s,num(a,"offset",0,0,Integer.MAX_VALUE),num(a,"limit",50,1,100),a.path("after_path").asText(null));
    result.put("indexing",scanning);yield result;
   }
   case "read_document"->read(s,doc(s,arg(a,"path")),num(a,"offset",0,0,Integer.MAX_VALUE),num(a,"limit",16000,1,24000));
   case "search_knowledge"->search(s,arg(a,"query"),num(a,"top_k",10,1,20));
   case "get_history"->history.list(s,arg(a,"path"),a);
   case "get_version"->history.get(s,arg(a,"path"),a);
   case "compare_versions"->history.compare(s,arg(a,"path"),a);
   case "get_knowledge_history"->history.events(s,a);
   case "record_knowledge_event"->{
    if(!writable)throw new IllegalArgumentException("REMOTE_WRITES_DISABLED");
    yield history.addEvent(s,a);
   }
   case "search_at_date"->{
    long at=History.cutoff(a);
    String query=arg(a,"query");
    int k=num(a,"top_k",10,1,20);float[] vector=queryVector(query);
    Object result=null;
    if(temporal!=null)try{result=temporal.search(s,query,at,vector,k);}catch(Exception e){System.err.println("Historical index query fallback ("+e.getClass().getSimpleName()+")");}
    yield result!=null?result:HistorySearch.search(history,embeddings,s,query,at,vector,k);
   }
   case "restore_version","write_document","delete_document"->{
    if(!writable)throw new IllegalArgumentException("REMOTE_WRITES_DISABLED");
    long wait=PerfLog.now();
    synchronized(mutations){try(var lock=PerfLog.lockSpan("mutation.lock",wait)){
     Path p=doc(s,arg(a,"path"));
     if(name.equals("restore_version"))yield restore(s,p,a);
     String author=a.path("author").asText("mcp"),expected=a.path("expected_version").asText(null);
     if(name.equals("delete_document")){
      if(p.getFileName().toString().equalsIgnoreCase("SKILL.md"))throw new IllegalArgumentException("Delete entire skills locally");
      beforeChange(s,p,expected);
      Filesafe.version(p,expected);
      Files.delete(p);
      try{
       String path=inSkill(relative(p),s);
       var v=history.delete(s,path,author);
       yield Map.of("skill",s,"deleted",path,"version",v.version(),"revision",v.id(),
                    "observed_at",History.instant(v.time()),"index_pending",true);
      }finally{invalidate(p);}
     }
     String mode=arg(a,"mode"),text=arg(a,"text");
     if(!TEXT.contains(ext(p)))throw new IllegalArgumentException("Only UTF-8 text file writes are supported");
     if(mode.equals("append")){Filesafe.version(p,expected);text=archiveText(p)+text;}
     yield save(s,p,text,mode.equals("create"),expected,mode,author,null);
    }}
   }
   default->throw new IllegalArgumentException("Unknown tool");
  };
 }catch(Exception e){PerfLog.sqlFailure(e);throw e;}}
 private float[] queryVector(String text)throws Exception{
  // Queries may be up to 4000 characters; keep the leading part that fits the 512-token model window.
  String q="query: "+text;
  while(embeddings.queryTokens(q)>512){int end=q.length()*3/4;if(Character.isHighSurrogate(q.charAt(end-1)))end--;q=q.substring(0,end);}
  float[] vector;try(var span=PerfLog.span("search.embedding")){vector=embeddings.embed(q);}
  return vector;
 }
 private Object search(String skill,String text,int k)throws Exception{
  float[] vector=queryVector(text);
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
    results.add(Map.of("path",inSkill(d.get("source"),skill),"version",d.get("version"),"revision",d.getField("revision").numericValue(),"observed_at",d.get("observed_at"),"offset",d.getField("offset").numericValue(),"text",d.get("text"),"rrf_score",hit.getValue(),"matched_by",matched.get(hit.getKey())));
   }
   span.count(results.size());return Map.of("skill",skill,"results",results,"indexing",scanning,"index_errors",errors);
   }
  }finally{manager.release(s);}
 }
 public void close()throws Exception{closing=true;analysis.close();WatchService w=watcher;if(w!=null)try{w.close();}catch(IOException ignored){}worker.shutdown();if(!worker.awaitTermination(30,TimeUnit.SECONDS)){System.err.println("Indexing did not stop within 30 s; index left for recovery on next start");return;}if(temporal!=null)temporal.close();history.close();manager.close();writer.close();directory.close();analyzer.close();queryAnalyzer.close();embeddings.close();}
}
