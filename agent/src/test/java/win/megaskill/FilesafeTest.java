package win.megaskill;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;
class FilesafeTest {
 @TempDir Path dir;
 @Test void traversalAndVersions()throws Exception{
  Path root=dir.toRealPath();assertThrows(IllegalArgumentException.class,()->Filesafe.resolve(root,"../secret"));assertThrows(IllegalArgumentException.class,()->Filesafe.resolve(root,"C:/secret"));assertThrows(IllegalArgumentException.class,()->Filesafe.resolve(root,"a\\b"));assertThrows(IllegalArgumentException.class,()->Filesafe.resolve(root,"CON.txt"));
  Path p=Filesafe.resolve(root,"a/b.md");Filesafe.write(p,"original",true,null);String v=Filesafe.sha(p);
  assertThrows(IllegalArgumentException.class,()->Filesafe.write(p,"overwrite",true,null));
  Filesafe.write(p,"new",false,v);assertThrows(IllegalArgumentException.class,()->Filesafe.write(p,"stale",false,v));assertEquals("new",Files.readString(p));
 }
 @Test void toolSchema()throws Exception{
  assertThrows(IllegalArgumentException.class,()->Main.validate("search_knowledge",Main.JSON.readTree("{\"skill\":\"x\",\"query\":\"test\",\"top_k\":200}")));
  assertThrows(IllegalArgumentException.class,()->Main.validate("write_document",Main.JSON.readTree("{\"skill\":\"x\",\"path\":\"x.md\",\"text\":\"x\",\"mode\":\"bad\"}")));
  Main.validate("search_knowledge",Main.JSON.readTree("{\"skill\":\"x\",\"query\":\"test\"}"));
 }
}
