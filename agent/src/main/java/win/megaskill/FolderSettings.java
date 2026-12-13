package win.megaskill;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import com.fasterxml.jackson.databind.JsonNode;

/** Explicitly configured, read-only sources. No service files are written to them. */
final class FolderSettings {
    static final String PREFIX="folder-";
    private static final Set<String> EXCLUDED=Set.of("node_modules","target","build","dist","out","vendor","__pycache__","coverage","bin","obj","secrets","credentials");
    private final Path file,library,home;
    record Source(String id,Path path,List<Path> excluded) {
        Source {excluded=List.copyOf(excluded);}
        boolean excludes(Path candidate){return excluded.stream().anyMatch(candidate::startsWith);}
    }
    record Config(List<Source> sources, boolean localModel) {
        Config { sources=List.copyOf(sources); }
        Source get(String id){return sources.stream().filter(s->s.id.equals(id)).findFirst().orElse(null);}
        String paths(){return String.join(System.lineSeparator(),sources.stream().map(s->s.path.toString()).toList());}
    }
    private volatile Config current;
    FolderSettings(Path home,Path library)throws Exception{
        this.home=home.toRealPath();this.library=library.toRealPath();file=home.resolve("sources.json");
        if(Files.isRegularFile(file)){
            JsonNode n=Main.JSON.readTree(Files.readString(file));List<Source> sources=new ArrayList<>();
            for(JsonNode p:n.path("folders")){
                Path path=Path.of(p.asText()).toAbsolutePath().normalize();
                // A temporarily unavailable drive must not erase the configuration or history.
                if(Files.isDirectory(path))path=path.toRealPath();
                addSource(path,sources);
            }
            current=new Config(sources,n.path("localModel").asBoolean());
        }else current=new Config(List.of(),false);
    }
    Config get(){return current;}
    synchronized void save(String lines,boolean model)throws Exception{
        List<Source> sources=new ArrayList<>();
        for(String line:lines.split("\\R")){
            if(line.isBlank())continue;
            String value=line.strip();
            if(value.length()>=2&&value.startsWith("\"")&&value.endsWith("\""))value=value.substring(1,value.length()-1);
            if(value.isBlank())continue;
            Path p=Path.of(value);
            if(!p.isAbsolute())throw new IllegalArgumentException("Use absolute folder paths");
            p=p.normalize();
            if(Files.isDirectory(p))p=p.toRealPath();
            else if(!configured(p))throw new IllegalArgumentException("Folder does not exist: "+p);
            addSource(p,sources);
        }
        Main.privateWrite(file,Main.JSON.writeValueAsString(Map.of("folders",sources.stream().map(s->s.path.toString()).toList(),"localModel",model)));
        current=new Config(sources,model);
    }
    private boolean configured(Path p){return current.sources.stream().anyMatch(s->s.path.equals(p));}
    private void addSource(Path p,List<Source> sources)throws Exception{
        if(p.getParent()==null)throw new IllegalArgumentException("Choose a folder, not an entire drive");
        // The managed library already has its own index and stable skill IDs.
        if(p.startsWith(library))return;
        // Never explicitly index private service files, even as a nested source.
        if(p.startsWith(home))throw new IllegalArgumentException("MegaSkill settings cannot be indexed");
        // Canonicalize the union independent of input order: ancestors cover descendants.
        if(sources.stream().anyMatch(s->p.startsWith(s.path)))return;
        int position=sources.size();
        for(int i=sources.size()-1;i>=0;i--)if(sources.get(i).path.startsWith(p)){position=i;sources.remove(i);}
        sources.add(position,source(p));
    }
    private Source source(Path p)throws Exception{
        String name=p.getFileName().toString().replaceAll("[^a-zA-Z0-9_-]","-");
        if(name.length()>55)name=name.substring(0,55);
        return new Source(PREFIX+name+"-"+Filesafe.sha(p.toString()).substring(0,16),p,List.of(library,home));
    }
    static boolean allowed(Path relative){
        for(Path part:relative){
            String s=part.toString().toLowerCase(Locale.ROOT);
            if(s.startsWith(".")||EXCLUDED.contains(s)||s.contains("password")||s.contains("credential")||s.contains("secret")||s.contains("private_key")
                ||s.equals("id_rsa")||s.equals("id_ed25519")||s.endsWith(".pem")||s.endsWith(".key")||s.endsWith(".pfx")||s.endsWith(".p12")||s.endsWith(".kdbx"))return false;
        }
        return true;
    }
    static boolean safeFile(Source s,Path p){
        try{
            return p.startsWith(s.path)&&!s.excludes(p)&&allowed(s.path.relativize(p))&&!Files.isSymbolicLink(p)
                &&Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)&&p.toRealPath().equals(p)
                &&Filesafe.resolve(s.path,s.path.relativize(p).toString().replace(java.io.File.separatorChar,'/')).equals(p);
        }catch(Exception e){return false;}
    }
    @FunctionalInterface interface FileAction {void accept(Path p)throws Exception;}
    /** Streaming traversal: memory is proportional to directory depth, not the corpus. */
    static void visitFiles(Source s,FileAction action)throws Exception{
        if(!Files.isDirectory(s.path)||!s.path.toRealPath().equals(s.path))return;
        class ActionFailure extends IOException {ActionFailure(Exception cause){super(cause);}}
        try{Files.walkFileTree(s.path,new SimpleFileVisitor<>(){
            @Override public FileVisitResult preVisitDirectory(Path d,BasicFileAttributes a)throws IOException{
                if(!d.equals(s.path)&&(s.excludes(d)||!allowed(s.path.relativize(d))||Files.isSymbolicLink(d)||!d.toRealPath().equals(d)))return FileVisitResult.SKIP_SUBTREE;
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path p,BasicFileAttributes a)throws IOException{
                if(safeFile(s,p))try{action.accept(p);}catch(Exception e){throw new ActionFailure(e);}
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFileFailed(Path p,IOException e){return FileVisitResult.CONTINUE;}
        });}catch(ActionFailure e){throw (Exception)e.getCause();}
    }
    // Compatibility helper for small fixtures; production scanning uses visitFiles.
    static List<Path> files(Source s)throws Exception{
        List<Path> result=new ArrayList<>();visitFiles(s,result::add);return result;
    }
}
