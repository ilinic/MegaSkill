package win.megaskill;

import java.util.*;
import java.util.regex.Pattern;
import org.apache.lucene.util.VectorUtil;

/** Exact vector scan of the requested snapshot + FTS5 BM25. No old revisions enter live Lucene. */
final class HistorySearch {
    private static final Pattern WORD=Pattern.compile("[\\p{L}\\p{N}]+");
    private static final String SNAPSHOT="""
        WITH selected AS (
          SELECT d.skill,d.path,v.id,v.observed,v.version,vc.pos,vc.chunk,v.provenance
          FROM documents d JOIN versions v ON v.document=d.id
          JOIN version_chunks vc ON vc.revision=v.id AND vc.original=0
          WHERE (? IS NULL OR d.skill=?) AND (?=0 OR d.skill NOT LIKE 'folder-%')
            AND (? IS NULL OR json_extract(v.provenance,'$.platform')=?)
            AND (? IS NULL OR json_extract(v.provenance,'$.model')=?)
            AND (? IS NULL OR substr(d.path,1,length(?))=?)
            AND (? IS NULL OR coalesce((SELECT doc_type FROM document_cards WHERE revision=v.id),heuristic_type(d.path))=?)
            AND v.observed<=? AND v.deleted=0 AND v.id=(
            SELECT id FROM versions WHERE document=d.id AND observed<=?
            ORDER BY observed DESC,id DESC LIMIT 1
          )
        )
        """;
    private record Key(int revision,int offset) {}
    private record Hit(Key key,String skill,String path,String version,long observed,String text,float score) {}
    private static Hit hit(java.sql.ResultSet r,float score) throws Exception {
        return new Hit(new Key(r.getInt("id"),r.getInt("pos")),r.getString("skill"),r.getString("path"),
            r.getString("version"),r.getLong("observed"),r.getString("body"),score);
    }

    static Object search(History store,Embedder model,String skill,String query,long at,float[] vector,int k) throws Exception {
        return search(store,model,skill,query,at,vector,k,false,null,null,null,null);
    }
    static Object search(History store,Embedder model,String skill,String query,long at,float[] vector,int k,
                         boolean remote,String platform,String sourceModel,String prefix,String docType) throws Exception {try(var span=PerfLog.span("history.search.exact");var watch=PerfLog.watch("history.search.exact")){
        int window=Math.min(k*4,80);
        Comparator<Hit> order=Comparator.comparingDouble(Hit::score)
            .thenComparingInt(h->h.key.revision).thenComparingInt(h->h.key.offset);
        PriorityQueue<Hit> best=new PriorityQueue<>(order);
        List<Hit> words=new ArrayList<>();
        String terms=WORD.matcher(query).results().map(m->"\""+m.group()+"\"").distinct().limit(64)
            .collect(java.util.stream.Collectors.joining(" OR "));
        // One read snapshot. Cache misses (e.g. a brief intermediate edit) are filled via a separate WAL connection.
        try(var c=store.open();var cache=store.open()){
            org.sqlite.Function.create(c,"heuristic_type",new org.sqlite.Function(){
                protected void xFunc()throws java.sql.SQLException{result(History.inferHeuristicType(value_text(0)));}
            });
            c.setAutoCommit(false);
            if(!terms.isEmpty()) {
                try(var p=History.sql(c,SNAPSHOT+"""
                    SELECT s.*,terms.body FROM terms JOIN selected s ON s.chunk=terms.rowid
                    WHERE terms MATCH ? ORDER BY rank,s.id DESC,s.pos LIMIT ?
                    """,skill,skill,remote?1:0,platform,platform,sourceModel,sourceModel,prefix,prefix,prefix,docType,docType,at,at,terms,window);var r=p.executeQuery()){
                    while(r.next()) words.add(hit(r,0));
                }
            }
            try(var p=History.sql(c,SNAPSHOT+"""
                SELECT s.*,ch.body,e.vector FROM selected s JOIN chunks ch ON s.chunk=ch.id
                LEFT JOIN embeddings e ON e.chunk=s.chunk AND e.model=?
                """,skill,skill,remote?1:0,platform,platform,sourceModel,sourceModel,prefix,prefix,prefix,docType,docType,at,at,History.MODEL);var r=p.executeQuery()){
                while(r.next()){
                    byte[] bytes=r.getBytes("vector");
                    float[] value;
                    if(bytes!=null){PerfLog.cache(true);value=History.decode(bytes);}
                    else {
                        String body=r.getString("body");
                        if(body.isBlank())continue;
                        value=History.cached(cache,r.getLong("chunk"),body,model);
                    }
                    float score=VectorUtil.dotProduct(vector,value);
                    if(best.size()<window || best.peek().score<=score) {
                        best.add(hit(r,score));
                        if(best.size()>window)best.remove();
                    }
                }
            }
            try(var commit=PerfLog.span("sqlite.commit")){c.commit();}
        }
        Map<Key,Hit> hits=new LinkedHashMap<>();
        Map<Key,Double> scores=new HashMap<>();
        Map<Key,List<String>> matches=new HashMap<>();
        List<Hit> dense=best.stream().sorted(order.reversed()).toList();
        for(var ranked:List.of(dense,words)){
            int i=0;
            for(Hit h:ranked) {
                hits.put(h.key,h);
                scores.merge(h.key,1.0/(60+ ++i),Double::sum);
                matches.computeIfAbsent(h.key,key->new ArrayList<>()).add(ranked==dense?"semantic":"keyword");
            }
        }
        var results=hits.values().stream().sorted(Comparator.<Hit>comparingDouble(h->scores.get(h.key)).reversed())
            .limit(k).map(h->Map.of("skill",h.skill,"path",h.path,"revision",h.key.revision,"version",h.version,
                "observed_at",History.instant(h.observed),"offset",h.key.offset,"text",h.text,
                "rrf_score",scores.get(h.key),"matched_by",matches.get(h.key))).toList();
        return Map.of("skill",skill==null?"":skill,"at",History.instant(at),"results",results,"retrieval_mode","exact_history","approximate",false);
    }catch(Exception e){PerfLog.sqlFailure(e);throw e;}}
}
