package win.megaskill;

import java.sql.*;
import java.util.*;

/** Durable current-document projection; updated atomically with the revision log. */
final class Catalog {
    private Catalog(){}
    static void init(Connection c)throws SQLException{
        c.setAutoCommit(false);
        try(Statement s=c.createStatement()){
            s.execute("CREATE TABLE IF NOT EXISTS live_catalog(skill TEXT NOT NULL,path TEXT NOT NULL,document INTEGER NOT NULL UNIQUE,revision INTEGER NOT NULL,PRIMARY KEY(skill,path)) WITHOUT ROWID");
            s.execute("CREATE TABLE IF NOT EXISTS catalog_counts(skill TEXT PRIMARY KEY, total INTEGER NOT NULL) WITHOUT ROWID");
            s.execute("CREATE TABLE IF NOT EXISTS catalog_meta(version INTEGER PRIMARY KEY)");
            s.execute("""
                CREATE TRIGGER IF NOT EXISTS catalog_insert AFTER INSERT ON live_catalog BEGIN
                  INSERT INTO catalog_counts(skill,total) VALUES(new.skill,1)
                    ON CONFLICT(skill) DO UPDATE SET total=total+1;
                END
                """);
            s.execute("""
                CREATE TRIGGER IF NOT EXISTS catalog_delete AFTER DELETE ON live_catalog BEGIN
                  UPDATE catalog_counts SET total=total-1 WHERE skill=old.skill;
                END
                """);
            s.execute("""
                CREATE TRIGGER IF NOT EXISTS catalog_revision AFTER INSERT ON versions BEGIN
                  DELETE FROM live_catalog WHERE document=new.document AND new.deleted=1;
                  INSERT INTO live_catalog(skill,path,document,revision)
                    SELECT skill,path,id,new.id FROM documents WHERE id=new.document AND new.deleted=0
                    ON CONFLICT(skill,path) DO UPDATE SET revision=excluded.revision;
                END
                """);
            s.execute("""
                CREATE TRIGGER IF NOT EXISTS catalog_move AFTER UPDATE OF skill,path ON documents BEGIN
                  DELETE FROM live_catalog WHERE document=new.id;
                  INSERT INTO live_catalog(skill,path,document,revision)
                    SELECT new.skill,new.path,new.id,v.id FROM versions v WHERE v.id=(
                      SELECT id FROM versions WHERE document=new.id ORDER BY observed DESC,id DESC LIMIT 1
                    ) AND v.deleted=0;
                END
                """);
            boolean migrated;
            try(ResultSet rs=s.executeQuery("SELECT 1 FROM catalog_meta WHERE version=1")){migrated=rs.next();}
            if(!migrated){
                // Existing histories are never rewritten. Build projection once, transactionally.
                s.execute("""
                    INSERT INTO live_catalog(skill,path,document,revision)
                    SELECT d.skill,d.path,d.id,v.id FROM documents d JOIN versions v ON v.id=(
                      SELECT id FROM versions WHERE document=d.id ORDER BY observed DESC,id DESC LIMIT 1
                    ) WHERE v.deleted=0
                    ON CONFLICT(skill,path) DO UPDATE SET revision=excluded.revision
                    """);
                s.execute("DELETE FROM catalog_counts");
                s.execute("INSERT INTO catalog_counts SELECT skill,count(*) FROM live_catalog GROUP BY skill");
                s.execute("INSERT INTO catalog_meta VALUES(1)");
            }
            c.commit();
        }catch(SQLException e){c.rollback();throw e;}
        finally{c.setAutoCommit(true);}
    }
    static Map<String,Object> page(History history,String skill,int offset,int limit,String after)throws SQLException{
        if(after!=null&&offset!=0)throw new IllegalArgumentException("Use offset or after_path, not both");
        List<String> rows=new ArrayList<>(limit+1);
        try(Connection c=history.open()){
            c.setAutoCommit(false); // count and page from one WAL read snapshot
            long total=0;
            try(var p=History.sql(c,"SELECT total FROM catalog_counts WHERE skill=?",skill);var r=p.executeQuery()){
                if(r.next())total=r.getLong(1);
            }
            try(var p=after==null
                ?History.sql(c,"SELECT path FROM live_catalog WHERE skill=? ORDER BY path LIMIT ? OFFSET ?",skill,limit+1,offset)
                :History.sql(c,"SELECT path FROM live_catalog WHERE skill=? AND path>? ORDER BY path LIMIT ?",skill,after,limit+1);
                var r=p.executeQuery()){
                while(r.next())rows.add(r.getString(1));
            }
            c.commit();
            boolean more=rows.size()>limit;
            if(more)rows.removeLast();
            Map<String,Object> result=new LinkedHashMap<>();
            result.put("items",rows);result.put("total",total);
            result.put("next_offset",after==null&&more?(long)offset+rows.size():-1L);
            result.put("next_path",more?rows.getLast():null);
            return result;
        }
    }
}
