package win.megaskill;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class IndexErrorPrivacyTest {
 @Test void connectedFolderErrorIsRedactedForRemoteStatus(){
  String local="Index error: folder-private-a1b2/project/note.pdf (SQLException)";
  assertEquals("Connected folder indexing error",Knowledge.publicIndexError(local));
  assertFalse(Knowledge.publicIndexError(local).contains("note.pdf"));
 }
 @Test void managedSkillErrorRemainsUnchanged(){
  String msg="Index error: research/knowledge/note.pdf (IOException)";
  assertEquals(msg,Knowledge.publicIndexError(msg));
 }
}
