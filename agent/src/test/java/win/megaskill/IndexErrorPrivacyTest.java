package win.megaskill;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class IndexErrorPrivacyTest {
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
}
