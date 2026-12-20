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
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;
import java.util.function.LongPredicate;
import java.io.*;
import java.util.stream.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
 private final Path indexErrorReport,indexErrorLog,retryErrorRequest;
 final StandardAnalyzer analyzer=new StandardAnalyzer();
 // Query-side only: drop English/Russian function words so BM25 does not reward "the", "of", "как".
 // The index analyzer is unchanged, so existing indexes stay valid.
 final StandardAnalyzer queryAnalyzer=new StandardAnalyzer(stopWords());
 private static CharArraySet stopWords(){CharArraySet s=new CharArraySet(EnglishAnalyzer.ENGLISH_STOP_WORDS_SET,true);s.addAll(RussianAnalyzer.getDefaultStopSet());s.addAll(List.of("how","what","which","who","why","where","when","do","does","did"));return CharArraySet.unmodifiableSet(s);}
 final Directory directory;final IndexWriter writer;final SearcherManager manager;
 final ScheduledExecutorService worker=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"megaskill-index");t.setPriority(Thread.MIN_PRIORITY);return t;});
 final Object mutations=new Object();
 final IndexQueue indexQueue=new IndexQueue();
 private volatile boolean scanning;
 // Cooperative shutdown: interrupting Lucene I/O closes its channels and can leave the IndexWriter unusable.
 private volatile boolean closing;
 private volatile long lastScan;
 // Fast scans trust unchanged size+mtime; the watcher reports edits as they happen. A full SHA-256 reconciliation
 // (re-reads every byte) runs at startup, daily and on explicit request to catch edits that keep size and mtime.
 static final long FULL_SCAN_MS=24*60*60*1000L;
 // Bump when chunk/card fields change; blocks written by an older schema are rebuilt (from cached embeddings) on the
 // next full scan. 2 = indexed file modification time ("modified") for date filters and the freshness boost.
 // 3 = explicit SUPERSEDED markers in the document text (SupersedeMarker).
 static final int INDEX_SCHEMA=3;
 static final int DEFAULT_MAX_PER_DOCUMENT=2;
 static final int COMMIT_EVERY=64;
 static final long COMMIT_MAX_DELAY_MS=10_000L;
 static final long LARGE_FILE_BYTES=512L*1024L;
 // Folder changes are picked up through the OS file watcher (debounced); a slow periodic scan remains as a safety net
 // because watchers can miss events (overflow, network drives, cloud-sync folders).
 static final long DEBOUNCE_MS=400,FALLBACK_SCAN_MS=10*60*1000L,UNWATCHED_SCAN_MS=30_000L;
 private volatile WatchService watcher;
 private volatile boolean watchCoverage;
 private volatile long lastReconcile;
 private final ConcurrentHashMap<Path,Long> watchPending=new ConcurrentHashMap<>();
 private final AtomicBoolean reconcileNeeded=new AtomicBoolean();
 private final AtomicBoolean watchFlushScheduled=new AtomicBoolean();
 private final AtomicBoolean pumpQueued=new AtomicBoolean();
 private final AtomicBoolean scanRequested=new AtomicBoolean();
 private volatile long lastFullScan;
 private volatile boolean fullRequested;
 private final AtomicBoolean reconcileBeforeScan=new AtomicBoolean(true);
 private volatile long activeDocumentId=-1L;
 private volatile int errors;
 // Internal scan counter for diagnostics only; not part of the MCP response.
 int indexErrorCount(){return errors;}

 private ScanCursor activeCursor;
 private int pendingCommits;
 private long lastCommitMs=System.currentTimeMillis();
 private long lastQueueEventMs;

 private enum ProcessResult{UNCHANGED,CHANGED,DELETED,PREEMPTED,FAILED}

 Knowledge(Path root,Path home)throws Exception{
  Files.createDirectories(root);Files.createDirectories(home);this.root=root.toRealPath();
  indexErrorReport=home.resolve("index-errors.json");indexErrorLog=home.resolve("index-errors.log");retryErrorRequest=home.resolve("retry-index-errors");
  folders=new FolderSettings(home,this.root);
  embeddings=new Embedder(home);
  history=new History(home,this.root,embeddings::tokens);
  history.registerSources(folders.get().sources());
  for(var pending:history.pendingWrites()){
   try{recoverPending(pending.skill(),doc(pending.skill(),pending.path()));}
   catch(Exception blocked){System.err.println("Pending MCP write recovery blocked; inspect history before retrying");}
  }
  Path ix=home.resolve("indexes").resolve(Filesafe.sha(this.root.toString()+"|"+Embedder.REV+"|chunk-v2"));Files.createDirectories(ix);
  directory=FSDirectory.open(ix);writer=new IndexWriter(directory,new IndexWriterConfig(analyzer).setRAMBufferSizeMB(64));
  manager=new SearcherManager(writer,new SearcherFactory());
  analysis=new AnalysisWorker(history,folders,home,embeddings,this::refreshDocumentCard);
  TemporalIndex historical=null;
  try{historical=new TemporalIndex(home,this.root,history,embeddings,queryAnalyzer,
      ()->indexQueue.hasUrgent()||embeddings.waitingForeground()>0||embeddings.underResourcePressure(),
      ()->scanning||lastScan==0,
      ()->folders.get().sources().stream().map(FolderSettings.Source::id).toList(),
      docId->docId==activeDocumentId);}
  catch(Exception e){System.err.println("Historical index unavailable ("+e.getClass().getSimpleName()+"); exact history search remains available");}
  temporal=historical;
  startWatcher();
  scanRequested.set(true);
  worker.scheduleWithFixedDelay(this::periodicCheck,0,1000,TimeUnit.MILLISECONDS);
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
     if(accepted(p,external(p)))queueChanged(p);
     else if(ev.kind()==StandardWatchEventKinds.ENTRY_DELETE&&ext(p).isEmpty())queueReconcile();
    }
    if(!key.reset()){if(watcher==ws)watchCoverage=false;queueReconcile();}
   }
  }catch(InterruptedException|ClosedWatchServiceException e){/* shutting down or replacing the watcher */}
  catch(Exception e){if(watcher==ws){watchCoverage=false;queueReconcile();}}
 }
 private void queueReconcile(){
  reconcileNeeded.set(true);
  scheduleWatchFlush();
 }
 private void queueChanged(Path p){
  if(closing)return;
  if(watchPending.size()>=IndexQueue.MAX_TOTAL)reconcileNeeded.set(true);
  else watchPending.put(p.normalize(),System.nanoTime()+DEBOUNCE_MS*1_000_000L);
  scheduleWatchFlush();
 }
 private void scheduleWatchFlush(){
  if(closing||!watchFlushScheduled.compareAndSet(false,true))return;
  try{
   worker.schedule(()->{
    watchFlushScheduled.set(false);
    flushWatchPending(true);
    runPump();
   },DEBOUNCE_MS,TimeUnit.MILLISECONDS);
  }catch(RejectedExecutionException e){watchFlushScheduled.set(false);}
 }
 private void flushWatchPending(boolean flushAll){
  if(reconcileNeeded.getAndSet(false))scanRequested.set(true);
  long now=System.nanoTime();
  for(var it=watchPending.entrySet().iterator();it.hasNext();){
   var entry=it.next();
   if(flushAll||now>=entry.getValue()){
    it.remove();
    indexQueue.enqueue(entry.getKey(),IndexQueue.Priority.WATCHER,false);
   }
  }
 }
 private void enqueueImmediate(Path p,IndexQueue.Priority priority,boolean fullHash){
  if(closing||p==null)return;
  watchPending.remove(p.normalize());
  indexQueue.enqueue(p,priority,fullHash);
  wakeWorker();
 }
 private void wakeWorker(){
  if(closing||!pumpQueued.compareAndSet(false,true))return;
  try{
   worker.execute(()->{
    pumpQueued.set(false);
    runPump();
   });
  }catch(RejectedExecutionException e){pumpQueued.set(false);}
 }
 private void periodicCheck(){
  if(closing)return;
  try{
   if(Files.deleteIfExists(retryErrorRequest)){
    synchronized(mutations){writer.deleteDocuments(new Term("index_error","1"));commitIndex();refreshIndex();}
    requestScan(true);
   }
  }catch(IOException e){System.err.println("Cannot reset indexing failures ("+e.getClass().getSimpleName()+")");}
  long interval=watchCoverage?FALLBACK_SCAN_MS:UNWATCHED_SCAN_MS;
  if(System.currentTimeMillis()-lastReconcile>=interval)scanRequested.set(true);
  flushWatchPending(false);
  runPump();
 }

 /** Iterative, bounded-memory directory traversal cursor that yields between files. */
 private final class ScanCursor {
  final boolean full;
  final long startedAt=System.currentTimeMillis();
  private final Deque<Path> stack=new ArrayDeque<>();
  private final List<FolderSettings.Source> sources;
  private int sourceIdx=-1;
  private FolderSettings.Source currentSource;
  private List<Path> currentEntries=List.of();
  private int entryIdx;
  private boolean done;
  // Full scans hash every file, so they first walk metadata only and enqueue the files changed within
  // Recency.RECENT_WINDOW_MS newest first; the second, ordinary pass then skips those files.
  private boolean sweeping;
  private final Recency.Newest newest;
  private final Set<Path> swept=new HashSet<>();

  ScanCursor(boolean full){
   this.full=full;
   this.sources=folders.get().sources();
   this.stack.push(root);
   this.sweeping=full;
   this.newest=full?new Recency.Newest(Recency.RECENT_FIRST_MAX,startedAt-Recency.RECENT_WINDOW_MS):null;
  }

  boolean isDone(){return done;}

  int refill(int maxItems){
   int added=0;
   while(added<maxItems&&!done&&!closing){
    if(entryIdx<currentEntries.size()){
     Path p=currentEntries.get(entryIdx++);
     if(sweeping){
      try{newest.offer(p,Files.getLastModifiedTime(p,LinkOption.NOFOLLOW_LINKS).toMillis());}catch(IOException ignored){}
     }else if(!swept.contains(p))enqueueDiscovered(p,currentSource);
     added++;
     continue;
    }
    if(!stack.isEmpty()){
     Path dir=stack.pop();
     expandDir(dir,currentSource);
     continue;
    }
    sourceIdx++;
    if(sourceIdx<sources.size()){
     currentSource=sources.get(sourceIdx);
     try{
      if(Files.isDirectory(currentSource.path())&&currentSource.path().toRealPath().equals(currentSource.path())){
       stack.push(currentSource.path());
      }
     }catch(Exception ignored){}
    }else if(sweeping){
     finishSweep();
    }else{
     done=true;
    }
   }
   return added;
  }

  private void finishSweep(){
   for(var e:newest.drain()){
    Path p=e.path();
    long size=0;
    try{size=Files.size(p);}catch(IOException ignored){}
    boolean heavy=size>=LARGE_FILE_BYTES||BINARY.contains(ext(p));
    // Small recent files jump ahead of the ordinary pass; large/binary ones stay preemptible but still go first.
    if(indexQueue.enqueue(p,heavy?IndexQueue.Priority.NORMAL_SCAN:IndexQueue.Priority.ACTIVE_PROJECT,full))swept.add(p);
   }
   PerfLog.event("index.recent_first",0,0,swept.size(),0,0,"full_scan");
   sweeping=false;
   sourceIdx=-1;currentSource=null;currentEntries=List.of();entryIdx=0;
   stack.clear();stack.push(root);
  }

  private void expandDir(Path dir,FolderSettings.Source source){
   List<Path> files=new ArrayList<>();
   List<Path> dirs=new ArrayList<>();
   try(DirectoryStream<Path> ds=Files.newDirectoryStream(dir)){
    for(Path entry:ds){
     try{
      if(Files.isSymbolicLink(entry))continue;
      if(Files.isDirectory(entry,LinkOption.NOFOLLOW_LINKS)){
       if(source==null){
        if(!watchAllowed(entry)||!entry.toRealPath().equals(entry))continue;
       }else{
        if(source.excludes(entry)||!FolderSettings.allowed(source.path().relativize(entry))||!entry.toRealPath().equals(entry))continue;
       }
       dirs.add(entry);
      }else if(Files.isRegularFile(entry,LinkOption.NOFOLLOW_LINKS)){
       if(accepted(entry,source))files.add(entry);
      }
     }catch(Exception ignored){}
    }
   }catch(IOException ignored){}
   for(int i=dirs.size()-1;i>=0;i--)stack.push(dirs.get(i));
   currentEntries=files;
   entryIdx=0;
  }

  private void enqueueDiscovered(Path p,FolderSettings.Source source){
   IndexQueue.Priority prio;
   if(source==null||indexQueue.isActiveDir(p)){
    prio=IndexQueue.Priority.ACTIVE_PROJECT;
   }else{
    long size=0;
    try{size=Files.size(p);}catch(IOException ignored){}
    prio=(size>=LARGE_FILE_BYTES||BINARY.contains(ext(p)))?IndexQueue.Priority.ARCHIVE_LARGE:IndexQueue.Priority.NORMAL_SCAN;
   }
   indexQueue.enqueue(p,prio,full);
  }
 }

 private void runPump(){
  if(closing)return;
  PerfLog.Scope trace=null;
  PerfLog.Span scanSpan=null;
  boolean didWork=false;
  try{
   while(!closing){
    flushWatchPending(false);
    if(scanRequested.getAndSet(false)){
     if(reconcileBeforeScan.getAndSet(false)){
      reconcilePass();
     }
     boolean needFull=fullRequested||(System.currentTimeMillis()-lastFullScan>=FULL_SCAN_MS);
     if(activeCursor==null||(needFull&&!activeCursor.full)){
      fullRequested=false;
      errors=0;
      activeCursor=new ScanCursor(needFull);
     }
    }
    if(activeCursor!=null&&!activeCursor.isDone()&&indexQueue.size()<128){
     activeCursor.refill(64);
    }
    IndexQueue.Item item=indexQueue.poll(System.nanoTime());
    if(item==null){
     if(activeCursor!=null&&activeCursor.isDone()){
      finishScanPass(activeCursor);
      activeCursor=null;
      didWork=true;
      continue;
     }
     if(activeCursor!=null&&!activeCursor.isDone()){
      activeCursor.refill(64);
      continue;
     }
     break;
    }
    if(!didWork){
     scanning=true;didWork=true;
     String srcName=(activeCursor!=null&&activeCursor.full)||item.fullHash()?"index.full":"index.fast";
     trace=PerfLog.background(srcName,"");
     scanSpan=PerfLog.span("index.scan");
    }
    emitQueueTelemetry();
    ProcessResult res=processQueuedItem(item);
    if(res==ProcessResult.PREEMPTED){
     indexQueue.requeue(item);
     PerfLog.event("index.preempt",0,0,1,item.priority().rank,0,"yield_to_urgent");
     continue;
    }
    if(res==ProcessResult.CHANGED||res==ProcessResult.DELETED){
     pendingCommits++;
     if(item.priority().rank<=IndexQueue.Priority.WATCHER.rank){
      long mutationWait=PerfLog.now();
      synchronized(mutations){try(var lock=PerfLog.lockSpan("mutation.lock",mutationWait)){refreshIndex();}}
      if(res==ProcessResult.CHANGED){
       long availNs=Math.max(0L,System.nanoTime()-item.enqueuedAtNanos());
       PerfLog.event("index.availability",0,availNs,1,item.priority().rank,0,item.priority().label);
      }
     }
    }
    long nowMs=System.currentTimeMillis();
    if(pendingCommits>=COMMIT_EVERY||(pendingCommits>0&&nowMs-lastCommitMs>=COMMIT_MAX_DELAY_MS)){
     flushPendingCommits();
    }
    if(activeCursor==null&&indexQueue.isEmpty()){
     flushPendingCommits();
     lastScan=System.currentTimeMillis();
    }
   }
  }catch(CancellationException e){/* shutting down */}
  catch(Exception e){error("Scan failed: "+e.getClass().getSimpleName(),e);}
  finally{
   if(pendingCommits>0&&!closing&&indexQueue.isEmpty()&&(activeCursor==null||activeCursor.isDone())){
    try{flushPendingCommits();}catch(Exception ignored){}
   }
   if(activeCursor==null&&indexQueue.isEmpty())scanning=false;
   if(scanSpan!=null){scanSpan.count(errors);scanSpan.close();}
   if(trace!=null)trace.close();
  }
 }

 private void flushPendingCommits()throws IOException{
  if(pendingCommits<=0)return;
  long mutationWait=PerfLog.now();
  synchronized(mutations){try(var mutationSpan=PerfLog.lockSpan("mutation.lock",mutationWait)){commitIndex();refreshIndex();}}
  pendingCommits=0;
  lastCommitMs=System.currentTimeMillis();
  writeIndexErrorReport();
 }

 private void emitQueueTelemetry(){
  long nowMs=System.currentTimeMillis();
  if(nowMs-lastQueueEventMs<5_000L)return;
  lastQueueEventMs=nowMs;
  PerfLog.event("index.queue",0,0,indexQueue.size(),indexQueue.urgentCount(),indexQueue.oldestAgeMs(System.nanoTime()),
      activeCursor!=null?"scanning":"queued");
 }

 private void finishScanPass(ScanCursor cursor)throws Exception{
  reconcilePass();
  if(!closing){
   lastScan=System.currentTimeMillis();
   if(cursor.full)lastFullScan=cursor.startedAt;
   if(indexQueue.consumeOverflow())scanRequested.set(true);
  }
 }
 private void reconcilePass()throws Exception{
  try(var span=PerfLog.span("history.reconcile");var watch=PerfLog.watch("history.reconcile")){reconcileHistory();}
  pruneRemovedSources();
  long mutationWait=PerfLog.now();
  synchronized(mutations){try(var mutationSpan=PerfLog.lockSpan("mutation.lock",mutationWait)){commitIndex();refreshIndex();}}
  pendingCommits=0;lastCommitMs=System.currentTimeMillis();
  writeIndexErrorReport();
  if(!closing)lastReconcile=System.currentTimeMillis();
 }
 private void pruneRemovedSources()throws Exception{
  IndexSearcher searcher=manager.acquire();
  try{
   ScoreDoc after=null;Query q=new BooleanQuery.Builder().add(new TermQuery(new Term("kind","source")),BooleanClause.Occur.SHOULD).add(new TermQuery(new Term("kind","stat")),BooleanClause.Occur.SHOULD).build();
   while(!closing){TopDocs hits=searcher.searchAfter(after,q,256);if(hits.scoreDocs.length==0)break;
    for(ScoreDoc sd:hits.scoreDocs){Document d=searcher.storedFields().document(sd.doc);String id=d.get("source");
     {long mutationWait=PerfLog.now();synchronized(mutations){try(var mutationSpan=PerfLog.lockSpan("mutation.lock",mutationWait)){String skill=d.get("skill");Path p;try{p=doc(skill,inSkill(id,skill));}catch(Exception e){p=null;}
      if(p==null||!visible(p)||!relative(p).equals(id)||(!skill.startsWith(FolderSettings.PREFIX)&&!Files.isRegularFile(skillRoot(skill).resolve("SKILL.md"),LinkOption.NOFOLLOW_LINKS))){writer.deleteDocuments(new Term("source",id));pendingCommits++;}}}}
    }after=hits.scoreDocs[hits.scoreDocs.length-1];
   }
  }finally{manager.release(searcher);}
 }

 private ProcessResult processQueuedItem(IndexQueue.Item item)throws Exception{
  if(closing)throw new CancellationException();
  Path p=item.path();
  var src=external(p);
  if(src==null&&!p.startsWith(root))return ProcessResult.UNCHANGED;
  if(Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)){
   BooleanSupplier preempt=()->item.priority().rank>=IndexQueue.Priority.NORMAL_SCAN.rank&&indexQueue.hasUrgent();
   return scanFile(p,src,item.fullHash(),preempt);
  }
  if(!Files.notExists(p,LinkOption.NOFOLLOW_LINKS))return ProcessResult.UNCHANGED;
  String id=relative(p);int slash=id.indexOf('/');if(slash<0)return ProcessResult.UNCHANGED;
  String skill=id.substring(0,slash),path=inSkill(id,skill);
  long mutationWait=PerfLog.now();
  synchronized(mutations){try(var mutationSpan=PerfLog.lockSpan("mutation.lock",mutationWait)){
   if(!Files.notExists(p,LinkOption.NOFOLLOW_LINKS))return ProcessResult.UNCHANGED;
   history.delete(skill,path,"filesystem");
   writer.deleteDocuments(new Term("source",id));
   return ProcessResult.DELETED;
  }}
 }

 private static String ext(Path p){String n=p.getFileName().toString();int i=n.lastIndexOf('.');return i<0?"":n.substring(i+1).toLowerCase(Locale.ROOT);}
 private boolean accepted(Path p,FolderSettings.Source src){
  String e=ext(p);
  if(!TEXT.contains(e)&&!BINARY.contains(e))return false;
  return src==null||src.acceptsExtension(e);
 }
 private FolderSettings.Source external(Path p){return folders.get().sources().stream().filter(s->p.startsWith(s.path())&&!s.excludes(p)).findFirst().orElse(null);}
 private String relative(Path p){var s=external(p);return s==null?root.relativize(p).toString().replace(File.separatorChar,'/'):s.id()+"/"+s.path().relativize(p).toString().replace(File.separatorChar,'/');}
 void saveSettings(String paths,boolean model)throws Exception{
  var before=folders.get().sources();synchronized(mutations){folders.save(paths,model);history.registerSources(folders.get().sources());}analysis.settingsChanged();
  if(!before.equals(folders.get().sources())){startWatcher();reconcileBeforeScan.set(true);requestScan(true);}
 }
 private Path skillRoot(String s)throws IOException{var x=folders.get().get(s);if(x!=null)return x.path();if(s.startsWith(FolderSettings.PREFIX))throw new IllegalArgumentException("FOLDER_NOT_CONNECTED");return Filesafe.resolve(root,Filesafe.skill(s));}
 private Path doc(String s,String p)throws IOException{var x=folders.get().get(s);if(x!=null){Path f=Filesafe.resolve(x.path(),p);if(x.excludes(f)||!FolderSettings.allowed(x.path().relativize(f)))throw new IllegalArgumentException("Excluded path");return f;}return Filesafe.resolve(root,Filesafe.skill(s)+"/"+p);}
 private boolean visible(Path p){try{var x=external(p);if(x!=null)return FolderSettings.safeFile(x,p)&&accepted(p,x);return p.startsWith(root)&&Filesafe.resolve(root,relative(p)).equals(p)&&Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS);}catch(Exception e){return false;}}
 private String extract(Path p)throws Exception{
  if(Files.size(p)>128L*1024*1024)throw new IllegalArgumentException("Individual document exceeds 128 MiB safety limit; split it");
  if(TEXT.contains(ext(p))&& !Set.of("html","htm").contains(ext(p))){
   if(!accepted(p,external(p)))throw new IllegalArgumentException("Unsupported file type");
   if(Files.size(p)>MAX_TEXT*4L)throw new IllegalArgumentException("Document too large; split it");
   String t;
   try{t=Files.readString(p);}catch(java.nio.charset.CharacterCodingException e){t=tika(p);} // legacy encodings such as Windows-1251: Tika detects the charset
   if(t.startsWith("\uFEFF"))t=t.substring(1);
   if(t.length()>=MAX_TEXT)throw new IllegalArgumentException("Extracted text too large; split document");return t;
  }
  if(!accepted(p,external(p)))throw new IllegalArgumentException("Unsupported file type");
  String t=tika(p);
  if(t.length()>=MAX_TEXT)throw new IllegalArgumentException("Extracted text too large; split document");return t;
 }
 private static String tika(Path p)throws Exception{Tika tika=new Tika();tika.setMaxStringLength(MAX_TEXT);return tika.parseToString(p);}
 /** Path relative to its skill folder: the same form tools accept as input. */
 private static String inSkill(String source,String skill){return source.startsWith(skill+"/")?source.substring(skill.length()+1):source;}
 void requestScan(){requestScan(false);}
 /** full=true re-hashes every file (exact check for edits that keep size and timestamp). */
 void requestScan(boolean full){
  if(full)fullRequested=true;
  scanRequested.set(true);
  wakeWorker();
 }
 private static String readSkillPreview(Path f){
  try(Reader r=Files.newBufferedReader(f)){char[] buf=new char[600];int n=r.read(buf);return n<0?"":new String(buf,0,n);}
  catch(Exception previewErr){return "[preview unavailable: "+previewErr.getClass().getSimpleName()+"]";}
 }
 private static Query parseOptionalQuery(String field,String text,org.apache.lucene.analysis.Analyzer analyzer){
  try{return new org.apache.lucene.util.QueryBuilder(analyzer).createBooleanQuery(field,text);}
  catch(Exception ignored){return null;}
 }
 private void error(String msg){error(msg,null);}
 private void error(String msg,Exception cause){
  errors++;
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
 private ProcessResult scanFile(Path p,FolderSettings.Source source,boolean full,BooleanSupplier preemptCheck)throws Exception{
  if(closing)throw new CancellationException();
  if((source==null&&(!p.startsWith(root)||root.relativize(p).getNameCount()<2))||!accepted(p,source)||!visible(p))return ProcessResult.UNCHANGED;
  String id=relative(p),s=id.substring(0,id.indexOf('/'));
  try{Filesafe.skill(s);if(source==null&&(!Files.isRegularFile(skillRoot(s).resolve("SKILL.md"),LinkOption.NOFOLLOW_LINKS)))return ProcessResult.UNCHANGED;if(source!=null&&!s.equals(source.id()))return ProcessResult.UNCHANGED;}catch(Exception e){return ProcessResult.UNCHANGED;}
  long size,mtime;Document st;String published;
  try{BasicFileAttributes at=Files.readAttributes(p,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);size=at.size();mtime=at.lastModifiedTime().toMillis();st=stat(id);published=indexedHash(id);}
  catch(Exception e){error("Index error: "+id+" ("+e.getClass().getSimpleName()+")",e);return ProcessResult.FAILED;}
  boolean same=st!=null&&st.getField("size").numericValue().longValue()==size&&st.getField("mtime").numericValue().longValue()==mtime;
  String hash=null;
  if(st!=null&&st.get("error")!=null&&st.get("failure_reason")!=null){
   String reason=st.get("failure_reason");
   if("FILE_TOO_LARGE".equals(reason)&&size>128L*1024*1024){errors++;return ProcessResult.UNCHANGED;}
   if(same&&!full){errors++;return ProcessResult.UNCHANGED;}
   if(!"RETRYABLE".equals(reason)&&st.get("failure_hash")!=null){
    try{hash=Filesafe.sha(p);}catch(IOException ignored){}
    if(Objects.equals(hash,st.get("failure_hash"))){errors++;return ProcessResult.UNCHANGED;}
   }
  }
  if(same&&!full&&(st.get("error")==null||st.get("failure_reason")!=null))return ProcessResult.UNCHANGED;
  try(var trace=PerfLog.file(PerfLog.target(id));var span=PerfLog.span("index.file");var watch=PerfLog.watch("index.file")){
   span.count(size);
   if(size>128L*1024*1024)throw new IllegalArgumentException("Individual document exceeds 128 MiB safety limit; split it");
   if(hash==null)try(var hashSpan=PerfLog.span("index.hash")){hash=Filesafe.sha(p);hashSpan.count(size);}
   return index(p,id,s,size,mtime,same&&st.get("error")==null,preemptCheck,hash);
  }
  catch(CancellationException e){throw e;}
  catch(Exception e){
   String why=e.getClass().getSimpleName(),reason=failureReason(e);
   PerfLog.sqlFailure(e);PerfLog.event("index.failure",0,0,0,0,0,why);
   error("Index error: "+id+" ("+reason+": "+why+")",e);
   long mutationWait=PerfLog.now();synchronized(mutations){try(var mutationSpan=PerfLog.lockSpan("mutation.lock",mutationWait)){
    if(Objects.equals(published,indexedHash(id))){
     writer.deleteDocuments(new Term("source",id));putStat(id,s,size,mtime,why,reason,hash);refreshIndex();
    }
   }}return ProcessResult.CHANGED;
  }
 }
 private int indexedFiles(){try{IndexSearcher s=manager.acquire();try{return s.count(new TermQuery(new Term("kind","source")));}finally{manager.release(s);}}catch(IOException e){return -1;}}
 private String indexedHash(String id)throws IOException{
  IndexSearcher s=manager.acquire();try{
   Query q=new BooleanQuery.Builder().add(new TermQuery(new Term("source",id)),BooleanClause.Occur.FILTER).add(new TermQuery(new Term("kind","source")),BooleanClause.Occur.FILTER).build();
   TopDocs hits=s.search(q,1);return hits.scoreDocs.length==0?null:s.storedFields().document(hits.scoreDocs[0].doc).get("version");
  }finally{manager.release(s);}
 }
 private int indexedCardVersion(String id)throws IOException{
  IndexSearcher s=manager.acquire();try{
   Query q=new BooleanQuery.Builder().add(new TermQuery(new Term("source",id)),BooleanClause.Occur.FILTER).add(new TermQuery(new Term("kind","source")),BooleanClause.Occur.FILTER).build();
   TopDocs hits=s.search(q,1);if(hits.scoreDocs.length==0)return 0;
   Document d=s.storedFields().document(hits.scoreDocs[0].doc);
   // A block from an older index schema never matches, so the caller rebuilds it.
   var schema=d.getField("schema");
   if(schema==null||schema.numericValue().intValue()<INDEX_SCHEMA)return 0;
   var f=d.getField("card_ver");
   return f==null?0:f.numericValue().intValue();
  }finally{manager.release(s);}
 }
 private void refreshDocumentCard(String skill,String path){
  if(closing||skill==null||path==null)return;
  try{
   Path p=doc(skill,path);
   if(visible(p))enqueueImmediate(p,IndexQueue.Priority.ARCHIVE_LARGE,true);
  }catch(Exception ignored){}
 }
 private Document stat(String id)throws IOException{
  IndexSearcher s=manager.acquire();try{TopDocs hits=s.search(new TermQuery(new Term("stat",id)),1);return hits.scoreDocs.length==0?null:s.storedFields().document(hits.scoreDocs[0].doc);}finally{manager.release(s);}
 }
 /** Caller holds mutations. Shares the "source" term, so replacing or deleting a source also drops its stat. */
 private void putStat(String id,String skill,long size,long mtime,String error)throws IOException{
  putStat(id,skill,size,mtime,error,null,null);
 }
 private void putStat(String id,String skill,long size,long mtime,String error,String reason,String hash)throws IOException{
  Document d=new Document();d.add(new StringField("stat",id,Field.Store.NO));d.add(new StringField("source",id,Field.Store.YES));d.add(new StringField("skill",skill,Field.Store.YES));
  d.add(new StringField("kind","stat",Field.Store.NO));d.add(new StoredField("size",size));d.add(new StoredField("mtime",mtime));if(error!=null){
   d.add(new StoredField("error",error));d.add(new StringField("index_error","1",Field.Store.NO));
   d.add(new StoredField("failure_reason",reason==null?"RETRYABLE":reason));
   d.add(new StoredField("failed_at",System.currentTimeMillis()));
   if(hash!=null)d.add(new StoredField("failure_hash",hash));
  }
  writer.updateDocument(new Term("stat",id),d);
 }
 static String failureReason(Throwable e){
  for(Throwable c=e;c!=null;c=c.getCause()){
   String name=c.getClass().getSimpleName(),msg=c.getMessage();
   if(name.equals("EncryptedDocumentException")||name.equals("InvalidPasswordException"))return "PASSWORD_PROTECTED";
   if(c instanceof IllegalArgumentException&&msg!=null){
    if(msg.equals("Individual document exceeds 128 MiB safety limit; split it"))return "FILE_TOO_LARGE";
    if(msg.equals("Document too large")||msg.equals("Document too large; split it")||msg.equals("Extracted text too large; split document"))return "TEXT_TOO_LARGE";
    if(msg.equals("Unsupported file type"))return "UNSUPPORTED";
   }
  }
  return "RETRYABLE";
 }
 /** Local-only report. Lucene stats persist skip decisions across normal restarts. */
 private void writeIndexErrorReport(){
  Path tmp=null;
  try{
   var report=Main.JSON.createObjectNode();var entries=report.putArray("files");
   IndexSearcher searcher=manager.acquire();
   try{
    ScoreDoc after=null;Query q=new TermQuery(new Term("index_error","1"));
    while(true){TopDocs hits=searcher.searchAfter(after,q,256);if(hits.scoreDocs.length==0)break;
     for(ScoreDoc sd:hits.scoreDocs){Document d=searcher.storedFields().document(sd.doc);var entry=entries.addObject();
      entry.put("source",d.get("source"));entry.put("reason",d.get("failure_reason"));entry.put("exception",d.get("error"));
      entry.put("size_bytes",d.getField("size").numericValue().longValue());
      entry.put("modified_ms",d.getField("mtime").numericValue().longValue());
      entry.put("failed_at_ms",d.getField("failed_at").numericValue().longValue());
     }after=hits.scoreDocs[hits.scoreDocs.length-1];
    }
   }finally{manager.release(searcher);}
   report.put("count",entries.size());
   tmp=Files.createTempFile(indexErrorReport.getParent(),"index-errors-",".tmp");
   Main.JSON.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(),report);
   try{Files.move(tmp,indexErrorReport,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);}
   catch(AtomicMoveNotSupportedException e){Files.move(tmp,indexErrorReport,StandardCopyOption.REPLACE_EXISTING);}
   writeIndexErrorLog(entries);
  }catch(Exception e){System.err.println("Cannot write local index error report ("+e.getClass().getSimpleName()+")");}
  finally{if(tmp!=null)try{Files.deleteIfExists(tmp);}catch(IOException ignored){}}
 }
 private void writeIndexErrorLog(JsonNode entries)throws IOException{
  StringBuilder log=new StringBuilder("MegaSkill - Indexing errors\n");
  log.append("Files requiring attention: ").append(entries.size()).append("\n\n");
  if(entries.isEmpty())log.append("No indexing errors recorded.\n");
  for(var entry:entries){
   String source=entry.path("source").asText(),reason=entry.path("reason").asText();
   String path=source;int slash=source.indexOf('/');
   if(slash>0)try{path=doc(source.substring(0,slash),source.substring(slash+1)).toAbsolutePath().toString();}catch(Exception ignored){}
   log.append("File: ").append(path).append('\n')
      .append("Reason: ").append(switch(reason){
       case "FILE_TOO_LARGE"->"File exceeds the 128 MiB indexing limit";
       case "PASSWORD_PROTECTED"->"Password-protected document";
       case "TEXT_TOO_LARGE"->"Extracted text exceeds the indexing limit";
       case "UNSUPPORTED"->"Unsupported file type";
       default->"Indexing failed; retry on a full scan";
      }).append(" (").append(reason).append(")\n")
      .append("Size: ").append(entry.path("size_bytes").asLong()).append(" bytes\n")
      .append("Exception: ").append(entry.path("exception").asText()).append('\n')
      .append("Failed at: ").append(java.time.Instant.ofEpochMilli(entry.path("failed_at_ms").asLong()).atZone(java.time.ZoneId.systemDefault())).append("\n\n");
  }
  log.append("Permanent errors are skipped until the file changes or a retry is explicitly requested.\n");
  Path tmp=Files.createTempFile(indexErrorLog.getParent(),"index-errors-",".tmp");
  try{
   Files.writeString(tmp,log.toString());
   try{Files.move(tmp,indexErrorLog,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);}
   catch(AtomicMoveNotSupportedException e){Files.move(tmp,indexErrorLog,StandardCopyOption.REPLACE_EXISTING);}
  }finally{Files.deleteIfExists(tmp);}
 }
 private Document base(String id,String skill,String hash,String kind){
  Document d=new Document();d.add(new StringField("source",id,Field.Store.YES));d.add(new StringField("skill",skill,Field.Store.YES));d.add(new StringField("kind",kind,Field.Store.NO));d.add(new StoredField("version",hash));return d;
 }
 /** Returns CHANGED, UNCHANGED, or PREEMPTED. Never publishes partial chunks to Lucene. */
 private ProcessResult index(Path p,String id,String skill,long size,long mtime,boolean statCurrent,BooleanSupplier preemptCheck,String hash)throws Exception{
  String path=inSkill(id,skill);
  History.Head head=history.head(skill,path);
  if(head==null&&skill.startsWith(FolderSettings.PREFIX))synchronized(mutations){
   if(visible(p)&&relative(p).equals(id)){
    var active=folders.get().sources().stream().map(FolderSettings.Source::id).collect(Collectors.toSet());
    if(history.adoptExternal(skill,path,p,active))head=history.head(skill,path);
   }
  }
  History.DocumentCard card=head==null?null:history.documentCard(head.document(),head.id());
  int cardVer=card==null?1:card.cardVersion()+1;
  if(head!=null && hash.equals(head.version()) && hash.equals(indexedHash(id)) && indexedCardVersion(id)==cardVer){
   if(statCurrent)return ProcessResult.UNCHANGED;
   long wait=PerfLog.now();
   synchronized(mutations){try(var lock=PerfLog.lockSpan("mutation.lock",wait)){
    if(!head.equals(history.head(skill,path)))return ProcessResult.UNCHANGED;
    putStat(id,skill,size,mtime,null);
   }}
   return ProcessResult.CHANGED;
  }
  if(head==null || !hash.equals(head.version())){
   String text;
   try(var span=PerfLog.span("index.extract")){text=archiveText(p);span.count(text.length());}
   long wait=PerfLog.now();
   synchronized(mutations){try(var lock=PerfLog.lockSpan("mutation.lock",wait)){
    if(!visible(p)||!hash.equals(Filesafe.sha(p))){PerfLog.event("index.race",0,0,0,0,0,"changed_during_extract");return ProcessResult.UNCHANGED;}
    head=capture(skill,p,hash,text,"scan","filesystem",null);
   }}
   card=history.documentCard(head.document(),head.id());
   cardVer=card==null?1:card.cardVersion()+1;
  }
  String docType=card!=null?card.docType():History.inferHeuristicType(path);
  List<Document> block=new ArrayList<>();
  activeDocumentId=head.document();
  try{
  try(var chunks=PerfLog.span("index.chunks")){
  Document source=base(id,skill,hash,"source");
  String firstChunk=null,lastChunk=null;
  // Ignore a local-model verdict whose "newer" document is itself explicitly marked SUPERSEDED.
  boolean cardSuperseded=card!=null&&card.supersededByDocument()!=null&&!history.explicitlySuperseded(card.supersededByDocument());
  source.add(new StoredField("revision",head.id()));
  source.add(new StoredField("card_ver",cardVer));
  source.add(new StoredField("schema",INDEX_SCHEMA));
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
    if(firstChunk==null)firstChunk=chunk;
    lastChunk=chunk;
    window.add(new History.EmbeddingInput(rows.getLong("chunk"),chunk,rows.getBytes("vector")));offsets.add(rows.getInt("pos"));
    if(window.size()==AdaptiveBatch.MAX_ITEMS){
     if(preemptCheck.getAsBoolean())return ProcessResult.PREEMPTED;
     appendChunks(cache,block,window,offsets,id,skill,hash,head,card,docType,mtime,cardSuperseded);window.clear();offsets.clear();
    }
   }
   if(!window.isEmpty()){
    if(preemptCheck.getAsBoolean())return ProcessResult.PREEMPTED;
    appendChunks(cache,block,window,offsets,id,skill,hash,head,card,docType,mtime,cardSuperseded);
   }
  }
  // An explicit "SUPERSEDED" marker written in the document wins over the local-model verdict, which may never run.
  SupersedeMarker.Marker marker=History.isSupersedeProtected(path,docType)?null:SupersedeMarker.find(firstChunk,path);
  if(marker==null&&!History.isSupersedeProtected(path,docType)&&lastChunk!=null&&lastChunk!=firstChunk)marker=SupersedeMarker.find(lastChunk,path);
  if(marker!=null){
   for(Document d:block){
    if(d.getField("superseded")==null)continue;
    d.removeFields("superseded");d.add(new StringField("superseded","1",Field.Store.YES));
    if(d.get("superseded_by")==null&&marker.target()!=null)d.add(new StoredField("superseded_by",marker.target()));
   }
  }
  if(card!=null && card.vector()!=null){
   Document cardDoc=base(id,skill,hash,"card");
   cardDoc.add(new StringField("doc_type",docType,Field.Store.YES));
   cardDoc.add(new StringField("superseded",cardSuperseded||marker!=null?"1":"0",Field.Store.YES));
   cardDoc.add(new LongPoint("modified",mtime));
   String ctxText=card.contextText();
   if(!ctxText.isBlank())cardDoc.add(new TextField("text",ctxText,Field.Store.NO));
   cardDoc.add(new KnnFloatVectorField("vector",card.vector(),VectorSimilarityFunction.DOT_PRODUCT));
   block.add(cardDoc);
  }
  chunks.count(block.size()-1);}
  // No forced fsync per file: urgent items trigger NRT refresh immediately, commits happen in batches or when idle.
  {long mutationWait=PerfLog.now();synchronized(mutations){try(var mutationSpan=PerfLog.lockSpan("mutation.lock",mutationWait)){if(!visible(p)||!hash.equals(Filesafe.sha(p))||!head.equals(history.head(skill,path))){PerfLog.event("index.race",0,0,0,0,0,"changed_before_publish");return ProcessResult.UNCHANGED;}try(var span=PerfLog.span("index.publish")){writer.updateDocuments(new Term("source",id),block);putStat(id,skill,size,mtime,null);span.count(block.size()-1);}}}}
  return ProcessResult.CHANGED;
  }finally{activeDocumentId=-1L;}
 }
 private void appendChunks(java.sql.Connection cache,List<Document> block,List<History.EmbeddingInput> window,List<Integer> offsets,
                           String id,String skill,String hash,History.Head head,History.DocumentCard card,String docType,long mtime,boolean cardSuperseded)throws Exception{
  var vectors=History.cachedBatch(cache,window,embeddings,()->closing);
  String ctxText=card==null?"":card.contextText();
  String supFlag=cardSuperseded?"1":"0";
  for(int i=0;i<window.size();i++){
   Document d=base(id,skill,hash,"chunk");
   d.add(new TextField("text",window.get(i).text(),Field.Store.YES));
   d.add(new StringField("doc_type",docType,Field.Store.YES));
   d.add(new StringField("superseded",supFlag,Field.Store.YES));
   if(card!=null && !card.topic().isBlank())d.add(new StoredField("topic",card.topic()));
   if(cardSuperseded && card.supersededByPath()!=null)d.add(new StoredField("superseded_by",card.supersededByPath()));
   if(!ctxText.isBlank())d.add(new TextField("context",ctxText,Field.Store.NO));
   d.add(new StoredField("offset",offsets.get(i)));
   d.add(new StoredField("revision",head.id()));
   d.add(new StoredField("observed_at",History.instant(head.time())));
   d.add(new LongPoint("modified",mtime));
   d.add(new StoredField("modified_ms",mtime));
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
  String path=inSkill(relative(p),skill);
  if("scan".equals(action)&&Provenance.current()==null){
   var pending=history.pending(skill,path);
   if(pending!=null&&hash.equals(pending.hash())){
    try(var scope=new Provenance.Write(Provenance.fromStored(pending.origin()),pending.event()==null?null:(ObjectNode)Main.JSON.readTree(pending.event()))){
     return history.record(skill,path,hash,text,attrs,pending.action(),pending.author(),null,restorable,searchable);
    }
   }
   if(pending!=null)history.clearPending(skill,path,pending.hash());
  }
  return history.record(skill,path,hash,text,attrs,action,author,restored,restorable,searchable);
 }
 private void recoverPending(String skill,Path p)throws Exception{
  String path=inSkill(relative(p),skill);
  var pending=history.pending(skill,path);
  if(pending==null)return;
  if(!Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)||!pending.hash().equals(Filesafe.sha(p))){
   history.clearPending(skill,path,pending.hash());return;
  }
  String text=archiveText(p);Filesafe.version(p,pending.hash());
  capture(skill,p,pending.hash(),text,"scan","filesystem",null);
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
  if(create&&Files.exists(p,LinkOption.NOFOLLOW_LINKS))throw new IllegalArgumentException("ALREADY_EXISTS");
  if(!create)beforeChange(skill,p,expected);
  String relPath=inSkill(relative(p),skill),targetHash=Filesafe.sha(text);
  var scope=Provenance.current();
  byte[] original=scope!=null&&!create?Files.readAllBytes(p):null;
  if(scope!=null)history.stageWrite(skill,relPath,targetHash,action,author,scope);
  try{Filesafe.write(p,text,create,expected);}
  catch(Exception writeError){
   if(scope!=null&&(writeError instanceof IllegalArgumentException||writeError instanceof FileAlreadyExistsException||!Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)||!targetHash.equals(Filesafe.sha(p))))history.clearPending(skill,relPath,targetHash);
   throw writeError;
  }
  String hash;
  try{
   hash=Filesafe.sha(text);
   Filesafe.version(p,hash);
  }catch(Exception prepErr){
   try{invalidate(p,IndexQueue.Priority.AGENT_WRITE);}catch(Exception ignored){}
   return Map.of("error","OUTCOME_UNKNOWN: file was written but post-write verification failed; reread document and history before retrying","skill",skill,"path",relPath,"status","OUTCOME_UNKNOWN");
  }
  try{
   var v=capture(skill,p,hash,text,action,author,restored);
   indexQueue.markActiveDir(p.getParent());
   try{invalidate(p,IndexQueue.Priority.AGENT_WRITE);}catch(Exception indexErr){
    requestScan(true);
    return Map.of("error","INDEX_PENDING: file and history updated; index refresh failed","skill",skill,"path",relPath,"version",hash,"revision",v.id(),"status","INDEX_PENDING");
   }
   return Map.of("skill",skill,"path",relPath,"version",hash,
                 "revision",v.id(),"observed_at",History.instant(v.time()),"index_pending",true);
  }catch(Exception histErr){
   if(scope!=null){
    try{
     if(history.pending(skill,relPath)==null)return Map.of("error","OUTCOME_UNKNOWN: history may have committed; reread document and history before retrying","skill",skill,"path",relPath,"status","OUTCOME_UNKNOWN");
     Filesafe.rollback(p,original,targetHash);
     history.clearPending(skill,relPath,targetHash);
     return Map.of("error","WRITE_ROLLED_BACK: revision/event recording failed; file restored","skill",skill,"path",relPath,"status","WRITE_ROLLED_BACK");
    }catch(Exception rollbackError){/* keep durable intent for recovery; do not assign a false origin */}
   }
   try{invalidate(p,IndexQueue.Priority.AGENT_WRITE);}catch(Exception ignored){}
   String diskVersion;
   try{diskVersion=Filesafe.sha(p);if(!hash.equals(diskVersion))throw new IOException("changed");}
   catch(Exception verifyErr){return Map.of("error","OUTCOME_UNKNOWN: reread document and history before retrying","skill",skill,"path",relPath,"status","OUTCOME_UNKNOWN");}
   return Map.of("error","HISTORY_PENDING: file updated on disk but history recording failed; reread document and history before retrying","skill",skill,"path",relPath,"version",diskVersion,"status","HISTORY_PENDING");
  }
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
    boolean extRow=row.skill().startsWith(FolderSettings.PREFIX);
    Path file;
    try{if(extRow){var source=folders.get().get(row.skill());if(source==null||!Files.isDirectory(source.path()))continue;}file=doc(row.skill(),row.path());}catch(IllegalArgumentException invalid){continue;}
    if(extRow?!Files.notExists(file,LinkOption.NOFOLLOW_LINKS)&&visible(file):!Files.notExists(file,LinkOption.NOFOLLOW_LINKS))continue;
    long wait=PerfLog.now();
    synchronized(mutations){try(var lock=PerfLog.lockSpan("mutation.lock",wait)){
     if(extRow?(Files.notExists(file,LinkOption.NOFOLLOW_LINKS)||!visible(file)):Files.notExists(file,LinkOption.NOFOLLOW_LINKS))history.delete(row.skill(),row.path(),"filesystem");
    }}
   }
  }
 }
 private void commitIndex()throws IOException{try(var span=PerfLog.span("lucene.commit")){writer.commit();}}
 private void refreshIndex()throws IOException{try(var span=PerfLog.span("lucene.refresh")){manager.maybeRefreshBlocking();}}
 private void invalidate(Path p,IndexQueue.Priority priority)throws Exception{
  writer.deleteDocuments(new Term("source",relative(p)));
  refreshIndex();
  enqueueImmediate(p,priority,true);
 }
 private static String arg(JsonNode a,String k){JsonNode n=a.get(k);if(n==null||!n.isTextual())throw new IllegalArgumentException("Required string: "+k);return n.asText();}
 private static int num(JsonNode a,String k,int fallback,int lo,int hi){JsonNode n=a.get(k);if(n==null)return fallback;if(!n.isIntegralNumber()||!n.canConvertToInt()||n.asInt()<lo||n.asInt()>hi)throw new IllegalArgumentException("Invalid "+k);return n.asInt();}
 private Map<String,Object> page(List<?> all,int offset,int limit){int from=Math.min(offset,all.size()),to=(int)Math.min((long)from+limit,all.size());return Map.of("items",all.subList(from,to),"total",all.size(),"next_offset",to<all.size()?to:-1);}
 private Map<String,Object> read(String skill,Path p,int offset,int limit)throws Exception{
  if(!visible(p))throw new IllegalArgumentException("NOT_FOUND");
  String hash,text;try(var span=PerfLog.span("document.read")){hash=Filesafe.sha(p);text=extract(p);span.count(text.length());}if(!hash.equals(Filesafe.sha(p))){PerfLog.event("document.race",0,0,0,0,0,"changed_during_read");throw new IllegalArgumentException("VERSION_CONFLICT");}
  String id=relative(p);
  if(!hash.equals(indexedHash(id))){
   indexQueue.markActiveDir(p.getParent());
   enqueueImmediate(p,IndexQueue.Priority.RECENT_READ,true);
  }
  int from=Math.min(offset,text.length()),to=(int)Math.min((long)from+limit,text.length());
  if(to<text.length()&&to>from&&Character.isHighSurrogate(text.charAt(to-1)))to--;
  if(to==from&&from<text.length())to=Math.min(from+2,text.length());
  return Map.of("skill",skill,"path",inSkill(id,skill),"version",hash,"text",text.substring(from,to),"next_offset",to<text.length()?to:-1,"total_chars",text.length());
 }

 /** Only this method is callable from MCP. The older operation names remain internal. */
 Object callMcp(String name,JsonNode a,boolean writable,boolean remote,Provenance.Identity identity)throws Exception{
  Main.validatePublic(name,a);
  String skill=a.path("skill").asText(null);
  if(remote&&skill!=null&&skill.startsWith(FolderSettings.PREFIX))throw new IllegalArgumentException("LOCAL_FOLDER_ONLY");
  if(skill!=null)Filesafe.skill(skill);
  ObjectNode args=(ObjectNode)a.deepCopy();
  switch(name){
   case "browse":{
    int limit=num(a,"limit",50,1,100);
    if(skill==null){
     if(a.has("prefix"))throw new IllegalArgumentException("prefix requires skill");
     var q=Main.JSON.createObjectNode().put("offset",cursor(a)).put("limit",limit);
     ObjectNode out=node(call("list_skills",q,writable,remote));
     return nextCursor(out);
    }
    requireSkill(skill);
    String prefix=a.path("prefix").asText(""),after=a.path("cursor").asText("");
    List<Map<String,Object>> rows=new ArrayList<>();
    try(var c=history.open();var q=History.sql(c,"""
      SELECT l.path,v.id,v.version,v.observed,v.provenance
      FROM live_catalog l JOIN versions v ON v.id=l.revision
      WHERE l.skill=? AND l.path>? AND substr(l.path,1,length(?))=? ORDER BY l.path LIMIT ?
      """,skill,after,prefix,prefix,limit+1);var r=q.executeQuery()){
     while(r.next())rows.add(Map.of("path",r.getString(1),"revision",r.getInt(2),"version",r.getString(3),
       "observed_at",History.instant(r.getLong(4)),"provenance",Provenance.decode(r.getString(5),r.getLong(4))));
    }
    boolean more=rows.size()>limit;if(more)rows.removeLast();
    Map<String,Object> out=new LinkedHashMap<>();out.put("skill",skill);out.put("items",rows);out.put("indexing",scanning);
    out.put("next_cursor",more?rows.getLast().get("path"):null);return out;
   }
   case "read":{
    String path=a.path("path").asText("SKILL.md");args.put("path",path);verifyExactPath(skill,path);
    if(a.has("revision"))return call("get_version",args,writable,remote);
    requireSkill(skill);
    if(skill.startsWith(FolderSettings.PREFIX)&&path.equals("SKILL.md"))return call("get_skill",Main.JSON.createObjectNode().put("skill",skill),writable,remote);
    synchronized(mutations){
     recoverPending(skill,doc(skill,path));
     Map<String,Object> result=new LinkedHashMap<>(read(skill,doc(skill,path),num(a,"offset",0,0,Integer.MAX_VALUE),num(a,"limit",16000,1,24000)));
     String hash=(String)result.get("version");
     if(skill.startsWith(FolderSettings.PREFIX)&&history.head(skill,path)==null){
      var active=folders.get().sources().stream().map(FolderSettings.Source::id).collect(Collectors.toSet());
      history.adoptExternal(skill,path,doc(skill,path),active);
     }
     beforeChange(skill,doc(skill,path),hash);
     var head=history.head(skill,path);
     if(head==null||!hash.equals(head.version()))throw new IllegalArgumentException("VERSION_CONFLICT: reread document");
     result.put("revision",head.id());result.put("provenance",history.provenance(head.id()));return result;
    }
   }
   case "search":{
    if(skill!=null)requireSkill(skill);
    int limit=num(a,"limit",10,1,20);
    boolean filtered=a.has("platform")||a.has("model")||skill==null&&a.has("prefix")||a.has("at")&&(skill==null||a.has("doc_type")||a.has("prefix"));
    Object result;
    if(filtered){
     // Exact snapshot filtering happens before ranking; never filter only the top-k results.
     for(String key:List.of("modified_after","modified_before","recency_half_life_days","max_per_document","sort","include_superseded"))
      if(a.has(key))throw new IllegalArgumentException("Option "+key+" requires a skill-scoped current search without provenance filters");
     long at=a.has("at")?History.cutoff(a):System.currentTimeMillis();
     String query=arg(a,"query");
     result=HistorySearch.search(history,embeddings,skill,query,at,queryVector(query),limit,remote,
       a.path("platform").asText(null),a.path("model").asText(null),a.path("prefix").asText(null),a.path("doc_type").asText(null));
    }else if(skill==null){
     Long after=Recency.bound(a,"modified_after"),before=Recency.bound(a,"modified_before");
     if(after!=null&&before!=null&&after>=before)throw new IllegalArgumentException("modified_after must be earlier than modified_before");
     result=search(null,arg(a,"query"),limit,a.path("doc_type").asText(null),a.path("include_superseded").asBoolean(true),a.path("prefix").asText(null),
       after,before,num(a,"recency_half_life_days",Recency.DEFAULT_HALF_LIFE_DAYS,0,Recency.MAX_HALF_LIFE_DAYS),
       num(a,"max_per_document",DEFAULT_MAX_PER_DOCUMENT,1,20),"modified".equals(a.path("sort").asText("relevance")),remote);
    }else{
     args.remove("limit");args.put("top_k",limit);
     if(args.has("prefix")){args.set("path_prefix",args.remove("prefix"));}
     result=call(a.has("at")?"search_at_date":"search_knowledge",args,writable,remote);
    }
    ObjectNode out=node(result);
    Set<Integer> revisions=new HashSet<>();for(JsonNode hit:out.path("results"))revisions.add(hit.path("revision").asInt());
    var origins=history.provenances(revisions);
    for(JsonNode hit:out.path("results")){
     ObjectNode item=(ObjectNode)hit;if(!item.has("skill"))item.put("skill",skill);
     item.set("provenance",Main.JSON.valueToTree(origins.get(item.path("revision").asInt())));
    }return out;
   }
   case "write":{
    if(!writable)throw new IllegalArgumentException("REMOTE_WRITES_DISABLED");
    if(skill.startsWith(FolderSettings.PREFIX))throw new IllegalArgumentException("READ_ONLY_FOLDER");
    String path=arg(a,"path"),mode=arg(a,"mode");doc(skill,path);
    var origin=Provenance.resolve(a,identity);
    ObjectNode event=a.has("event")?(ObjectNode)a.get("event").deepCopy():null;
    String author=origin.agentId()==null?origin.platform():origin.agentId();
    // Never let the logical author masquerade as the filesystem or local model.
    if(Set.of("filesystem","local-model").contains(author))author=origin.platform();
    synchronized(mutations){
     recoverPending(skill,doc(skill,path));
     if(mode.equals("event")){
      if(event==null||!event.has("revision")||a.has("text")||a.has("expected_version"))throw new IllegalArgumentException("event mode requires event.revision and no document text/version");
      try(var scope=new Provenance.Write(origin,null)){
       event.put("skill",skill).put("path",path).put("author",author);
       return call("record_knowledge_event",event,writable,remote);
      }
     }
     if(!a.has("text"))throw new IllegalArgumentException("Missing argument: text");
     if(!mode.equals("create")&&!a.has("expected_version"))throw new IllegalArgumentException("VERSION_REQUIRED");
     if(mode.equals("create")&&a.has("expected_version"))throw new IllegalArgumentException("create does not accept expected_version");
     if(event!=null){if(event.has("revision"))throw new IllegalArgumentException("Combined event uses the new revision");history.checkEvent(skill,event);}
     try(var scope=new Provenance.Write(origin,event)){
      var q=Main.JSON.createObjectNode().put("skill",skill).put("text",arg(a,"text")).put("author",author);
      Object result;
      if(mode.equals("create")&&path.equals("SKILL.md")&&!visible(doc(skill,path)))result=call("create_skill",q,writable,remote);
      else {
       q.put("path",path).put("mode",mode);if(a.has("expected_version"))q.set("expected_version",a.get("expected_version"));
       result=call("write_document",q,writable,remote);
      }
      ObjectNode out=node(result);
      if(out.has("revision"))out.set("provenance",Main.JSON.valueToTree(history.provenance(out.path("revision").asInt())));
      if(scope.result!=null&&out.has("revision"))out.set("event",Main.JSON.valueToTree(scope.result));
      return out;
     }
    }
   }
   case "history":{
    requireSkill(skill);
    String path=a.path("path").asText(null);if(path!=null)verifyExactPath(skill,path);
    if(a.has("from_revision")||a.has("to_revision")){
     if(path==null||!a.has("from_revision")||!a.has("to_revision"))throw new IllegalArgumentException("Comparison requires path and both revisions");
     args.remove(List.of("cursor","platform","model","idea","at","status","query"));
     return call("compare_versions",args,writable,remote);
    }
    args.remove("cursor");args.put("offset",cursor(a));args.put("limit",num(a,"limit",30,1,100));
    Object result=a.has("idea")||path==null||a.has("status")||a.has("query")?history.events(skill,args):history.list(skill,path,args);
    return nextCursor(node(result));
   }
   default:throw new IllegalArgumentException("Unknown tool");
  }
 }
 private void verifyExactPath(String skill,String path)throws Exception{
  Path input=doc(skill,path);
  if(Files.exists(input,LinkOption.NOFOLLOW_LINKS)&&!relative(input.toRealPath()).equals(skill+"/"+path))throw new IllegalArgumentException("Use exact document path returned by browse");
 }
 private void requireSkill(String skill)throws Exception{
  if(skill==null)throw new IllegalArgumentException("Required string: skill");
  Path sr=skillRoot(skill);
  if(!skill.startsWith(FolderSettings.PREFIX)&&(!visible(doc(skill,"SKILL.md"))||!sr.toRealPath().getFileName().toString().equals(skill)))throw new IllegalArgumentException("SKILL_NOT_FOUND");
 }
 private static ObjectNode node(Object value){return (ObjectNode)Main.JSON.valueToTree(value);}
 private static ObjectNode nextCursor(ObjectNode out){int next=out.path("next_offset").asInt(-1);if(next<0)out.putNull("next_cursor");else out.put("next_cursor",Integer.toString(next));return out;}
 private static int cursor(JsonNode a){try{int n=Integer.parseInt(a.path("cursor").asText("0"));if(n<0)throw new NumberFormatException();return n;}catch(NumberFormatException e){throw new IllegalArgumentException("INVALID_CURSOR");}}
 Object call(String name,JsonNode a,boolean writable)throws Exception{return call(name,a,writable,false);}
 Object callRemote(String name,JsonNode a,boolean writable)throws Exception{return call(name,a,writable,true);}
 private Object call(String name,JsonNode a,boolean writable,boolean remote)throws Exception{try(var watch=PerfLog.watch("request."+PerfLog.toolName(name))){
  Main.validate(name,a);
  if(remote&&a.path("skill").asText().startsWith(FolderSettings.PREFIX))throw new IllegalArgumentException("LOCAL_FOLDER_ONLY");
  switch(name){
   case "get_status":return Map.ofEntries(Map.entry("indexing",scanning),Map.entry("last_scan_ms",lastScan),Map.entry("last_full_scan_ms",lastFullScan),Map.entry("last_reconcile_ms",lastReconcile),Map.entry("historical_index",temporal==null?"Exact fallback":temporal.status()),Map.entry("indexed_files",indexedFiles()),Map.entry("embedding_model","multilingual-e5-small"),Map.entry("remote_write_enabled",writable),Map.entry("watching",watching()),Map.entry("local_analysis",remote?"Local only":analysis.status()),Map.entry("document_cards",history.cardStats()),Map.entry("adaptive_batch",embeddings.adaptiveStatus()),Map.entry("index_queue",indexQueue.size()),Map.entry("diagnostics",PerfLog.status()));
   case "list_skills":{
    List<Map<String,String>> items=new ArrayList<>();try(var paths=Files.list(root)){for(Path p:paths.sorted().toList()){
     try{String s=Filesafe.skill(p.getFileName().toString());if(s.startsWith(FolderSettings.PREFIX))continue;Path f=doc(s,"SKILL.md");if(visible(f)){
      String snippet=readSkillPreview(f);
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
   case "search_knowledge"->{
    Long after=Recency.bound(a,"modified_after"),before=Recency.bound(a,"modified_before");
    if(after!=null&&before!=null&&after>=before)throw new IllegalArgumentException("modified_after must be earlier than modified_before");
    yield search(s,arg(a,"query"),num(a,"top_k",10,1,20),a.path("doc_type").asText(null),a.path("include_superseded").asBoolean(true),a.path("path_prefix").asText(null),
        after,before,num(a,"recency_half_life_days",Recency.DEFAULT_HALF_LIFE_DAYS,0,Recency.MAX_HALF_LIFE_DAYS),
        num(a,"max_per_document",DEFAULT_MAX_PER_DOCUMENT,1,20),"modified".equals(a.path("sort").asText("relevance")));
   }
   case "get_knowledge_map"->history.knowledgeMap(s,a.path("prefix").asText(null),a.path("doc_type").asText(null),num(a,"max_groups",15,1,50),num(a,"docs_per_group",3,1,10));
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
    else PerfLog.event("temporal.retrieval",0,0,0,0,0,"exact_fallback");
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
      String path=inSkill(relative(p),s);
      History.Head v;
      try{v=history.delete(s,path,author);}
      catch(Exception histErr){
       try{invalidate(p,IndexQueue.Priority.AGENT_WRITE);}catch(Exception indexErr){requestScan(true);}
       yield Map.of("error","HISTORY_PENDING: file deleted on disk but history recording failed; reread document and history before retrying","skill",s,"path",path,"status","HISTORY_PENDING");
      }
      try{invalidate(p,IndexQueue.Priority.AGENT_WRITE);}catch(Exception indexErr){requestScan(true);yield Map.of("error","INDEX_PENDING: file deleted and history updated; index refresh failed","skill",s,"path",path,"version",v.version(),"revision",v.id(),"status","INDEX_PENDING");}
      yield Map.of("skill",s,"deleted",path,"version",v.version(),"revision",v.id(),
                   "observed_at",History.instant(v.time()),"index_pending",true);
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
  return search(skill,text,k,null,true,null,null,null,Recency.DEFAULT_HALF_LIFE_DAYS,DEFAULT_MAX_PER_DOCUMENT,false);
 }
 private static Query buildFilter(String skill,String kind,String docType,boolean includeSuperseded,String pathPrefix,Long modifiedAfter,Long modifiedBefore,boolean remote){
  BooleanQuery.Builder b=new BooleanQuery.Builder().add(new TermQuery(new Term("kind",kind)),BooleanClause.Occur.FILTER);
  if(skill!=null)b.add(new TermQuery(new Term("skill",skill)),BooleanClause.Occur.FILTER);
  else if(remote)b.add(new PrefixQuery(new Term("skill",FolderSettings.PREFIX)),BooleanClause.Occur.MUST_NOT);
  if(docType!=null&&!docType.isBlank())b.add(new TermQuery(new Term("doc_type",docType)),BooleanClause.Occur.FILTER);
  if(!includeSuperseded)b.add(new TermQuery(new Term("superseded","1")),BooleanClause.Occur.MUST_NOT);
  if(pathPrefix!=null&&!pathPrefix.isBlank()){
   String norm=pathPrefix.strip().replace('\\','/');
   while(norm.startsWith("/"))norm=norm.substring(1);
   if(!norm.isEmpty())b.add(new PrefixQuery(new Term("source",skill+"/"+norm)),BooleanClause.Occur.FILTER);
  }
  // after is inclusive, before is exclusive.
  if(modifiedAfter!=null||modifiedBefore!=null)b.add(LongPoint.newRangeQuery("modified",modifiedAfter==null?Long.MIN_VALUE:modifiedAfter,
      modifiedBefore==null?Long.MAX_VALUE:modifiedBefore-1),BooleanClause.Occur.FILTER);
  return b.build();
 }
 private Object search(String skill,String text,int k,String docType,boolean includeSuperseded,String pathPrefix,
                       Long modifiedAfter,Long modifiedBefore,int halfLifeDays,int maxPerDocument,boolean newestFirst)throws Exception{
  return search(skill,text,k,docType,includeSuperseded,pathPrefix,modifiedAfter,modifiedBefore,halfLifeDays,maxPerDocument,newestFirst,false);
 }
 private Object search(String skill,String text,int k,String docType,boolean includeSuperseded,String pathPrefix,
                       Long modifiedAfter,Long modifiedBefore,int halfLifeDays,int maxPerDocument,boolean newestFirst,boolean remote)throws Exception{
  float[] vector=queryVector(text);
  Query chunkFilter=buildFilter(skill,"chunk",docType,includeSuperseded,pathPrefix,modifiedAfter,modifiedBefore,remote);
  Query cardFilter=buildFilter(skill,"card",docType,includeSuperseded,pathPrefix,modifiedAfter,modifiedBefore,remote);
  long now=System.currentTimeMillis();
  IndexSearcher s=manager.acquire();
  try{
   int n=Math.min(80,k*4);
   Query terms=parseOptionalQuery("text",text,queryAnalyzer);
   Query ctxTerms=parseOptionalQuery("context",text,queryAnalyzer);
   boolean hasTerms=terms!=null&&!(terms instanceof BooleanQuery b&&b.clauses().isEmpty());
   Query textOrCtx=null;
   if(hasTerms||ctxTerms!=null){
    BooleanQuery.Builder tc=new BooleanQuery.Builder();
    if(hasTerms)tc.add(terms,BooleanClause.Occur.SHOULD);
    if(ctxTerms!=null&&!(ctxTerms instanceof BooleanQuery cb&&cb.clauses().isEmpty()))tc.add(new BoostQuery(ctxTerms,0.8f),BooleanClause.Occur.SHOULD);
    textOrCtx=tc.build();
   }
   // Superseded versions are retrieved in their own, smaller candidate pool: many near-identical old revisions of a
   // document must not push the current one out of the dense/BM25 candidate lists before attenuation is applied.
   List<Query> pools=new ArrayList<>();List<Integer> sizes=new ArrayList<>();
   if(includeSuperseded){
    pools.add(new BooleanQuery.Builder().add(chunkFilter,BooleanClause.Occur.FILTER).add(new TermQuery(new Term("superseded","1")),BooleanClause.Occur.MUST_NOT).build());sizes.add(n);
    pools.add(new BooleanQuery.Builder().add(chunkFilter,BooleanClause.Occur.FILTER).add(new TermQuery(new Term("superseded","1")),BooleanClause.Occur.FILTER).build());sizes.add(Math.max(k,n/2));
   }else{pools.add(chunkFilter);sizes.add(n);}
   List<TopDocs> lists=new ArrayList<>();List<String> kinds=new ArrayList<>();
   for(int pi=0;pi<pools.size();pi++){
    Query pool=pools.get(pi);int size=sizes.get(pi);
    try(var span=PerfLog.span("search.vector")){TopDocs dense=s.search(new KnnFloatVectorQuery("vector",vector,size,pool),size);span.count(dense.scoreDocs.length);lists.add(dense);kinds.add("semantic");}
    if(textOrCtx!=null)try(var span=PerfLog.span("search.bm25")){
     TopDocs sparse=s.search(new BooleanQuery.Builder().add(pool,BooleanClause.Occur.FILTER).add(textOrCtx,BooleanClause.Occur.MUST).build(),size);
     span.count(sparse.scoreDocs.length);lists.add(sparse);kinds.add("keyword");
    }
   }
   Map<String,Double> cardBoost=new HashMap<>();
   try(var span=PerfLog.span("search.card")){
    Query activeCards=new BooleanQuery.Builder().add(cardFilter,BooleanClause.Occur.FILTER).add(new TermQuery(new Term("superseded","1")),BooleanClause.Occur.MUST_NOT).build();
    TopDocs cardHits=s.search(new KnnFloatVectorQuery("vector",vector,Math.min(30,k*3),activeCards),Math.min(30,k*3));
    for(int ci=0;ci<cardHits.scoreDocs.length;ci++){
     String src=s.storedFields().document(cardHits.scoreDocs[ci].doc).get("source");
     if(src!=null)cardBoost.merge(src,0.25/(1.0+ci*0.15),Math::max);
    }
    span.count(cardHits.scoreDocs.length);
   }
   try(var span=PerfLog.span("search.fusion")){
   Map<Integer,Double> rank=new HashMap<>();Map<Integer,List<String>> matched=new HashMap<>();
   for(int li=0;li<lists.size();li++){TopDocs hits=lists.get(li);String how=kinds.get(li);int i=0;for(ScoreDoc d:hits.scoreDocs){rank.merge(d.doc,1.0/(60+ ++i),Double::sum);matched.computeIfAbsent(d.doc,x->new ArrayList<>()).add(how);}}
   Map<Integer,Document> loadedDocs=new HashMap<>();
   for(var entry:rank.entrySet()){
    Document d=s.storedFields().document(entry.getKey());
    loadedDocs.put(entry.getKey(),d);
    double mult=1.0+cardBoost.getOrDefault(d.get("source"),0.0);
    String dtype=d.get("doc_type");
    if(docType==null&&dtype!=null){
     if(Set.of("spec","note","paper").contains(dtype))mult*=1.05;
     else if(Set.of("book","log","archive").contains(dtype))mult*=0.92;
    }
    if("1".equals(d.get("superseded")))mult*=0.65;
    var modified=d.getField("modified_ms");
    if(modified!=null)mult*=Recency.multiplier(modified.numericValue().longValue(),now,halfLifeDays);
    entry.setValue(entry.getValue()*mult);
   }
   List<Map<String,Object>> results=new ArrayList<>();
   // At most maxPerDocument chunks per file, so one long or chatty document does not fill the whole result list.
   Map<String,Integer> perDocument=new HashMap<>();
   for(var hit:rank.entrySet().stream().sorted(Map.Entry.<Integer,Double>comparingByValue().reversed()).toList()){
    if(results.size()>=k)break;
    Document d=loadedDocs.get(hit.getKey());
    if(perDocument.merge(d.get("source"),1,Integer::sum)>maxPerDocument)continue;
    Map<String,Object> item=new LinkedHashMap<>();
    item.put("skill",d.get("skill"));item.put("path",inSkill(d.get("source"),d.get("skill")));
    item.put("version",d.get("version"));
    item.put("revision",d.getField("revision").numericValue());
    item.put("observed_at",d.get("observed_at"));
    if(d.getField("modified_ms")!=null)item.put("modified_at",History.instant(d.getField("modified_ms").numericValue().longValue()));
    item.put("offset",d.getField("offset").numericValue());
    item.put("text",d.get("text"));
    item.put("rrf_score",hit.getValue());
    item.put("matched_by",matched.get(hit.getKey()));
    if(d.get("doc_type")!=null)item.put("doc_type",d.get("doc_type"));
    if(d.get("topic")!=null)item.put("topic",d.get("topic"));
    if(d.get("superseded_by")!=null)item.put("superseded_by",d.get("superseded_by"));
    results.add(item);
   }
   // sort=modified: the relevance-selected results, newest file first (stable for equal or unknown times).
   if(newestFirst)results.sort(Comparator.comparing((Map<String,Object> r)->Objects.toString(r.get("modified_at"),"")).reversed());
   span.count(results.size());return Map.of("skill",skill==null?"":skill,"results",results,"indexing",scanning);
   }
  }finally{manager.release(s);}
 }
 public void close()throws Exception{closing=true;analysis.close();WatchService w=watcher;if(w!=null)try{w.close();}catch(IOException ignored){}worker.shutdown();if(!worker.awaitTermination(30,TimeUnit.SECONDS)){System.err.println("Indexing did not stop within 30 s; index left for recovery on next start");return;}if(temporal!=null)temporal.close();history.close();manager.close();writer.close();directory.close();analyzer.close();queryAnalyzer.close();embeddings.close();}
}
