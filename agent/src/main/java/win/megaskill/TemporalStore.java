package win.megaskill;

import java.sql.*;
import java.util.*;

/** Transactional dirty queue for the disposable temporal Lucene index. */
final class TemporalStore {
    record Job(long document,String skill,long generation) {}
    static void init(Connection c)throws SQLException{
        try(var s=c.createStatement()){
            s.execute("CREATE TABLE IF NOT EXISTS temporal_dirty(document INTEGER PRIMARY KEY,skill TEXT NOT NULL,generation INTEGER NOT NULL)");
            s.execute("CREATE INDEX IF NOT EXISTS temporal_dirty_skill ON temporal_dirty(skill,document)");
            s.execute("""
                CREATE TRIGGER IF NOT EXISTS temporal_revision AFTER INSERT ON versions BEGIN
                  INSERT INTO temporal_dirty(document,skill,generation)
                    SELECT id,skill,1 FROM documents WHERE id=new.document
                    ON CONFLICT(document) DO UPDATE SET skill=excluded.skill,generation=generation+1;
                END
                """);
            s.execute("""
                CREATE TRIGGER IF NOT EXISTS temporal_move AFTER UPDATE OF skill,path ON documents BEGIN
                  INSERT INTO temporal_dirty(document,skill,generation) VALUES(new.id,new.skill,1)
                    ON CONFLICT(document) DO UPDATE SET skill=excluded.skill,generation=generation+1;
                END
                """);
        }
    }
    static void rebuild(History h)throws SQLException{try(var span=PerfLog.span("temporal.queue.rebuild")){
        try(var c=h.open();var s=c.createStatement()){
            s.execute("""
                INSERT INTO temporal_dirty(document,skill,generation)
                  SELECT id,skill,1 FROM documents WHERE true
                  ON CONFLICT(document) DO UPDATE SET skill=excluded.skill,generation=generation+1
                """);
        }
    }catch(SQLException e){PerfLog.sqlFailure(e);throw e;}}
    static List<Job> jobs(History h,List<String> active,int limit)throws SQLException{try(var span=PerfLog.span("temporal.queue.read")){
        String where="skill NOT LIKE 'folder-%'";
        if(!active.isEmpty())where+=" OR skill IN ("+String.join(",",Collections.nCopies(active.size(),"?"))+")";
        List<Object> args=new ArrayList<>(active);args.add(limit);
        List<Job> jobs=new ArrayList<>();
        try(var c=h.open();var p=History.sql(c,"SELECT document,skill,generation FROM temporal_dirty WHERE "+where+" ORDER BY CASE WHEN skill NOT LIKE 'folder-%' THEN 0 ELSE 1 END, document LIMIT ?",args.toArray());var r=p.executeQuery()){
            while(r.next())jobs.add(new Job(r.getLong(1),r.getString(2),r.getLong(3)));
        }
        return jobs;
    }catch(SQLException e){PerfLog.sqlFailure(e);throw e;}}
    static long queueCount(History h)throws SQLException{
        try(var c=h.open();var p=c.createStatement();var r=p.executeQuery("SELECT count(*) FROM temporal_dirty")){
            return r.next()?r.getLong(1):0L;
        }catch(SQLException e){PerfLog.sqlFailure(e);throw e;}
    }
    static boolean ready(History h,String skill)throws SQLException{try(var span=PerfLog.span("temporal.queue.ready")){
        try(var c=h.open();var p=History.sql(c,"SELECT 1 FROM temporal_dirty WHERE skill=? LIMIT 1",skill);var r=p.executeQuery()){return !r.next();}
    }catch(SQLException e){PerfLog.sqlFailure(e);throw e;}}
    static void acknowledge(History h,List<Job> jobs)throws SQLException{try(var span=PerfLog.span("temporal.queue.ack")){
        try(var c=h.open();var p=c.prepareStatement("DELETE FROM temporal_dirty WHERE document=? AND generation=?")){
            c.setAutoCommit(false);
            for(Job job:jobs){p.setLong(1,job.document);p.setLong(2,job.generation);p.addBatch();}
            span.count(jobs.size());p.executeBatch();try(var commit=PerfLog.span("sqlite.commit")){c.commit();}
        }
    }catch(SQLException e){PerfLog.sqlFailure(e);throw e;}}
}
