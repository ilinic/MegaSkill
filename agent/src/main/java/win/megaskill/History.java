package win.megaskill;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.*;
import java.time.*;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.function.ToIntFunction;

/** Durable history scoped to one library. Independent of the disposable Lucene index. */
final class History implements AutoCloseable {
    private final String url;
    private final Connection writer;
    private final ExternalIdentity externalIdentity;
    private final ToIntFunction<String> tokens;
    static final String MODEL = Embedder.REV + ":passage:mean-l2-v1:" + Embedder.DIM;

    History(Path home, Path root, ToIntFunction<String> tokens) throws Exception {
        this.tokens = tokens;
        Path dir = Files.createDirectories(home.resolve("history"));
        if (dir.toRealPath().startsWith(root)) throw new IllegalArgumentException("Keep history outside the library");
        url = "jdbc:sqlite:" + dir.resolve(Filesafe.sha(root.toString()) + ".sqlite").toAbsolutePath();
        writer = open();
        try (Statement st = writer.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("CREATE TABLE IF NOT EXISTS documents(id INTEGER PRIMARY KEY, skill TEXT NOT NULL, path TEXT NOT NULL, UNIQUE(skill,path))");
            st.execute("""
                CREATE TABLE IF NOT EXISTS versions(
                  id INTEGER PRIMARY KEY, document INTEGER NOT NULL REFERENCES documents(id),
                  version TEXT NOT NULL, observed INTEGER NOT NULL, created INTEGER, modified INTEGER,
                  action TEXT NOT NULL, author TEXT NOT NULL, restored_from INTEGER REFERENCES versions(id),
                  restorable INTEGER NOT NULL, chars INTEGER NOT NULL, deleted INTEGER NOT NULL)
                """);
            st.execute("CREATE INDEX IF NOT EXISTS timeline ON versions(document,observed DESC,id DESC)");
            st.execute("CREATE TABLE IF NOT EXISTS chunks(id INTEGER PRIMARY KEY, sha TEXT UNIQUE NOT NULL, body TEXT NOT NULL)");
            st.execute("""
                CREATE TABLE IF NOT EXISTS version_chunks(
                  revision INTEGER REFERENCES versions(id), pos INTEGER, chunk INTEGER NOT NULL REFERENCES chunks(id),
                  original INTEGER NOT NULL, PRIMARY KEY(revision,original,pos)) WITHOUT ROWID
                """);
            st.execute("CREATE VIRTUAL TABLE IF NOT EXISTS terms USING fts5(body,content=chunks,content_rowid=id)");
            st.execute("""
                CREATE TRIGGER IF NOT EXISTS chunk_added AFTER INSERT ON chunks BEGIN
                  INSERT INTO terms(rowid,body) VALUES(new.id,new.body);
                END
                """);
            st.execute("""
                CREATE TABLE IF NOT EXISTS embeddings(
                  chunk INTEGER REFERENCES chunks(id), model TEXT, vector BLOB NOT NULL,
                  PRIMARY KEY(chunk,model)) WITHOUT ROWID
                """);
            st.execute("""
                CREATE TABLE IF NOT EXISTS knowledge_events(
                  id INTEGER PRIMARY KEY, skill TEXT NOT NULL, idea TEXT NOT NULL, observed INTEGER NOT NULL,
                  status TEXT NOT NULL, note TEXT NOT NULL, author TEXT NOT NULL, revision INTEGER REFERENCES versions(id),
                  previous TEXT NOT NULL, version TEXT NOT NULL UNIQUE)
                """);
            st.execute("CREATE INDEX IF NOT EXISTS idea_time ON knowledge_events(skill,idea,id DESC)");
            st.execute("CREATE TABLE IF NOT EXISTS analysis_done(revision INTEGER NOT NULL REFERENCES versions(id), chunk INTEGER NOT NULL REFERENCES chunks(id), PRIMARY KEY(revision,chunk)) WITHOUT ROWID");
            st.execute("CREATE TABLE IF NOT EXISTS analysis_candidates(revision INTEGER NOT NULL REFERENCES versions(id), chunk INTEGER NOT NULL REFERENCES chunks(id), idea TEXT NOT NULL, PRIMARY KEY(revision,chunk)) WITHOUT ROWID");
            st.execute("CREATE TABLE IF NOT EXISTS analysis_retry(revision INTEGER NOT NULL REFERENCES versions(id), chunk INTEGER NOT NULL REFERENCES chunks(id), attempts INTEGER NOT NULL, retry_at INTEGER NOT NULL, PRIMARY KEY(revision,chunk)) WITHOUT ROWID");
            st.execute("""
                CREATE TABLE IF NOT EXISTS document_cards(
                  document INTEGER PRIMARY KEY REFERENCES documents(id),
                  revision INTEGER NOT NULL REFERENCES versions(id),
                  card_version INTEGER NOT NULL DEFAULT 1,
                  doc_type TEXT NOT NULL,
                  topic TEXT NOT NULL,
                  summary TEXT NOT NULL,
                  terms TEXT NOT NULL,
                  context_header TEXT NOT NULL,
                  vector BLOB,
                  superseded_by_document INTEGER REFERENCES documents(id),
                  superseded_by_path TEXT,
                  superseded_reason TEXT,
                  updated INTEGER NOT NULL)
                """);
            st.execute("CREATE INDEX IF NOT EXISTS card_active ON document_cards(revision,superseded_by_document)");
            st.execute("""
                CREATE TABLE IF NOT EXISTS document_card_retry(
                  document INTEGER PRIMARY KEY REFERENCES documents(id),
                  revision INTEGER NOT NULL REFERENCES versions(id),
                  attempts INTEGER NOT NULL,
                  retry_at INTEGER NOT NULL)
                """);
            cleanupFalseSuperseded(writer);
        } catch(Exception e) { writer.close(); throw e; }
        try{Provenance.migrate(writer);Catalog.init(writer);externalIdentity=new ExternalIdentity(writer);TemporalStore.init(writer);clearSupersededByMarked(writer);}catch(Exception e){writer.close();throw e;}
    }

    /**
     * True when the document's current text carries an explicit SUPERSEDED marker (SupersedeMarker) in its first or
     * last chunk. Such a document is itself obsolete, so it must never count as the newer version of another document.
     */
    boolean explicitlySuperseded(long document)throws SQLException {
        try(var c=open()){return explicitlySuperseded(c,document);}
    }
    private static boolean explicitlySuperseded(Connection c,long document)throws SQLException {
        int revision;String path;
        try(var p=sql(c,"SELECT revision,path FROM live_catalog WHERE document=?",document);var r=p.executeQuery()){
            if(!r.next())return false;
            revision=r.getInt(1);path=r.getString(2);
        }
        for(String order:List.of("ASC","DESC")){
            try(var p=sql(c,"SELECT ch.body FROM version_chunks vc JOIN chunks ch ON vc.chunk=ch.id WHERE vc.revision=? AND vc.original=0 AND trim(ch.body)<>'' ORDER BY vc.pos "+order+" LIMIT 1",revision);
                var r=p.executeQuery()){
                if(r.next()&&SupersedeMarker.find(r.getString(1),path)!=null)return true;
            }
        }
        return false;
    }
    /** Local-model verdicts naming an explicitly superseded document as the replacement are false; clear them. */
    private static void clearSupersededByMarked(Connection c)throws SQLException {
        List<long[]> marks=new ArrayList<>();
        try(var p=sql(c,"SELECT document,superseded_by_document FROM document_cards WHERE superseded_by_document IS NOT NULL");var r=p.executeQuery()){
            while(r.next())marks.add(new long[]{r.getLong(1),r.getLong(2)});
        }
        long now=System.currentTimeMillis();
        for(long[] m:marks){
            if(explicitlySuperseded(c,m[1]))
                update(c,"UPDATE document_cards SET superseded_by_document=NULL,superseded_by_path=NULL,superseded_reason=NULL,card_version=card_version+1,updated=? WHERE document=?",now,m[0]);
        }
    }

    Connection open() throws SQLException {try(var timing=PerfLog.span("sqlite.open")){
        Connection c = DriverManager.getConnection(url);
        try (Statement st = c.createStatement()) {
            st.execute("PRAGMA foreign_keys=ON");
            st.execute("PRAGMA busy_timeout=5000");
        } catch(SQLException e) { c.close(); throw e; }
        return c;
    }}

    static PreparedStatement sql(Connection c, String query, Object... args) throws SQLException {
        PreparedStatement p = c.prepareStatement(query);
        try {
            for (int i=0; i<args.length; i++) p.setObject(i+1,args[i]);
            return p;
        } catch(SQLException e) { p.close(); throw e; }
    }

    private static void update(Connection c, String query, Object... args) throws SQLException {
        try (var p = sql(c,query,args);var timing=PerfLog.span("sqlite.update")) { p.executeUpdate(); }
    }
    private static long scalar(Connection c, String query, Object... args) throws SQLException {
        try (var p=sql(c,query,args); var r=p.executeQuery()) {
            if (!r.next()) throw new IllegalStateException("Missing history record");
            return r.getLong(1);
        }
    }
    static String instant(long ms) { return Instant.ofEpochMilli(ms).toString(); }
    static long cutoff(JsonNode a) {
        if (!a.has("at")) return Long.MAX_VALUE;
        try { return Instant.parse(a.get("at").asText()).toEpochMilli(); }
        catch(DateTimeParseException | ArithmeticException e) { throw new IllegalArgumentException("Invalid at: use an ISO-8601 timestamp with timezone"); }
    }

    record Head(int id, long document, String version, boolean deleted, long time) {}
    private static Head head(Connection c, String skill, String path) throws SQLException {
        try (var p=sql(c,"""
            SELECT v.id,d.id,version,deleted,observed FROM documents d JOIN versions v ON v.document=d.id
            WHERE skill=? AND path=? ORDER BY observed DESC,v.id DESC LIMIT 1
            """,skill,path); var r=p.executeQuery()) {
            return r.next()?new Head(r.getInt(1),r.getLong(2),r.getString(3),r.getBoolean(4),r.getLong(5)):null;
        }
    }
    Head head(String skill,String path) throws SQLException {long waiting=PerfLog.now();synchronized(this){try(var timing=PerfLog.lockSpan("sqlite.head.lock",waiting)){ return head(writer,skill,path); }}}
    void registerSources(List<FolderSettings.Source> sources)throws SQLException{long waiting=PerfLog.now();synchronized(this){try(var timing=PerfLog.lockSpan("sqlite.registerSources.lock",waiting)){externalIdentity.register(sources);}}}
    boolean adoptExternal(String skill,String path,Path absolute,Set<String> active)throws SQLException{long waiting=PerfLog.now();synchronized(this){try(var timing=PerfLog.lockSpan("sqlite.adoptExternal.lock",waiting)){return externalIdentity.adopt(skill,path,absolute,active);}}}

    record Source(long id,String skill,String path) {}
    List<Source> liveAfter(long after) throws SQLException {long waiting=PerfLog.now();synchronized(this){try(var timing=PerfLog.lockSpan("sqlite.liveAfter.lock",waiting)){
        List<Source> rows=new ArrayList<>();
        try (var p=sql(writer,"""
            SELECT id,skill,path FROM documents d WHERE id>? AND
            (SELECT deleted FROM versions WHERE document=d.id ORDER BY observed DESC,id DESC LIMIT 1)=0
            ORDER BY id LIMIT 256
            """,after); var r=p.executeQuery()) {
            while(r.next()) rows.add(new Source(r.getLong(1),r.getString(2),r.getString(3)));
        }
        return rows;
    }}}

    // Paragraph breaks are stable anchors. Every character (including CRLF) belongs to exactly one piece.
    record Piece(int pos,String text,String sha) {}
    List<Piece> split(String text) throws Exception {try(var timing=PerfLog.span("history.split")){
        List<Piece> pieces=new ArrayList<>();
        for (int start=0; start<text.length();) {
            int end=Math.min(start+1400,text.length());
            // Bound fragment count for large logs, generated tables and whitespace-heavy files.
            int minChars=text.length()>64*1024?320:2;
            for(int i=start+minChars-1; i<end; i++) {
                if(text.charAt(i)=='\n' && (text.charAt(i-1)=='\n' ||
                    i>start+1 && text.charAt(i-1)=='\r' && text.charAt(i-2)=='\n')) {
                    String prefix=text.substring(start,i+1).strip();
                    if(prefix.startsWith("#") && prefix.indexOf('\n')<0 && i+1<end) continue;
                    end=i+1;
                    break;
                }
            }
            if(end<text.length() && Character.isHighSurrogate(text.charAt(end-1))) end--;
            while(tokens.applyAsInt("passage: "+text.substring(start,end))>512) {
                end=start+(end-start)*3/4;
                if(end>start && Character.isHighSurrogate(text.charAt(end-1))) end--;
                if(end<=start) throw new IllegalStateException("Token split failed");
            }
            String part=text.substring(start,end);
            pieces.add(new Piece(start,part,Filesafe.sha(part)));
            start=end;
        }
        timing.count(pieces.size());return pieces;
    }}

    // All document changes enter under Knowledge.mutations. A failed manifest never becomes a partial revision.
    Head record(String skill,String path,String hash,String text,BasicFileAttributes attrs,
                             String action,String author,Integer restoredFrom,boolean restorable) throws Exception {
        return record(skill,path,hash,text,attrs,action,author,restoredFrom,restorable,text);
    }
    Head record(String skill,String path,String hash,String text,BasicFileAttributes attrs,
                             String action,String author,Integer restoredFrom,boolean restorable,String searchable) throws Exception {long waiting=PerfLog.now();synchronized(this){try(var timing=PerfLog.lockSpan("sqlite.record.lock",waiting)){
        Head prev=head(skill,path);
        boolean deleted=text==null;
        if(deleted && (prev==null || prev.deleted)) return prev;
        if(!deleted && prev!=null && !prev.deleted && hash.equals(prev.version) && restoredFrom==null) {
            if(Provenance.current()==null||"scan".equals(action))return prev;
            writer.setAutoCommit(false);
            try{addLinkedEvent(skill,path,prev.id,action,author);clearPendingInTransaction(skill,path,hash,action);writer.commit();}
            catch(Exception e){writer.rollback();throw e;}finally{writer.setAutoCommit(true);}
            return prev;
        }
        if(deleted) hash=Filesafe.sha("deleted\n"+skill+"\n"+path+"\n"+prev.id+"\n"+prev.version);
        long observed=Math.max(System.currentTimeMillis(),prev==null?0:prev.time+1);
        List<Piece> parts=deleted ? List.of() : split(searchable);
        List<Piece> original=Objects.equals(text,searchable) ? List.of() : split(text);
        try(var tx=PerfLog.span("sqlite.revision.transaction")){
        tx.count(parts.size()+original.size());
        writer.setAutoCommit(false);
        try {
            update(writer,"INSERT OR IGNORE INTO documents(skill,path) VALUES(?,?)",skill,path);
            long doc=scalar(writer,"SELECT id FROM documents WHERE skill=? AND path=?",skill,path);
            update(writer,"""
                INSERT INTO versions(document,version,observed,created,modified,action,author,restored_from,restorable,chars,deleted,provenance)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                """,doc,hash,observed,attrs==null?null:attrs.creationTime().toMillis(),
                attrs==null?null:attrs.lastModifiedTime().toMillis(),action,author,restoredFrom,
                restorable?1:0,deleted?0:text.length(),deleted?1:0,Provenance.revision(action,author).json(observed));
            int revision=Math.toIntExact(scalar(writer,"SELECT last_insert_rowid()"));
            try(var insert=writer.prepareStatement("INSERT OR IGNORE INTO chunks(sha,body) VALUES(?,?)");
                var link=writer.prepareStatement("INSERT INTO version_chunks VALUES(?,?,(SELECT id FROM chunks WHERE sha=?),?)")) {
                addParts(insert,link,revision,parts,0);
                addParts(insert,link,revision,original,1);
            }
            addLinkedEvent(skill,path,revision,action,author);
            clearPendingInTransaction(skill,path,hash,action);
            try(var commit=PerfLog.span("sqlite.commit")){writer.commit();}
            return new Head(revision,doc,hash,deleted,observed);
        } catch(Exception e) { PerfLog.sqlFailure(e);try(var rollback=PerfLog.span("sqlite.rollback")){writer.rollback();}throw e; }
        finally { writer.setAutoCommit(true); }}
    }}}
    record Pending(String skill,String path,String hash,String action,String author,String origin,String event){}
    void stageWrite(String skill,String path,String hash,String action,String author,Provenance.Write w)throws Exception{
        synchronized(this){update(writer,"INSERT INTO pending_mcp_writes(skill,path,hash,action,author,origin,event) VALUES(?,?,?,?,?,?,?)",
          skill,path,hash,action,author,w.origin.json(System.currentTimeMillis()),w.event==null?null:Main.JSON.writeValueAsString(w.event));}
    }
    List<Pending> pendingWrites()throws Exception{
        List<Pending> out=new ArrayList<>();
        try(var c=open();var p=sql(c,"SELECT * FROM pending_mcp_writes");var r=p.executeQuery()){while(r.next())out.add(new Pending(r.getString("skill"),r.getString("path"),r.getString("hash"),r.getString("action"),r.getString("author"),r.getString("origin"),r.getString("event")));}
        return out;
    }
    Pending pending(String skill,String path)throws Exception{
        try(var c=open();var p=sql(c,"SELECT * FROM pending_mcp_writes WHERE skill=? AND path=?",skill,path);var r=p.executeQuery()){
          return r.next()?new Pending(r.getString("skill"),r.getString("path"),r.getString("hash"),r.getString("action"),r.getString("author"),r.getString("origin"),r.getString("event")):null;
        }
    }
    void clearPending(String skill,String path,String hash)throws Exception{
        synchronized(this){update(writer,"DELETE FROM pending_mcp_writes WHERE skill=? AND path=? AND hash=?",skill,path,hash);}
    }
    private void clearPendingInTransaction(String skill,String path,String hash,String action)throws SQLException{
        if(Provenance.current()!=null&&!"scan".equals(action))update(writer,"DELETE FROM pending_mcp_writes WHERE skill=? AND path=? AND hash=?",skill,path,hash);
    }
    private void addLinkedEvent(String skill,String path,int revision,String action,String author)throws Exception {
        var w=Provenance.current();
        if(w!=null&&w.event!=null&&!"scan".equals(action)&&!"filesystem".equals(author)){
            var event=w.event.deepCopy().put("path",path).put("revision",revision);
            w.result=addEvent(skill,event);
        }
    }
    Map<String,Object> provenance(int revision)throws Exception{
        try(var c=open();var p=sql(c,"SELECT provenance,observed FROM versions WHERE id=?",revision);var r=p.executeQuery()){
            if(!r.next())throw new IllegalArgumentException("REVISION_NOT_FOUND");
            return Provenance.decode(r.getString(1),r.getLong(2));
        }
    }
    Map<Integer,Map<String,Object>> provenances(Set<Integer> revisions)throws Exception{
        Map<Integer,Map<String,Object>> result=new HashMap<>();
        if(revisions.isEmpty())return result;
        try(var c=open();var p=c.prepareStatement("SELECT provenance,observed FROM versions WHERE id=?")){
            for(int id:revisions){p.setInt(1,id);try(var r=p.executeQuery()){
                if(!r.next())throw new IllegalArgumentException("REVISION_NOT_FOUND");
                result.put(id,Provenance.decode(r.getString(1),r.getLong(2)));
            }}
        }
        return result;
    }
    private static Map<String,Object> provenance(ResultSet r)throws Exception{
        return Provenance.decode(r.getString("provenance"),r.getLong("observed"));
    }
    private static void addParts(PreparedStatement insert, PreparedStatement link, int revision,
                                 List<Piece> pieces,int original) throws SQLException {try(var timing=PerfLog.span("sqlite.chunk.batch")){timing.count(pieces.size());
        for(Piece part:pieces) {
            insert.setString(1,part.sha); insert.setString(2,part.text); insert.executeUpdate();
            link.setInt(1,revision); link.setInt(2,part.pos); link.setString(3,part.sha);
            link.setInt(4,original); link.executeUpdate();
        }
    }}
    Head delete(String skill,String path,String author) throws Exception {
        return record(skill,path,null,null,null,"delete",author,null,false);
    }

    record Revision(int id,String hash,boolean deleted,boolean restorable,String text) {}
    static Revision revision(Connection c,String skill,String path,int id) throws Exception {
        String hash; boolean deleted,restorable; int chars;
        try(var p=sql(c,"""
            SELECT version,deleted,restorable,chars FROM versions v JOIN documents d ON d.id=v.document
            WHERE d.skill=? AND d.path=? AND v.id=?
            """,skill,path,id); var r=p.executeQuery()){
            if(!r.next()) throw new IllegalArgumentException("REVISION_NOT_FOUND");
            hash=r.getString(1); deleted=r.getBoolean(2); restorable=r.getBoolean(3); chars=r.getInt(4);
        }
        StringBuilder text=new StringBuilder(chars);
        try(var p=sql(c,"""
            SELECT pos,body,sha FROM version_chunks vc JOIN chunks c ON vc.chunk=c.id
            WHERE revision=? AND original=(SELECT max(original) FROM version_chunks WHERE revision=?) ORDER BY pos
            """,id,id); var r=p.executeQuery()) {
            while(r.next()) {
                String part=r.getString(2);
                if(r.getInt(1)!=text.length() || !Filesafe.sha(part).equals(r.getString(3))) throw new IllegalStateException("Damaged history chunk");
                text.append(part);
            }
        }
        String value=text.toString();
        if(chars!=value.length() || restorable&&!hash.equals(Filesafe.sha(value))) throw new IllegalStateException("Damaged revision");
        return new Revision(id,hash,deleted,restorable,value);
    }
    Revision revision(String skill,String path,int id) throws Exception {
        try(var c=open()) { return revision(c,skill,path,id); }
    }

    static String slice(String s,int offset,int limit) {
        int start=Math.min(offset,s.length());
        if(start<s.length() && Character.isLowSurrogate(s.charAt(start))) throw new IllegalArgumentException("Offset splits a character");
        int end=start+Math.min(limit,s.length()-start);
        if(end<s.length() && Character.isHighSurrogate(s.charAt(end-1))) end+=(end-start==1?1:-1);
        return s.substring(start,end);
    }
    Object get(String skill,String path,JsonNode a) throws Exception {
        Revision v=revision(skill,path,a.get("revision").asInt());
        int offset=a.path("offset").asInt(0);
        String page=slice(v.text,offset,a.path("limit").asInt(16000));
        int next=offset+page.length();
        return Map.of("skill",skill,"path",path,"revision",v.id,"version",v.hash,"deleted",v.deleted,
            "restorable",v.restorable,"text",page,"next_offset",next<v.text.length()?next:-1,"total_chars",v.text.length(),"provenance",provenance(v.id));
    }

    Object compare(String skill,String path,JsonNode a) throws Exception {
        Revision left=revision(skill,path,a.get("from_revision").asInt());
        Revision right=revision(skill,path,a.get("to_revision").asInt());
        String x=left.text,y=right.text;
        int start=0, tails=0, min=Math.min(x.length(),y.length());
        while(start<min && x.charAt(start)==y.charAt(start)) start++;
        if(start>0 && Character.isHighSurrogate(x.charAt(start-1))) start--;
        while(tails<min-start && x.charAt(x.length()-tails-1)==y.charAt(y.length()-tails-1)) tails++;
        if(tails>0 && Character.isLowSurrogate(x.charAt(x.length()-tails))) tails--;
        String removed=x.substring(start,x.length()-tails),added=y.substring(start,y.length()-tails);
        int limit=a.path("limit").asInt(4000);
        return Map.ofEntries(Map.entry("skill",skill),Map.entry("path",path),Map.entry("from_revision",left.id),
            Map.entry("to_revision",right.id),Map.entry("from_deleted",left.deleted),Map.entry("to_deleted",right.deleted),
            Map.entry("start_offset",start),Map.entry("removed_chars",removed.length()),Map.entry("added_chars",added.length()),
            Map.entry("removed",slice(removed,0,limit)),Map.entry("added",slice(added,0,limit)),
            Map.entry("truncated",Math.max(removed.length(),added.length())>limit),Map.entry("from_provenance",provenance(left.id)),Map.entry("to_provenance",provenance(right.id)));
    }

    Object list(String skill, String path, JsonNode a) throws Exception {
        int offset=a.path("offset").asInt(0),limit=a.path("limit").asInt(30);
        List<Object> items=new ArrayList<>();
        try(var c=open(); var p=sql(c,"""
            SELECT v.*,d.path FROM versions v JOIN documents d ON d.id=v.document
            WHERE skill=? AND (? IS NULL OR path=?) AND observed<=?
                AND (? IS NULL OR json_extract(v.provenance,'$.platform')=?)
                AND (? IS NULL OR json_extract(v.provenance,'$.model')=?)
                ORDER BY observed DESC,v.id DESC LIMIT ? OFFSET ?
            """,skill,path,path,cutoff(a),a.path("platform").asText(null),a.path("platform").asText(null),
            a.path("model").asText(null),a.path("model").asText(null),limit+1,offset); var r=p.executeQuery()) {
            while(r.next()) {
                Map<String,Object> row=new LinkedHashMap<>();
                row.put("path",r.getString("path"));row.put("revision",r.getInt("id"));row.put("version",r.getString("version"));row.put("provenance",provenance(r));
                row.put("observed_at",instant(r.getLong("observed")));
                if(!r.getBoolean("deleted")) {
                    row.put("created_at",instant(r.getLong("created")));
                    row.put("modified_at",instant(r.getLong("modified")));
                }
                row.put("action",r.getString("action")); row.put("author",r.getString("author"));
                row.put("total_chars",r.getInt("chars")); row.put("deleted",r.getBoolean("deleted"));
                row.put("restorable",r.getBoolean("restorable"));
                if(r.getObject("restored_from")!=null) row.put("restored_from",r.getInt("restored_from"));
                items.add(row);
            }
        }
        return Map.of("skill",skill,"path",path==null?"":path,"items",items.subList(0,Math.min(items.size(),limit)),
            "next_offset",items.size()>limit?offset+limit:-1);
    }

    void checkEvent(String skill,JsonNode event)throws Exception{
        synchronized(this){
            String now="new";
            try(var p=sql(writer,"SELECT version FROM knowledge_events WHERE skill=? AND idea=? ORDER BY id DESC LIMIT 1",skill,event.path("idea").asText());var r=p.executeQuery()){if(r.next())now=r.getString(1);}
            if(!now.equals(event.path("expected_version").asText()))throw new IllegalArgumentException("VERSION_CONFLICT: reread idea history");
            if(event.path("idea").asText().isBlank()||event.path("note").asText().isBlank())throw new IllegalArgumentException("Blank event field");
        }
    }
    // Event streams survive document edits. Compare-and-swap on the last event prevents lost decisions.
    Object addEvent(String skill,JsonNode a) throws Exception {long waiting=PerfLog.now();synchronized(this){try(var timing=PerfLog.lockSpan("sqlite.addEvent.lock",waiting)){
        String idea=a.get("idea").asText(), status=a.get("status").asText(), note=a.get("note").asText();
        String previous="new",author=a.path("author").asText("mcp");
        if(idea.isBlank()||note.isBlank()||author.isBlank()) throw new IllegalArgumentException("Blank event field");
        long now=System.currentTimeMillis();
        try(var p=sql(writer,"SELECT version,observed FROM knowledge_events WHERE skill=? AND idea=? ORDER BY id DESC LIMIT 1",skill,idea);
            var r=p.executeQuery()) {
            if(r.next()) { previous=r.getString(1); now=Math.max(now,r.getLong(2)+1); }
        }
        if(!previous.equals(a.get("expected_version").asText())) throw new IllegalArgumentException("VERSION_CONFLICT: reread idea history");
        Integer source=null;
        if(a.has("revision")!=a.has("path")) throw new IllegalArgumentException("Supply both source path and revision");
        if(a.has("revision")) {
            source=a.get("revision").asInt();
            try(var p=sql(writer,"SELECT observed FROM versions v JOIN documents d ON v.document=d.id WHERE skill=? AND path=? AND v.id=? AND deleted=0",
                           skill,a.get("path").asText(),source); var r=p.executeQuery()) {
                if(!r.next()) throw new IllegalArgumentException("REVISION_NOT_FOUND");
                now=Math.max(now,r.getLong(1));
            }
        }
        String version=Filesafe.sha(Main.JSON.writeValueAsString(Arrays.asList(skill,idea,previous,now,status,note,author,source)));
        update(writer,"INSERT INTO knowledge_events(skill,idea,observed,status,note,author,revision,previous,version,provenance) VALUES(?,?,?,?,?,?,?,?,?,?)",
            skill,idea,now,status,note,author,source,previous,version,Provenance.event(author).json(now));
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("skill",skill);result.put("idea",idea);result.put("version",version);result.put("status",status);
        result.put("event_id",scalar(writer,"SELECT last_insert_rowid()"));result.put("observed_at",instant(now));result.put("provenance",Provenance.event(author).at(now));
        if(source!=null){result.put("revision",source);result.put("path",a.get("path").asText());}
        return result;
    }}}

    Object events(String skill,JsonNode a) throws Exception {
        int offset=a.path("offset").asInt(0),limit=a.path("limit").asInt(20);
        List<Object> items=new ArrayList<>();
        String mode=a.path("mode").asText("all");
        String filter=switch(mode) {
            case "current" -> " AND e.id=latest AND e.status NOT IN ('rejected','obsolete','archived')";
            case "historical" -> " AND (e.id<>latest OR e.status IN ('rejected','obsolete','archived'))";
            case "research" -> " AND e.status IN ('hypothesis','experiment','partial','verified','rejected')";
            default -> "";
        };
        try(var c=open(); var p=sql(c,"""
            WITH scoped AS (
              SELECT *,max(id) OVER (PARTITION BY skill,idea) latest,
                     max(CASE WHEN status='verified' THEN observed END) OVER (PARTITION BY skill,idea ORDER BY id) verified
              FROM knowledge_events e0
              WHERE (skill=? OR (? LIKE 'folder-%' AND EXISTS(
                SELECT 1 FROM versions v0 JOIN documents d0 ON d0.id=v0.document
                WHERE v0.id=e0.revision AND d0.skill=?
              ))) AND observed<=? AND (? IS NULL OR idea=?)
            )
            SELECT e.*,d.path FROM scoped e LEFT JOIN versions v ON e.revision=v.id
            LEFT JOIN documents d ON d.id=v.document
            WHERE (? IS NULL OR e.status=?) AND (? IS NULL OR instr(e.note,?)>0 OR instr(e.idea,?)>0)
              AND (? IS NULL OR d.path=?)
              AND (? IS NULL OR json_extract(e.provenance,'$.platform')=?)
              AND (? IS NULL OR json_extract(e.provenance,'$.model')=?)
            """+filter+" ORDER BY e.id DESC LIMIT ? OFFSET ?",skill,skill,skill,cutoff(a),
            a.path("idea").asText(null),a.path("idea").asText(null),a.path("status").asText(null),a.path("status").asText(null),
            a.path("query").asText(null),a.path("query").asText(null),a.path("query").asText(null),
            a.path("path").asText(null),a.path("path").asText(null),
            a.path("platform").asText(null),a.path("platform").asText(null),
            a.path("model").asText(null),a.path("model").asText(null),limit+1,offset);
            var r=p.executeQuery()){
            while(r.next()) {
                Map<String,Object> row=new LinkedHashMap<>();
                for(String field:List.of("idea","status","note","author","version","previous")) row.put(field,r.getString(field));
                row.put("event_id",r.getLong("id"));
                if(!skill.equals(r.getString("skill")))row.put("original_skill",r.getString("skill"));
                row.put("observed_at",instant(r.getLong("observed")));row.put("provenance",provenance(r));
                if(r.getObject("verified")!=null) row.put("last_verified_at",instant(r.getLong("verified")));
                row.put("latest",r.getInt("id")==r.getInt("latest"));
                if(r.getObject("revision")!=null) {row.put("revision",r.getInt("revision"));row.put("path",r.getString("path"));}
                items.add(row);
            }
        }
        return Map.of("skill",skill,"items",items.subList(0,Math.min(items.size(),limit)),
            "next_offset",items.size()>limit?offset+limit:-1);
    }
    record AnalysisJob(int revision,long chunk,String skill,String path,String body) {}
    AnalysisJob nextAnalysis(List<String> activeFolders)throws Exception {
        // The live catalog is the durable queue, prioritizing managed skills and newest revisions.
        String allowed="lc.skill NOT LIKE 'folder-%'";
        if(!activeFolders.isEmpty())allowed+=" OR lc.skill IN ("+String.join(",",Collections.nCopies(activeFolders.size(),"?"))+")";
        try(var c=open();var p=sql(c,"""
            SELECT lc.revision,vc.chunk,lc.skill,lc.path,c.body
            FROM live_catalog lc
            JOIN version_chunks vc ON vc.revision=lc.revision AND vc.original=0
            JOIN chunks c ON c.id=vc.chunk
            WHERE ("""+allowed+"""
            ) AND NOT EXISTS(SELECT 1 FROM analysis_done a WHERE a.revision=lc.revision AND a.chunk=vc.chunk)
              AND NOT EXISTS(SELECT 1 FROM analysis_retry a WHERE a.revision=lc.revision AND a.chunk=vc.chunk AND a.retry_at>CAST(strftime('%s','now') AS INTEGER)*1000)
              AND NOT EXISTS(SELECT 1 FROM version_chunks old WHERE old.original=0 AND old.chunk=vc.chunk
                AND old.revision=(SELECT max(id) FROM versions WHERE document=lc.document AND id<lc.revision))
            ORDER BY CASE WHEN lc.skill NOT LIKE 'folder-%' THEN 0 ELSE 1 END, lc.revision DESC, vc.pos ASC LIMIT 1
            """,activeFolders.toArray());var rows=p.executeQuery()){
            return rows.next()?new AnalysisJob(rows.getInt(1),rows.getLong(2),rows.getString(3),rows.getString(4),rows.getString(5)):null;
        }
    }
    private List<String> similarCandidates(AnalysisJob job)throws SQLException {
        float[] current;
        try(var p=sql(writer,"SELECT vector FROM embeddings WHERE chunk=? AND model=?",job.chunk,MODEL);var r=p.executeQuery()){
            if(!r.next())return List.of();
            current=decode(r.getBytes(1));
        }
        Map<String,Double> scores=new HashMap<>();
        // Bounded historical comparison, not an exhaustive search or evidence of equivalence.
        try(var p=sql(writer,"""
            SELECT a.idea,e.vector FROM analysis_candidates a JOIN versions v ON v.id=a.revision
            JOIN documents d ON d.id=v.document JOIN embeddings e ON e.chunk=a.chunk AND e.model=?
            WHERE d.skill=? AND a.chunk<>? ORDER BY a.revision DESC LIMIT 500
            """,MODEL,job.skill,job.chunk);var r=p.executeQuery()){
            while(r.next()){
                float[] other=decode(r.getBytes(2));double dot=0;
                for(int i=0;i<current.length;i++)dot+=(double)current[i]*other[i];
                if(dot>=0.86)scores.merge(r.getString(1),dot,Math::max);
            }
        }
        return scores.entrySet().stream().sorted(Map.Entry.<String,Double>comparingByValue().reversed())
            .limit(3).map(Map.Entry::getKey).toList();
    }
    void finishAnalysis(AnalysisJob job,String candidate)throws Exception{long waiting=PerfLog.now();synchronized(this){try(var timing=PerfLog.lockSpan("sqlite.finishAnalysis.lock",waiting)){
        if(candidate!=null && !candidate.isBlank()){
            // Stable candidate ID makes retries harmless. Never infer verification from a model response.
            String idea="auto-"+Filesafe.sha(job.path+"\n"+job.body).substring(0,32);
            boolean exists;
            try(var p=sql(writer,"SELECT 1 FROM knowledge_events WHERE skill=? AND idea=? LIMIT 1",job.skill,idea);var r=p.executeQuery()){
                exists=r.next();
            }
            if(!exists){
                List<String> related=similarCandidates(job);
                String note="Local model candidate; requires review. "+candidate;
                if(!related.isEmpty())note+=" Possible related candidate IDs (embedding similarity, not confirmed): "+String.join(", ",related);
                var a=Main.JSON.createObjectNode().put("idea",idea).put("status","hypothesis")
                    .put("note",note).put("author","local-model").put("path",job.path).put("revision",job.revision)
                    .put("expected_version","new");
                addEvent(job.skill,a);
            }
            update(writer,"INSERT OR IGNORE INTO analysis_candidates(revision,chunk,idea) VALUES(?,?,?)",job.revision,job.chunk,idea);
        }
        update(writer,"INSERT OR IGNORE INTO analysis_done(revision,chunk) VALUES(?,?)",job.revision,job.chunk);
        update(writer,"DELETE FROM analysis_retry WHERE revision=? AND chunk=?",job.revision,job.chunk);
    }}}
    static final int MAX_ANALYSIS_RETRIES=3;
    record DocumentCard(long document,int revision,int cardVersion,String docType,String topic,String summary,
                        List<String> terms,String contextHeader,float[] vector,Long supersededByDocument,
                        String supersededByPath,String supersededReason,long updated) {
        String contextText() {
            StringBuilder sb=new StringBuilder();
            sb.append('[').append(docType).append("] ");
            if(!topic.isBlank())sb.append(topic).append(". ");
            if(!contextHeader.isBlank())sb.append(contextHeader);
            if(!terms.isEmpty())sb.append(' ').append(String.join(", ",terms));
            return sb.toString().strip();
        }
    }
    record CardJob(long document,int revision,String skill,String path,String sample) {}
    record SimilarCard(long document,int revision,String path,String docType,String topic,String summary,double similarity) {}

    static String inferHeuristicType(String path) {
        String p=(path==null?"":path).toLowerCase(Locale.ROOT);
        int dot=p.lastIndexOf('.');
        String ext=dot>=0&&dot>p.lastIndexOf('/')?p.substring(dot+1):"";
        if(ext.equals("log"))return "log";
        if(Set.of("java","py","js","ts","c","cpp","h","sql").contains(ext))return "code";
        if(p.contains("/archive")||p.startsWith("archive/")||p.contains("/old/")||p.contains("/legacy/"))return "archive";
        if(p.contains("spec")||p.contains("_tz")||p.contains("-tz")||p.contains("/tz")||p.contains("architecture")||p.contains("adr")||p.contains("rfc"))return "spec";
        if(Set.of("epub","mobi","djvu").contains(ext)||(Set.of("pdf","docx","doc","rtf","odt").contains(ext)&&(p.contains("book")||p.contains("manual")||p.contains("textbook"))))return "book";
        if(ext.equals("pdf"))return "paper";
        if(Set.of("md","txt","rst","adoc","docx","doc","rtf","odt","html","htm").contains(ext))return "note";
        return "other";
    }

    private static String buildSample(List<String> bodies) {
        if(bodies.isEmpty())return "";
        List<String> headings=new ArrayList<>();
        int headingChars=0;
        StringBuilder head=new StringBuilder();
        for(String b:bodies) {
            if(b==null)continue;
            for(String line:b.split("\\R")) {
                String s=line.strip();
                if(s.startsWith("#")&&s.length()<=80&&headings.size()<6&&headingChars+s.length()<=350) {
                    headings.add(s);
                    headingChars+=s.length();
                }
            }
            if(head.length()<750)head.append(b);
        }
        String headText=head.length()>750?head.substring(0,750):head.toString();
        String tail=bodies.size()>1?bodies.getLast():"";
        if(tail.length()>200)tail=tail.substring(tail.length()-200);
        StringBuilder out=new StringBuilder();
        if(!headings.isEmpty())out.append("Headings:\n").append(String.join("\n",headings)).append("\n\n");
        out.append(headText);
        if(!tail.isBlank()&&!headText.contains(tail))out.append("\n...\n").append(tail);
        return out.toString().strip();
    }

    private static List<String> parseTermsJson(String raw) {
        if(raw==null||raw.isBlank())return List.of();
        try {
            JsonNode n=Main.JSON.readTree(raw);
            if(!n.isArray())return List.of();
            List<String> out=new ArrayList<>();
            for(JsonNode item:n) {
                String t=item.asText("").strip();
                if(!t.isBlank())out.add(t);
            }
            return List.copyOf(out);
        } catch(Exception ignored) { return List.of(); }
    }

    CardJob nextCardJob(List<String> activeFolders)throws Exception {
        String allowed="lc.skill NOT LIKE 'folder-%'";
        if(!activeFolders.isEmpty())allowed+=" OR lc.skill IN ("+String.join(",",Collections.nCopies(activeFolders.size(),"?"))+")";
        long doc; int rev; String skill,path;
        try(var c=open();var p=sql(c,"""
            SELECT lc.document,lc.revision,lc.skill,lc.path
            FROM live_catalog lc
            WHERE ("""+allowed+"""
            ) AND NOT EXISTS(SELECT 1 FROM document_cards dc WHERE dc.document=lc.document AND dc.revision=lc.revision)
              AND NOT EXISTS(SELECT 1 FROM document_card_retry r WHERE r.document=lc.document AND r.revision=lc.revision
                AND (r.attempts>=? OR r.retry_at>CAST(strftime('%s','now') AS INTEGER)*1000))
            ORDER BY CASE WHEN lc.skill NOT LIKE 'folder-%' THEN 0 ELSE 1 END, lc.revision DESC LIMIT 1
            """,concatArgs(activeFolders,MAX_ANALYSIS_RETRIES));var rows=p.executeQuery()){
            if(!rows.next())return null;
            doc=rows.getLong(1); rev=rows.getInt(2); skill=rows.getString(3); path=rows.getString(4);
        }
        List<String> bodies=new ArrayList<>();
        try(var c=open();var p=sql(c,"SELECT c.body FROM version_chunks vc JOIN chunks c ON c.id=vc.chunk WHERE vc.revision=? AND vc.original=0 ORDER BY vc.pos",rev);var r=p.executeQuery()){
            while(r.next())bodies.add(r.getString(1));
        }
        return new CardJob(doc,rev,skill,path,buildSample(bodies));
    }

    private static Object[] concatArgs(List<String> folders,Object extra) {
        Object[] args=new Object[folders.size()+1];
        for(int i=0;i<folders.size();i++)args[i]=folders.get(i);
        args[folders.size()]=extra;
        return args;
    }

    int saveDocumentCard(CardJob job,LocalModel.CardDraft draft,float[] vector)throws Exception {
        long waiting=PerfLog.now();
        synchronized(this){try(var timing=PerfLog.lockSpan("sqlite.saveCard.lock",waiting)){
            // The same monitor serializes revision recording and background card writes.
            try(var p=sql(writer,"SELECT revision FROM live_catalog WHERE document=?",job.document);var r=p.executeQuery()){
                if(!r.next()||r.getInt(1)!=job.revision)return 0;
            }
            int nextVer=1;
            try(var p=sql(writer,"SELECT card_version FROM document_cards WHERE document=?",job.document);var r=p.executeQuery()){
                if(r.next())nextVer=r.getInt(1)+1;
            }
            String termsJson=Main.JSON.writeValueAsString(draft.terms());
            long now=System.currentTimeMillis();
            byte[] vecBytes=vector==null?null:encode(vector);
            update(writer,"""
                INSERT INTO document_cards(document,revision,card_version,doc_type,topic,summary,terms,context_header,vector,superseded_by_document,superseded_by_path,superseded_reason,updated)
                VALUES(?,?,?,?,?,?,?,?,?,NULL,NULL,NULL,?)
                ON CONFLICT(document) DO UPDATE SET
                  revision=excluded.revision, card_version=excluded.card_version, doc_type=excluded.doc_type,
                  topic=excluded.topic, summary=excluded.summary, terms=excluded.terms,
                  context_header=excluded.context_header, vector=excluded.vector,
                  superseded_by_document=NULL, superseded_by_path=NULL, superseded_reason=NULL, updated=excluded.updated
                """,job.document,job.revision,nextVer,draft.docType(),draft.topic(),draft.summary(),termsJson,draft.contextHeader(),vecBytes,now);
            update(writer,"DELETE FROM document_card_retry WHERE document=?",job.document);
            return nextVer;
        }}
    }

    void deferDocumentCard(CardJob job)throws SQLException {
        long waiting=PerfLog.now();
        synchronized(this){try(var timing=PerfLog.lockSpan("sqlite.deferCard.lock",waiting)){
            int prevRev=-1; long prevAttempts=0;
            try(var p=sql(writer,"SELECT revision,attempts FROM document_card_retry WHERE document=?",job.document);var r=p.executeQuery()){
                if(r.next()){prevRev=r.getInt(1);prevAttempts=r.getLong(2);}
            }
            long nextAttempts=(prevRev==job.revision?prevAttempts+1:1);
            long delay=Math.min(86_400_000L,60_000L*(1L<<Math.min(Math.max(0,nextAttempts-1),10)));
            update(writer,"INSERT OR REPLACE INTO document_card_retry(document,revision,attempts,retry_at) VALUES(?,?,?,?)",
                job.document,job.revision,nextAttempts,System.currentTimeMillis()+delay);
        }}
    }

    DocumentCard documentCard(long document,int revision)throws SQLException {
        DocumentCard card=documentCard(document);
        return card!=null&&card.revision()==revision?card:null;
    }

    DocumentCard documentCard(long document)throws SQLException {
        try(var c=open();var p=sql(c,"""
            SELECT document,revision,card_version,doc_type,topic,summary,terms,context_header,vector,superseded_by_document,superseded_by_path,superseded_reason,updated
            FROM document_cards WHERE document=?
            """,document);var r=p.executeQuery()){
            if(!r.next())return null;
            byte[] vb=r.getBytes(9);
            Number supDoc=(Number)r.getObject(10);
            return new DocumentCard(r.getLong(1),r.getInt(2),r.getInt(3),r.getString(4),r.getString(5),
                r.getString(6),parseTermsJson(r.getString(7)),r.getString(8),vb==null?null:decode(vb),
                supDoc==null?null:supDoc.longValue(),r.getString(11),r.getString(12),r.getLong(13));
        }
    }

    static boolean isSupersedeProtected(String path,String docType) {
        if(docType!=null) {
            String t=docType.strip().toLowerCase(Locale.ROOT);
            if(t.equals("log")||t.equals("code"))return true;
        }
        if(path!=null) {
            String p=path.replace('\\','/').toLowerCase(Locale.ROOT);
            int slash=p.lastIndexOf('/');
            String name=slash>=0?p.substring(slash+1):p;
            if(name.equals("skill.md")||name.equals("readme.md"))return true;
        }
        return false;
    }

    static boolean sharesFilePrefix(String pathA,String pathB) {
        String[] a=fileNameTokens(pathA), b=fileNameTokens(pathB);
        if(a.length==0||b.length==0)return false;
        if(a.length>=2&&b.length>=2&&a[0].equals(b[0])&&a[1].equals(b[1])&&(hasLetter(a[0])||hasLetter(a[1])))return true;
        return a[0].equals(b[0])&&a[0].length()>=5&&hasLetter(a[0]);
    }

    private static String[] fileNameTokens(String path) {
        if(path==null||path.isBlank())return new String[0];
        String p=path.replace('\\','/').toLowerCase(Locale.ROOT);
        int slash=p.lastIndexOf('/');
        String name=slash>=0?p.substring(slash+1):p;
        int dot=name.lastIndexOf('.');
        if(dot>0)name=name.substring(0,dot);
        List<String> out=new ArrayList<>();
        for(String tok:name.split("[-_\\s.]+")) {
            if(!tok.isBlank())out.add(tok);
        }
        return out.toArray(String[]::new);
    }

    private static boolean hasLetter(String s) {
        for(int i=0;i<s.length();i++) {
            if(Character.isLetter(s.charAt(i)))return true;
        }
        return false;
    }

    private static void cleanupFalseSuperseded(Connection c)throws SQLException {
        long now=System.currentTimeMillis();
        update(c,"""
            UPDATE document_cards
            SET superseded_by_document=NULL, superseded_by_path=NULL, superseded_reason=NULL,
                card_version=card_version+1, updated=?
            WHERE superseded_by_document IS NOT NULL AND (
              doc_type IN ('log','code')
              OR EXISTS(
                SELECT 1 FROM documents d WHERE d.id=document_cards.document AND (
                  lower(d.path) IN ('skill.md','readme.md')
                  OR lower(d.path) LIKE '%/skill.md'
                  OR lower(d.path) LIKE '%/readme.md'
                )
              )
              OR NOT EXISTS(
                SELECT 1 FROM document_cards newer
                WHERE newer.document=document_cards.superseded_by_document
                  AND newer.doc_type=document_cards.doc_type
              )
            )
            """,now);
        List<Long> toClear=new ArrayList<>();
        try(var p=sql(c,"""
            SELECT dc.document, d.path, dc.vector, dc.superseded_by_path, newer.vector
            FROM document_cards dc
            JOIN documents d ON d.id=dc.document
            JOIN document_cards newer ON newer.document=dc.superseded_by_document
            WHERE dc.superseded_by_document IS NOT NULL
            """);var r=p.executeQuery()){
            while(r.next()){
                long docId=r.getLong(1);
                String oldPath=r.getString(2), newPath=r.getString(4);
                byte[] v1=r.getBytes(3), v2=r.getBytes(5);
                if(v1==null||v2==null){toClear.add(docId);continue;}
                float[] a=decode(v1), b=decode(v2);
                double dot=0;
                for(int i=0;i<a.length&&i<b.length;i++)dot+=(double)a[i]*b[i];
                if(!(dot>=0.90||(dot>=0.84&&sharesFilePrefix(oldPath,newPath))))toClear.add(docId);
            }
        }
        for(long docId:toClear){
            update(c,"UPDATE document_cards SET superseded_by_document=NULL,superseded_by_path=NULL,superseded_reason=NULL,card_version=card_version+1,updated=? WHERE document=?",now,docId);
        }
    }

    List<SimilarCard> findSupersedeCandidates(long document,int revision,String skill,String path,String docType,float[] vector,int limit)throws SQLException {
        if(vector==null||limit<=0||docType==null||docType.isBlank()||isSupersedeProtected(path,docType))return List.of();
        List<SimilarCard> found=new ArrayList<>();
        try(var c=open();var p=sql(c,"""
            SELECT dc.document,dc.revision,lc.path,dc.doc_type,dc.topic,dc.summary,dc.vector
            FROM live_catalog lc JOIN document_cards dc ON dc.document=lc.document AND dc.revision=lc.revision
            WHERE lc.skill=? AND dc.document<>? AND dc.revision<? AND dc.doc_type=?
              AND dc.superseded_by_document IS NULL AND dc.vector IS NOT NULL
            ORDER BY dc.revision DESC LIMIT 500
            """,skill,document,revision,docType);var r=p.executeQuery()){
            while(r.next()) {
                String otherPath=r.getString(3), otherType=r.getString(4);
                if(isSupersedeProtected(otherPath,otherType))continue;
                float[] other=decode(r.getBytes(7));
                double dot=0;
                for(int i=0;i<vector.length&&i<other.length;i++)dot+=(double)vector[i]*other[i];
                if(dot>=0.90||(dot>=0.84&&sharesFilePrefix(path,otherPath))) {
                    found.add(new SimilarCard(r.getLong(1),r.getInt(2),otherPath,otherType,r.getString(5),r.getString(6),dot));
                }
            }
        }
        found.sort(Comparator.comparingDouble(SimilarCard::similarity).reversed());
        return found.size()>limit?found.subList(0,limit):found;
    }

    boolean markSuperseded(long olderDoc,long newerDoc,String newerPath,String reason)throws SQLException {
        if(olderDoc==newerDoc||explicitlySuperseded(newerDoc))return false;
        long waiting=PerfLog.now();
        synchronized(this){try(var timing=PerfLog.lockSpan("sqlite.supersede.lock",waiting)){
            try(var p=sql(writer,"""
                UPDATE document_cards SET superseded_by_document=?,superseded_by_path=?,superseded_reason=?,
                  card_version=card_version+1,updated=?
                WHERE document=? AND superseded_by_document IS NULL
                """,newerDoc,newerPath,reason,System.currentTimeMillis(),olderDoc)){
                return p.executeUpdate()>0;
            }
        }}
    }

    Map<String,Object> cardStats()throws SQLException {
        try(var c=open();var s=c.createStatement();var r=s.executeQuery("""
            SELECT
              (SELECT count(*) FROM live_catalog lc JOIN document_cards dc ON dc.document=lc.document AND dc.revision=lc.revision),
              (SELECT count(*) FROM live_catalog lc JOIN document_cards dc ON dc.document=lc.document AND dc.revision=lc.revision AND dc.superseded_by_document IS NOT NULL),
              (SELECT count(*) FROM live_catalog lc WHERE NOT EXISTS(SELECT 1 FROM document_cards dc WHERE dc.document=lc.document AND dc.revision=lc.revision)
                AND NOT EXISTS(SELECT 1 FROM document_card_retry r WHERE r.document=lc.document AND r.revision=lc.revision AND r.attempts>=3))
            """)){
            if(!r.next())return Map.of();
            return Map.of("carded_documents",r.getLong(1),"superseded_documents",r.getLong(2),"pending_documents",r.getLong(3));
        }
    }

    Map<String,Object> knowledgeMap(String skill,String prefix,String docType,int maxGroups,int docsPerGroup)throws SQLException {
        String base=prefix==null?"":prefix.strip().replace('\\','/');
        while(base.startsWith("/"))base=base.substring(1);
        while(base.endsWith("/"))base=base.substring(0,base.length()-1);
        record Row(String path,int revision,String type,String topic,String summary,List<String> terms,boolean carded,boolean superseded) {}
        List<Row> rows=new ArrayList<>();
        StringBuilder q=new StringBuilder("""
            SELECT lc.path,lc.revision,dc.doc_type,dc.topic,dc.summary,dc.terms,dc.superseded_by_document
            FROM live_catalog lc LEFT JOIN document_cards dc ON dc.document=lc.document AND dc.revision=lc.revision
            WHERE lc.skill=?
            """);
        List<Object> args=new ArrayList<>(); args.add(skill);
        if(!base.isEmpty()) { q.append(" AND (lc.path=? OR lc.path LIKE ?)"); args.add(base); args.add(base+"/%"); }
        q.append(" ORDER BY lc.revision DESC");
        try(var c=open();var p=sql(c,q.toString(),args.toArray());var r=p.executeQuery()){
            while(r.next()) {
                String path=r.getString(1);
                if(!base.isEmpty()&&!path.equals(base)&&!path.startsWith(base+"/"))continue;
                String rawType=r.getString(3);
                String type=(rawType!=null&&!rawType.isBlank())?rawType:inferHeuristicType(path);
                if(docType!=null&&!docType.equals(type))continue;
                rows.add(new Row(path,r.getInt(2),type,
                    Objects.toString(r.getString(4),""),
                    Objects.toString(r.getString(5),""),
                    parseTermsJson(r.getString(6)),
                    rawType!=null,r.getObject(7)!=null));
            }
        }
        Map<String,Integer> byType=new TreeMap<>();
        int carded=0,superseded=0;
        final class GroupAcc {
            int total,active;
            final Map<String,Integer> types=new HashMap<>(),terms=new HashMap<>();
            final List<Row> docs=new ArrayList<>();
        }
        Map<String,GroupAcc> groups=new LinkedHashMap<>();
        for(Row row:rows) {
            byType.merge(row.type,1,Integer::sum);
            if(row.carded)carded++;
            if(row.superseded)superseded++;
            String rel=base.isEmpty()?row.path:(row.path.equals(base)?"":row.path.substring(base.length()+1));
            int slash=rel.indexOf('/');
            String gname=slash<0?(base.isEmpty()?".":base):(base.isEmpty()?rel.substring(0,slash):base+"/"+rel.substring(0,slash));
            GroupAcc acc=groups.computeIfAbsent(gname,k->new GroupAcc());
            acc.total++;
            if(!row.superseded)acc.active++;
            acc.types.merge(row.type,1,Integer::sum);
            for(String t:row.terms)acc.terms.merge(t,1,Integer::sum);
            acc.docs.add(row);
        }
        List<Map<String,Object>> groupOut=groups.entrySet().stream()
            .sorted(Comparator.<Map.Entry<String,GroupAcc>>comparingInt(e->e.getValue().active)
                .thenComparingInt(e->e.getValue().total).reversed().thenComparing(Map.Entry::getKey))
            .limit(maxGroups).map(e->{
                GroupAcc a=e.getValue();
                String dominant=a.types.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse("other");
                List<String> topTerms=a.terms.entrySet().stream()
                    .sorted(Map.Entry.<String,Integer>comparingByValue().reversed().thenComparing(Map.Entry::getKey))
                    .limit(8).map(Map.Entry::getKey).toList();
                List<Map<String,Object>> highlights=a.docs.stream()
                    .filter(d->!d.superseded)
                    .sorted(Comparator.comparing((Row d)->!d.carded).thenComparing(Comparator.comparingInt((Row d)->d.revision).reversed()))
                    .limit(docsPerGroup).map(d->{
                        Map<String,Object> m=new LinkedHashMap<>();
                        m.put("path",d.path); m.put("doc_type",d.type);
                        if(!d.topic.isBlank())m.put("topic",d.topic);
                        if(!d.summary.isBlank())m.put("summary",d.summary);
                        return m;
                    }).toList();
                Map<String,Object> g=new LinkedHashMap<>();
                g.put("group",e.getKey()); g.put("documents",a.total); g.put("active_documents",a.active);
                g.put("dominant_type",dominant); g.put("top_terms",topTerms); g.put("highlights",highlights);
                return g;
            }).toList();
        Map<String,Object> out=new LinkedHashMap<>();
        out.put("skill",skill);
        if(!base.isEmpty())out.put("prefix",base);
        out.put("total_documents",rows.size()); out.put("carded_documents",carded); out.put("superseded_documents",superseded);
        out.put("by_doc_type",byType); out.put("groups",groupOut);
        return out;
    }
    void deferAnalysis(AnalysisJob job)throws SQLException{long waiting=PerfLog.now();synchronized(this){try(var timing=PerfLog.lockSpan("sqlite.deferAnalysis.lock",waiting)){
        long attempts=0;
        try(var p=sql(writer,"SELECT attempts FROM analysis_retry WHERE revision=? AND chunk=?",job.revision,job.chunk);var r=p.executeQuery()){if(r.next())attempts=r.getLong(1);}
        if(attempts+1>=MAX_ANALYSIS_RETRIES){
            update(writer,"INSERT OR IGNORE INTO analysis_done(revision,chunk) VALUES(?,?)",job.revision,job.chunk);
            update(writer,"DELETE FROM analysis_retry WHERE revision=? AND chunk=?",job.revision,job.chunk);
            return;
        }
        long delay=Math.min(86_400_000L,60_000L*(1L<<Math.min(attempts,10)));
        update(writer,"INSERT OR REPLACE INTO analysis_retry(revision,chunk,attempts,retry_at) VALUES(?,?,?,?)",job.revision,job.chunk,attempts+1,System.currentTimeMillis()+delay);
    }}}

    static byte[] encode(float[] vector) {
        ByteBuffer b=ByteBuffer.allocate(vector.length*Float.BYTES);
        b.asFloatBuffer().put(vector);
        return b.array();
    }
    static float[] decode(byte[] vector) {
        float[] v=new float[Embedder.DIM];
        ByteBuffer.wrap(vector).asFloatBuffer().get(v);
        return v;
    }
    static float[] cached(Connection c,long chunk,String text,Embedder model) throws Exception {try(var timing=PerfLog.span("sqlite.embedding.cache")){
        try(var p=sql(c,"SELECT vector FROM embeddings WHERE chunk=? AND model=?",chunk,MODEL); var r=p.executeQuery()) {
            if(r.next()){PerfLog.cache(true);return decode(r.getBytes(1));}
        }
        PerfLog.cache(false);float[] vector=model.embed("passage: "+text);
        update(c,"INSERT OR IGNORE INTO embeddings(chunk,model,vector) VALUES(?,?,?)",chunk,MODEL,encode(vector));
        return vector;
    }}
    record EmbeddingInput(long chunk,String text,byte[] existing){}
    static List<float[]> cachedBatch(Connection c,List<EmbeddingInput> rows,Embedder model,
                                     java.util.function.BooleanSupplier cancelled)throws Exception{
        if(rows.size()>AdaptiveBatch.MAX_ITEMS)throw new IllegalArgumentException("Embedding window too large");
        try(var timing=PerfLog.span("sqlite.embedding.window")){
            timing.count(rows.size());
            Map<Long,float[]> vectors=new HashMap<>();
            Map<Long,String> misses=new LinkedHashMap<>();
            try(var p=c.prepareStatement("SELECT vector FROM embeddings WHERE chunk=? AND model=?")){
                for(var row:rows){
                    if(cancelled.getAsBoolean())throw new java.util.concurrent.CancellationException();
                    if(vectors.containsKey(row.chunk)||misses.containsKey(row.chunk)){PerfLog.cache(true);continue;}
                    byte[] bytes=row.existing;
                    if(bytes==null){
                        p.setLong(1,row.chunk);p.setString(2,MODEL);
                        try(var r=p.executeQuery()){if(r.next())bytes=r.getBytes(1);}
                    }
                    if(bytes!=null){PerfLog.cache(true);vectors.put(row.chunk,decode(bytes));}
                    else{PerfLog.cache(false);misses.put(row.chunk,"passage: "+row.text);}
                }
            }
            if(!misses.isEmpty()){
                List<float[]> computed=model.embedBackground(new ArrayList<>(misses.values()),cancelled);
                if(cancelled.getAsBoolean())throw new java.util.concurrent.CancellationException();
                int i=0;for(long id:misses.keySet())vectors.put(id,computed.get(i++));
                long began=PerfLog.now();
                try(var tx=PerfLog.span("sqlite.embedding.transaction")){
                    tx.count(misses.size());
                    c.setAutoCommit(false);
                    try(var p=c.prepareStatement("INSERT OR IGNORE INTO embeddings(chunk,model,vector) VALUES(?,?,?)")){
                        for(long id:misses.keySet()){
                            p.setLong(1,id);p.setString(2,MODEL);p.setBytes(3,encode(vectors.get(id)));p.addBatch();
                        }
                        p.executeBatch();
                        try(var commit=PerfLog.span("sqlite.commit")){c.commit();}
                    }catch(Exception ex){PerfLog.sqlFailure(ex);c.rollback();model.storagePressure();throw ex;}
                    finally{c.setAutoCommit(true);}
                }finally{if(PerfLog.elapsed(began)>100_000_000L)model.storagePressure();}
            }
            return rows.stream().map(row->vectors.get(row.chunk)).toList();
        }
    }
    @Override public void close() throws SQLException { writer.close(); }
}
