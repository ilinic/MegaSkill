package win.megaskill;
import java.nio.file.*;
import java.io.*;
import java.security.*;
import java.util.*;
final class Filesafe {
 static String sha(Path p)throws Exception{
  MessageDigest d=MessageDigest.getInstance("SHA-256");
  try(InputStream in=Files.newInputStream(p)){byte[] b=new byte[65536];int n;while((n=in.read(b))!=-1)d.update(b,0,n);}
  return HexFormat.of().formatHex(d.digest());
 }
 static String sha(String s)throws Exception{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8)));}
 static String skill(String s){if(!s.matches("[a-zA-Z0-9][a-zA-Z0-9_-]{0,119}")||reserved(s))throw new IllegalArgumentException("Invalid skill name");return s;}
 static boolean reserved(String s){return s.toUpperCase(Locale.ROOT).matches("(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\\..*)?");}
 static Path resolve(Path root,String rel)throws IOException{
  if(rel.isBlank()||rel.length()>1024||rel.indexOf('\\')>=0||rel.startsWith("/")||rel.indexOf(':')>=0)throw new IllegalArgumentException("Use a relative portable path");
  Path p=root;
  for(String part:rel.split("/",-1)){
   if(part.isEmpty()||part.equals(".")||part.equals("..")||part.startsWith(".")||part.endsWith(".")||part.endsWith(" ")||reserved(part)||part.chars().anyMatch(c->c<32||"<>\"|?*".indexOf(c)>=0))throw new IllegalArgumentException("Invalid path component");
   p=p.resolve(part);
   if(Files.isSymbolicLink(p)||Files.exists(p,LinkOption.NOFOLLOW_LINKS)&&!p.toRealPath().startsWith(root))throw new IllegalArgumentException("Linked paths are not allowed");
  }
  if(!p.normalize().startsWith(root))throw new IllegalArgumentException("Path escapes library");return p;
 }
 static void version(Path p,String expected)throws Exception{
  if(expected==null||!expected.matches("[a-f0-9]{64}")||!Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)||!sha(p).equals(expected))throw new IllegalArgumentException("VERSION_CONFLICT: reread document before modifying");
 }
 static void rollback(Path p,byte[] original,String expected)throws Exception{
  version(p,expected);
  if(original==null){Files.delete(p);return;}
  Path tmp=Files.createTempFile(p.getParent(),".megaskill-",".tmp");
  try{Files.write(tmp,original);version(p,expected);Files.move(tmp,p,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}
  finally{Files.deleteIfExists(tmp);}
 }
 static void write(Path p,String text,boolean create,String expected)throws Exception{
  if(create&&Files.exists(p,LinkOption.NOFOLLOW_LINKS))throw new IllegalArgumentException("ALREADY_EXISTS");
  if(!create)version(p,expected);
  Files.createDirectories(p.getParent());Path tmp=Files.createTempFile(p.getParent(),".megaskill-",".tmp");
  try{Files.writeString(tmp,text);
   if(create){ // Atomic create without replacement: use hard link if available.
    try{Files.createLink(p,tmp);}catch(UnsupportedOperationException|AccessDeniedException e){Files.move(tmp,p);}
   }else{
    // Windows readers/antivirus can temporarily deny an atomic replace. Never fall back to a non-atomic write.
    for(int attempt=0;;attempt++){
     version(p,expected);
     try{Files.move(tmp,p,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);break;}
     catch(AccessDeniedException e){if(attempt>=6)throw e;Thread.sleep(25L*(attempt+1));}
    }
   }
  }finally{Files.deleteIfExists(tmp);}
 }
}
