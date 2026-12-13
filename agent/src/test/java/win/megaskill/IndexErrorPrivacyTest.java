package win.megaskill;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;

class IndexErrorPrivacyTest {
 @TempDir Path temp;

 @Test void backgroundFileFailuresDoNotChangeTrayPresentation(){
  var status=Main.JSON.createObjectNode().put("indexed_files",42).put("indexing",false)
      .put("watching",true).put("errors",2).put("last_error","private/file.pdf");
  assertEquals("Ready",DesktopTray.indexState(status));
  assertEquals("42 files, watching for changes",DesktopTray.indexSummary(status));
  status.put("indexing",true);
  assertEquals("Indexing",DesktopTray.indexState(status));
  assertEquals("42 files, indexing...",DesktopTray.indexSummary(status));
 }

 @Test void missingWatcherIsNotReportedAsWatching(){
  var status=Main.JSON.createObjectNode().put("indexed_files",42).put("indexing",false).put("watching",false);
  assertEquals("42 files, idle",DesktopTray.indexSummary(status));
 }

 @Test void directToolErrorsAreReturnedToCaller()throws Exception{
  Path root=Files.createDirectories(temp.resolve("lib"));
  Path home=Files.createDirectories(temp.resolve("home"));
  Path skill=Files.createDirectories(root.resolve("demo"));
  Files.writeString(skill.resolve("SKILL.md"),"Demo");
  try(History h=new History(home,root,String::length)){
   var missing=assertThrows(IllegalArgumentException.class,
       ()->h.get("demo","missing.md",Main.JSON.createObjectNode().put("revision",99)));
   assertEquals("REVISION_NOT_FOUND",missing.getMessage());
   var conflict=assertThrows(IllegalArgumentException.class,
       ()->h.addEvent("demo",Main.JSON.createObjectNode().put("idea","H1").put("status","hypothesis")
           .put("note","first").put("expected_version","0".repeat(64))));
   assertTrue(conflict.getMessage().startsWith("VERSION_CONFLICT"));
  }
  assertThrows(IllegalArgumentException.class,
      ()->Main.validate("read_document",Main.JSON.createObjectNode().put("skill","demo")));
 }
}
