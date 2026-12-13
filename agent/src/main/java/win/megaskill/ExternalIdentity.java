package win.megaskill;

import java.nio.file.Path;
import java.sql.*;
import java.util.*;

/** Local root registry; document IDs survive changes to the configured folder boundary.
 * The registry stores local paths only in the existing private SQLite database.
 */
final class ExternalIdentity {
    private final Connection writer;
    private final Map<String,Path> roots=new LinkedHashMap<>();
    ExternalIdentity(Connection writer)throws SQLException{
        this.writer=writer;
        try(var s=writer.createStatement()){
            s.execute("CREATE TABLE IF NOT EXISTS external_roots(skill TEXT PRIMARY KEY, root TEXT NOT NULL) WITHOUT ROWID");
            try(var r=s.executeQuery("SELECT skill,root FROM external_roots")){
                while(r.next())roots.put(r.getString(1),Path.of(r.getString(2)));
            }
        }
    }
    void register(List<FolderSettings.Source> sources)throws SQLException{
        for(var source:sources){
            Path known=roots.get(source.id());
            if(known!=null){
                if(!known.equals(source.path()))throw new SQLException("Conflicting external source identity");
                continue;
            }
            try(var p=History.sql(writer,"INSERT INTO external_roots(skill,root) VALUES(?,?)",source.id(),source.path().toString())){p.executeUpdate();}
            roots.put(source.id(),source.path());
        }
    }
    private Long id(String skill,String path)throws SQLException{
        try(var p=History.sql(writer,"SELECT id FROM documents WHERE skill=? AND path=?",skill,path);var r=p.executeQuery()){
            return r.next()?r.getLong(1):null;
        }
    }
    /** Move only an unambiguous existing history from an inactive source.
     * Old databases may contain preexisting duplicate histories; never merge or delete them implicitly.
     */
    boolean adopt(String skill,String relative,Path absolute,Set<String> active)throws SQLException{
        Path target=roots.get(skill);
        if(target==null||!absolute.startsWith(target)||id(skill,relative)!=null)return false;
        Long candidate=null;
        for(var root:roots.entrySet()){
            String previous=root.getKey();Path dir=root.getValue();
            if(previous.equals(skill)||active.contains(previous)||!absolute.startsWith(dir)||absolute.equals(dir))continue;
            String path=dir.relativize(absolute).toString().replace(java.io.File.separatorChar,'/');
            Long old=id(previous,path);
            if(old==null)continue;
            if(candidate!=null&&!candidate.equals(old))return false;
            candidate=old;
        }
        if(candidate==null)return false;
        try(var p=History.sql(writer,"UPDATE documents SET skill=?,path=? WHERE id=?",skill,relative,candidate)){
            return p.executeUpdate()==1;
        }
    }
}
