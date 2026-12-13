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
    record Source(String id,Path path) {}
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
                validate(path,sources);
                sources.add(source(path));
            }
            current=new Config(sources,n.path("localModel").asBoolean());
        }else current=new Config(List.of(),false);
    }
    Config get(){return current;}
    synchronized void save(String lines,boolean model)throws Exception{
        List<Source> sources=new ArrayList<>();
        for(String line:lines.split("\\R")){
            if(line.isBlank())continue;
            Path p=Path.of(line.strip());
            if(!p.isAbsolute())throw new IllegalArgumentException("Use absolute folder paths");
            p=p.normalize();
            if(Files.isDirectory(p))p=p.toRealPath();
            else if(!configured(p))throw new IllegalArgumentException("Folder does not exist: "+p);
            validate(p,sources);
            sources.add(source(p));
        }
        Main.privateWrite(file,Main.JSON.writeValueAsString(Map.of("folders",sources.stream().map(s->s.path.toString()).toList(),"localModel",model)));
        current=new Config(sources,model);
    }
    private boolean configured(Path p){return current.sources.stream().anyMatch(s->s.path.equals(p));}
    private void validate(Path p,List<Source> sources){
        if(p.getParent()==null || p.startsWith(home)||home.startsWith(p)||p.startsWith(library)||library.startsWith(p))
            throw new IllegalArgumentException("Choose a project folder outside the MegaSkill library and settings");
        for(Source s:sources)if(p.startsWith(s.path)||s.path.startsWith(p))throw new IllegalArgumentException("Duplicate or overlapping folders");
    }
    static Source source(Path p)throws Exception{
        String name=p.getFileName().toString().replaceAll("[^a-zA-Z0-9_-]","-");
        if(name.length()>55)name=name.substring(0,55);
        return new Source(PREFIX+name+"-"+Filesafe.sha(p.toString()).substring(0,16),p);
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
            return p.startsWith(s.path)&&allowed(s.path.relativize(p))&&!Files.isSymbolicLink(p)
                &&Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)&&p.toRealPath().equals(p)
                &&Filesafe.resolve(s.path,s.path.relativize(p).toString().replace(java.io.File.separatorChar,'/')).equals(p);
        }catch(Exception e){return false;}
    }
    static List<Path> files(Source s)throws IOException{
        List<Path> result=new ArrayList<>();
        if(!Files.isDirectory(s.path)||!s.path.toRealPath().equals(s.path))return result;
        Files.walkFileTree(s.path,new SimpleFileVisitor<>(){
            @Override public FileVisitResult preVisitDirectory(Path d,BasicFileAttributes a)throws IOException{
                if(!d.equals(s.path)&&(!allowed(s.path.relativize(d))||Files.isSymbolicLink(d)||!d.toRealPath().equals(d)))return FileVisitResult.SKIP_SUBTREE;
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path p,BasicFileAttributes a){if(safeFile(s,p))result.add(p);return FileVisitResult.CONTINUE;}
            @Override public FileVisitResult visitFileFailed(Path p,IOException e){return FileVisitResult.CONTINUE;}
        });
        return result;
    }
}
