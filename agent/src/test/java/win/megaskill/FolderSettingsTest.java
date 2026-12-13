package win.megaskill;
import java.nio.file.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class FolderSettingsTest {
 @TempDir Path temp;
 @Test void savesPathsAndModelAndKeepsOriginalFiles()throws Exception{
  Path home=Files.createDirectories(temp.resolve("home")),lib=Files.createDirectories(temp.resolve("library"));
  Path project=Files.createDirectories(temp.resolve("project"));
  Path doc=Files.writeString(project.resolve("note.md"),"example");
  var settings=new FolderSettings(home,lib);
  assertFalse(settings.get().localModel());
  settings.save(project.toString(),true);
  String id=settings.get().sources().getFirst().id();
  assertTrue(id.startsWith("folder-"));
  assertEquals(id,new FolderSettings(home,lib).get().sources().getFirst().id());
  assertTrue(new FolderSettings(home,lib).get().localModel());
  settings.save("",false);
  assertTrue(settings.get().sources().isEmpty());
  assertEquals("example",Files.readString(doc));
  settings.save(project.toString(),false);
  assertEquals(id,settings.get().sources().getFirst().id());
 }
 @Test void rejectsOverlapsAndSkipsPrivateAndGeneratedFiles()throws Exception{
  Path home=Files.createDirectories(temp.resolve("home")),lib=Files.createDirectories(temp.resolve("library"));
  Path project=Files.createDirectories(temp.resolve("project")),nested=Files.createDirectories(project.resolve("src"));
  Path doc=Files.writeString(nested.resolve("note.md"),"example");
  Files.writeString(project.resolve(".env"),"secret");
  Files.writeString(project.resolve("passwords.txt"),"secret");
  Files.writeString(Files.createDirectories(project.resolve("node_modules")).resolve("a.js"),"generated");
  var settings=new FolderSettings(home,lib);
  assertThrows(IllegalArgumentException.class,()->settings.save(temp.toString(),false));
  assertThrows(IllegalArgumentException.class,()->settings.save(project+"\n"+nested,false));
  assertThrows(IllegalArgumentException.class,()->settings.save("relative/path",false));
  settings.save(project.toString(),false);
  var src=settings.get().sources().getFirst();
  assertEquals(java.util.List.of(doc.toRealPath()),FolderSettings.files(src));
 }
}
