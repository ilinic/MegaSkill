package win.megaskill;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.apache.lucene.document.*;
import org.apache.lucene.index.*;
import org.apache.lucene.queryparser.classic.QueryParser;
import org.apache.lucene.search.*;
import org.apache.lucene.store.*;

/**
 * Rebuildable historical index. Each distinct document/chunk pair gets one vector,
 * with a union of validity intervals, not one copy per revision. The durable history
 * remains authoritative. Incomplete scopes use exact HistorySearch.
 */
final class TemporalIndex implements AutoCloseable {
    private static final class YieldException extends RuntimeException {}

    private final History history;
    private final Embedder model;
    private final Analyzer indexAnalyzer=new StandardAnalyzer(),queryAnalyzer;
    private final Directory dir;
    private final IndexWriter writer;
    private final SearcherManager manager;
    private final BooleanSupplier urgentLiveBusy;
    private final BooleanSupplier backgroundScanning;
    private final Supplier<List<String>> activeFolders;
    private final LongPredicate skipDocument;
    private final Object publication=new Object();
    private final ScheduledExecutorService worker=Executors.newSingleThreadScheduledExecutor(r->{
        Thread t=new Thread(r,"megaskill-temporal");t.setDaemon(true);t.setPriority(Thread.MIN_PRIORITY);return t;
    });
    private volatile boolean closing;
    private volatile String status="Pending";
    private volatile long retryAt;
    private long lastCooperativeAt;
    private long lastDepthSampleAt;
    private long completedTotal;
    private long ackedTotal;

    TemporalIndex(Path home,Path root,History h,Embedder model,Analyzer queryAnalyzer,
                  BooleanSupplier urgentLiveBusy,Supplier<List<String>> activeFolders)throws Exception{
        this(home,root,h,model,queryAnalyzer,urgentLiveBusy,()->false,activeFolders,id->false);
    }

    TemporalIndex(Path home,Path root,History h,Embedder model,Analyzer queryAnalyzer,
                  BooleanSupplier urgentLiveBusy,BooleanSupplier backgroundScanning,
                  Supplier<List<String>> activeFolders)throws Exception{
        this(home,root,h,model,queryAnalyzer,urgentLiveBusy,backgroundScanning,activeFolders,id->false);
    }

    TemporalIndex(Path home,Path root,History h,Embedder model,Analyzer queryAnalyzer,
                  BooleanSupplier urgentLiveBusy,BooleanSupplier backgroundScanning,
                  Supplier<List<String>> activeFolders,LongPredicate skipDocument)throws Exception{
        history=h;this.model=model;this.queryAnalyzer=queryAnalyzer;
        this.urgentLiveBusy=urgentLiveBusy;this.backgroundScanning=backgroundScanning;
        this.activeFolders=activeFolders;this.skipDocument=skipDocument!=null?skipDocument:id->false;
        Path path=Files.createDirectories(home.resolve("temporal-index").resolve(Filesafe.sha(root.toString()+"|"+History.MODEL+"|interval-v1")));
        dir=FSDirectory.open(path);
        boolean rebuild=!DirectoryReader.indexExists(dir);
        writer=new IndexWriter(dir,new IndexWriterConfig(indexAnalyzer).setRAMBufferSizeMB(32));
        try{
            if(rebuild){TemporalStore.rebuild(history);writer.commit();}
            manager=new SearcherManager(writer,new SearcherFactory());
        }catch(Exception e){writer.close();dir.close();indexAnalyzer.close();throw e;}
        worker.scheduleWithFixedDelay(this::sync,1,1,TimeUnit.SECONDS);
    }

    String status(){return status;}
    boolean ready(String skill)throws SQLException{
        long wait=PerfLog.now();synchronized(publication){try(var span=PerfLog.lockSpan("temporal.publication.lock",wait)){return TemporalStore.ready(history,skill);}}
    }
    private void check(){if(closing)throw new CancellationException();}

    private String deferReason(){
        if(model.waitingForeground()>0)return "foreground_waiting";
        if(model.underResourcePressure())return "resource_pressure";
        return "urgent_live_busy";
    }

    void sync(){
        if(closing)return;
        if(urgentLiveBusy.getAsBoolean()){
            PerfLog.event("temporal.deferred",0,0,1,0,0,deferReason());
            return;
        }
        long nowMs=System.currentTimeMillis();
        if(nowMs<retryAt){
            PerfLog.event("temporal.deferred",0,0,1,0,0,"retry_backoff");
            return;
        }
        boolean liveScanning=backgroundScanning.getAsBoolean();
        if(liveScanning&&nowMs-lastCooperativeAt<2_000L)return;
        if(liveScanning)lastCooperativeAt=nowMs;

        int maxJobs=liveScanning?4:32;
        long budgetNs=liveScanning?500_000_000L:2_000_000_000L;

        try(var trace=PerfLog.background("index.temporal","");var batch=PerfLog.span("temporal.batch");var watch=PerfLog.watch("temporal.batch")){
            var jobs=TemporalStore.jobs(history,activeFolders.get(),maxJobs);
            PerfLog.event("temporal.jobs",0,0,jobs.size(),0,0,jobs.size()==maxJobs?"batch_limit":"fetched");
            if(nowMs-lastDepthSampleAt>=30_000L){
                lastDepthSampleAt=nowMs;
                long depth=TemporalStore.queueCount(history);
                PerfLog.event("temporal.queue.depth",0,0,depth,completedTotal,ackedTotal,status);
            }
            if(jobs.isEmpty()){
                status=liveScanning?"Catching up":"Up to date";
                return;
            }
            status=liveScanning?"Catching up":"Indexing";
            List<TemporalStore.Job> completed=new ArrayList<>();
            long start=System.nanoTime();
            boolean yielded=false;
            try{
                for(var job:jobs){
                    check();
                    if(urgentLiveBusy.getAsBoolean()){yielded=true;break;}
                    if(skipDocument.test(job.document()))continue;
                    List<Document> docs;
                    try(var file=PerfLog.file(PerfLog.target(Long.toString(job.document())));var span=PerfLog.span("temporal.document");var operation=PerfLog.watch("temporal.document")){
                        docs=build(job,liveScanning);
                        span.count(docs.size());
                    }
                    Term key=new Term("document",Long.toString(job.document()));
                    if(docs.isEmpty())writer.deleteDocuments(key);else writer.updateDocuments(key,docs);
                    completed.add(job);
                    if(System.nanoTime()-start>budgetNs)break;
                }
            }catch(YieldException y){
                yielded=true;
            }
            if(yielded)PerfLog.event("temporal.deferred",0,0,1,0,0,deferReason());
            batch.count(completed.size());
            if(!completed.isEmpty()){
                long wait=PerfLog.now();
                synchronized(publication){try(var lock=PerfLog.lockSpan("temporal.publication.lock",wait)){
                    try(var span=PerfLog.span("temporal.lucene.commit")){writer.commit();}
                    try(var span=PerfLog.span("temporal.lucene.refresh")){manager.maybeRefreshBlocking();}
                    // Commit before acknowledging: an interrupted publication is safe to replay.
                    TemporalStore.acknowledge(history,completed);
                }}
                completedTotal+=completed.size();
                ackedTotal+=completed.size();
                PerfLog.event("temporal.ack",0,0,completed.size(),0,0,liveScanning?"cooperative":"idle");
            }
        }catch(CancellationException e){/* shutdown */}
        catch(Exception e){
            PerfLog.sqlFailure(e);
            PerfLog.event("temporal.failure",0,0,0,0,0,e.getClass().getSimpleName());
            status="Retry pending";
            retryAt=System.currentTimeMillis()+30_000;
            System.err.println("Historical index retry ("+e.getClass().getSimpleName()+")");
        }
    }

    private static void range(Document d,long from,long through){d.add(new LongRange("valid",new long[]{from},new long[]{through}));}
    private List<Document> build(TemporalStore.Job job,boolean yieldable)throws Exception{
        List<Document> docs=new ArrayList<>();
        List<History.EmbeddingInput> window=new ArrayList<>(AdaptiveBatch.MAX_ITEMS);
        List<Document> pending=new ArrayList<>(AdaptiveBatch.MAX_ITEMS);
        try(var c=history.open();var cache=history.open();
            var p=History.sql(c,"""
                WITH intervals AS (
                  SELECT id,observed AS start,lead(observed) OVER(ORDER BY observed,id) AS next,deleted
                  FROM versions WHERE document=?
                )
                SELECT vc.chunk,ch.body,i.start,coalesce(i.next-1,9223372036854775807) AS stop,e.vector
                FROM intervals i JOIN version_chunks vc ON vc.revision=i.id AND vc.original=0
                JOIN chunks ch ON ch.id=vc.chunk LEFT JOIN embeddings e ON e.chunk=vc.chunk AND e.model=?
                WHERE i.deleted=0 GROUP BY vc.chunk,i.start,i.next ORDER BY vc.chunk,i.start
                """,job.document(),History.MODEL);var r=p.executeQuery()){
            long chunk=-1,from=0,to=-1;
            Document doc=null;
            while(r.next()){
                check();
                long id=r.getLong("chunk"),start=r.getLong("start"),stop=r.getLong("stop");
                if(stop<start)continue;
                if(id!=chunk){
                    if(doc!=null){range(doc,from,to);docs.add(doc);}
                    chunk=id;doc=null;
                    String body=r.getString("body");
                    if(body.isBlank())continue;
                    byte[] bytes=r.getBytes("vector");
                    doc=new Document();
                    doc.add(new StringField("document",Long.toString(job.document()),Field.Store.NO));
                    doc.add(new StringField("skill",job.skill(),Field.Store.NO));
                    doc.add(new StoredField("document_id",job.document()));
                    doc.add(new StoredField("chunk_id",id));
                    doc.add(new TextField("text",body,Field.Store.NO));
                    pending.add(doc);window.add(new History.EmbeddingInput(id,body,bytes));
                    if(window.size()==AdaptiveBatch.MAX_ITEMS){
                        if(yieldable&&urgentLiveBusy.getAsBoolean())throw new YieldException();
                        attachVectors(cache,window,pending);window.clear();pending.clear();
                    }
                    from=start;to=stop;
                }else if(doc!=null){
                    if(to==Long.MAX_VALUE||start<=to+1)to=Math.max(to,stop);
                    else{range(doc,from,to);from=start;to=stop;}
                }
            }
            if(doc!=null){range(doc,from,to);docs.add(doc);}
            if(!window.isEmpty()){
                if(yieldable&&urgentLiveBusy.getAsBoolean())throw new YieldException();
                attachVectors(cache,window,pending);
            }
        }
        return docs;
    }

    private void attachVectors(Connection cache,List<History.EmbeddingInput> window,List<Document> docs)throws Exception{
        var vectors=History.cachedBatch(cache,window,model,()->closing);
        for(int i=0;i<docs.size();i++)docs.get(i).add(new KnnFloatVectorField("vector",vectors.get(i),VectorSimilarityFunction.DOT_PRODUCT));
    }

    /** Returns null while the scope is dirty. No incomplete results are advertised as authoritative. */
    Object search(String skill,String text,long at,float[] vector,int k)throws Exception{try(var span=PerfLog.span("temporal.search");var watch=PerfLog.watch("temporal.search")){
        IndexSearcher s;
        long wait=PerfLog.now();synchronized(publication){try(var lock=PerfLog.lockSpan("temporal.publication.lock",wait)){
            if(closing||!TemporalStore.ready(history,skill)){
                PerfLog.event("temporal.retrieval",0,0,0,0,0,"exact_fallback");
                return null;
            }
            s=manager.acquire();
        }}
        try{
            Query filter=new BooleanQuery.Builder()
                .add(new TermQuery(new Term("skill",skill)),BooleanClause.Occur.FILTER)
                .add(LongRange.newIntersectsQuery("valid",new long[]{at},new long[]{at}),BooleanClause.Occur.FILTER).build();
            int n=Math.min(80,k*4);
            TopDocs dense=s.search(new KnnFloatVectorQuery("vector",vector,n,filter),n);
            Query terms=new QueryParser("text",queryAnalyzer).parse(QueryParser.escape(text));
            boolean hasTerms=terms!=null&&!(terms instanceof BooleanQuery b&&b.clauses().isEmpty());
            TopDocs sparse=hasTerms?s.search(new BooleanQuery.Builder().add(filter,BooleanClause.Occur.FILTER).add(terms,BooleanClause.Occur.MUST).build(),n)
                :new TopDocs(new TotalHits(0,TotalHits.Relation.EQUAL_TO),new ScoreDoc[0]);
            Map<Integer,Double> ranks=new HashMap<>();Map<Integer,List<String>> matched=new HashMap<>();
            int j=0;
            for(TopDocs hits:List.of(dense,sparse)){
                String how=j++==0?"semantic":"keyword";int i=0;
                for(ScoreDoc d:hits.scoreDocs){ranks.merge(d.doc,1.0/(60+ ++i),Double::sum);matched.computeIfAbsent(d.doc,x->new ArrayList<>()).add(how);}
            }
            List<Map<String,Object>> results=new ArrayList<>();
            // Resolve exact revision and position from the authoritative time line.
            try(var c=history.open();var p=c.prepareStatement("""
                SELECT d.path,v.id,v.version,v.observed,vc.pos,ch.body
                FROM documents d JOIN versions v ON v.id=(
                  SELECT id FROM versions WHERE document=d.id AND observed<=? ORDER BY observed DESC,id DESC LIMIT 1
                )
                JOIN version_chunks vc ON vc.revision=v.id AND vc.original=0
                JOIN chunks ch ON ch.id=vc.chunk
                WHERE d.id=? AND d.skill=? AND vc.chunk=? AND v.deleted=0 ORDER BY vc.pos LIMIT 1
                """)){
                c.setAutoCommit(false);
                for(var hit:ranks.entrySet().stream().sorted(Map.Entry.<Integer,Double>comparingByValue().reversed()).limit(k).toList()){
                    Document d=s.storedFields().document(hit.getKey());
                    p.setLong(1,at);p.setLong(2,d.getField("document_id").numericValue().longValue());p.setString(3,skill);
                    p.setLong(4,d.getField("chunk_id").numericValue().longValue());
                    try(var r=p.executeQuery()){
                        if(!r.next())continue;
                        results.add(Map.of("path",r.getString("path"),"version",r.getString("version"),"revision",r.getInt("id"),
                            "observed_at",History.instant(r.getLong("observed")),"offset",r.getInt("pos"),"text",r.getString("body"),
                            "rrf_score",hit.getValue(),"matched_by",matched.get(hit.getKey())));
                    }
                    if(results.size()>=k)break;
                }
                c.commit();
            }
            PerfLog.event("temporal.retrieval",0,0,results.size(),0,0,"temporal_ann");
            return Map.of("skill",skill,"at",History.instant(at),"results",results,"retrieval_mode","temporal_ann","approximate",true);
        }finally{manager.release(s);}
    }}

    @Override public void close()throws Exception{
        closing=true;worker.shutdown();
        if(!worker.awaitTermination(30,TimeUnit.SECONDS))throw new IllegalStateException("Historical index worker still stopping");
        manager.close();writer.close();dir.close();indexAnalyzer.close();
    }
}
