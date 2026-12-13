package win.megaskill;
import java.nio.file.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
@EnabledIfSystemProperty(named="megaskill.integration",matches="true")
class FolderIntegrationTest {
 @TempDir Path temp;
 @Test void attachedFolderSearchHistoryDisconnectAndRemoteBoundary()throws Exception{
  Path home=Path.of(System.getProperty("megaskill.test.home",temp.resolve("home").toString()));
  Path root=Files.createDirectories(temp.resolve("library")),project=Files.createDirectories(temp.resolve("project"));
  Path file=Files.writeString(project.resolve("research.md"),"Initial research experiment on semiconductor photonics.");
  Files.writeString(project.resolve("notes.txt"),"Plain text note on optical modulators.");
  Files.writeString(project.resolve("metrics.json"),"{\"latency_ms\": 12.4, \"note\": \"json dump\"}");
  Files.writeString(project.resolve("credentials.txt"),"secret marker");
  var settings=new FolderSettings(Files.createDirectories(home),root);
  settings.save(project.toString(),false);
  String id=settings.get().sources().getFirst().id();
  long start=System.currentTimeMillis()-1;
  try(var k=new Knowledge(root,home)){
   KnowledgeIntegrationTest.awaitScan(k,start);
   var query=Main.JSON.createObjectNode().put("skill",id).put("query","semiconductor photonics");
   var args=Main.JSON.createObjectNode().put("skill",id).put("path","research.md");
   assertEquals("research.md",Main.JSON.valueToTree(k.call("search_knowledge",query,true)).at("/results/0/path").asText());
   var docsList=Main.JSON.valueToTree(k.call("list_documents",Main.JSON.createObjectNode().put("skill",id),true)).path("items").toString();
   assertTrue(docsList.contains("research.md"));
   assertTrue(docsList.contains("notes.txt"));
   assertFalse(docsList.contains("metrics.json"));
   assertTrue(Main.JSON.valueToTree(k.call("list_skills",Main.JSON.createObjectNode(),true)).toString().contains(id));
   assertFalse(Main.JSON.valueToTree(k.callRemote("list_skills",Main.JSON.createObjectNode(),true)).toString().contains(id));
   assertThrows(IllegalArgumentException.class,()->k.callRemote("search_knowledge",query,true));
   assertThrows(IllegalArgumentException.class,()->k.callRemote("get_history",args,true));
   assertThrows(IllegalArgumentException.class,()->k.call("write_document",args.deepCopy().put("mode","create").put("text","changed"),true));
   assertThrows(IllegalArgumentException.class,()->k.call("read_document",args.deepCopy().put("path","credentials.txt"),true));
   assertEquals(1,Main.JSON.valueToTree(k.call("get_history",args,true)).path("items").size());
   long edit=System.currentTimeMillis();Files.writeString(file,"Second research experiment on optical computing.");
   k.requestScan(true);KnowledgeIntegrationTest.awaitScan(k,edit);
   assertEquals(2,Main.JSON.valueToTree(k.call("get_history",args,true)).path("items").size());
   long detach=System.currentTimeMillis();k.saveSettings("",false);KnowledgeIntegrationTest.awaitScan(k,detach);
   assertThrows(IllegalArgumentException.class,()->k.call("search_knowledge",query,true));
   assertTrue(Files.exists(file));
   long attach=System.currentTimeMillis();k.saveSettings(project.toString(),false);KnowledgeIntegrationTest.awaitScan(k,attach);
   assertEquals(2,Main.JSON.valueToTree(k.call("get_history",args,true)).path("items").size());
   assertEquals("Second research experiment on optical computing.",Main.JSON.valueToTree(k.call("read_document",args,true)).path("text").asText());
  }
  settings=new FolderSettings(home,root);settings.save("",false);
 }
 @Test void parentFolderDoesNotReindexOrExposeManagedLibrary()throws Exception{
  Path home=Path.of(System.getProperty("megaskill.test.home",temp.resolve("home").toString()));
  Path docs=Files.createDirectories(temp.resolve("Documents"));
  Path root=Files.createDirectories(docs.resolve("MegaSkills")),lab=Files.createDirectories(root.resolve("lab"));
  Path project=Files.createDirectories(docs.resolve("project"));
  Files.writeString(lab.resolve("SKILL.md"),"Lab instructions");
  Files.writeString(lab.resolve("data.md"),"Managed scientific evidence");
  Files.writeString(project.resolve("note.md"),"Independent optical experiment");
  var settings=new FolderSettings(Files.createDirectories(home),root);
  settings.save(project+"\n\""+docs+"\"\n"+root,false);
  String id=settings.get().sources().getFirst().id();
  long start=System.currentTimeMillis()-1;
  try(var k=new Knowledge(root,home)){
   KnowledgeIntegrationTest.awaitScan(k,start);
   var args=Main.JSON.createObjectNode().put("skill",id);
   var list=Main.JSON.valueToTree(k.call("list_documents",args,true));
   assertEquals(1,list.path("items").size());
   assertEquals("project/note.md",list.at("/items/0").asText());
   assertEquals(3,Main.JSON.valueToTree(k.call("get_status",Main.JSON.createObjectNode(),true)).path("indexed_files").asInt());
   assertThrows(IllegalArgumentException.class,()->k.call("read_document",args.deepCopy().put("path","MegaSkills/lab/data.md"),true));
   var managed=Main.JSON.createObjectNode().put("skill","lab").put("path","data.md");
   assertEquals("Managed scientific evidence",Main.JSON.valueToTree(k.call("read_document",managed,true)).path("text").asText());
   assertEquals(1,Main.JSON.valueToTree(k.call("get_history",managed,true)).path("items").size());
   assertFalse(Main.JSON.valueToTree(k.callRemote("list_skills",Main.JSON.createObjectNode(),true)).toString().contains(id));
  }finally{settings=new FolderSettings(home,root);settings.save("",false);}
 }
 @Test void changingRootPreservesDocumentHistoryAndIdentity()throws Exception{
  Path home=Path.of(System.getProperty("megaskill.test.home",temp.resolve("home").toString()));
  Path root=Files.createDirectories(temp.resolve("library")),parent=Files.createDirectories(temp.resolve("docs"));
  Path child=Files.createDirectories(parent.resolve("project")),file=Files.writeString(child.resolve("idea.md"),"First hypothesis.");
  var settings=new FolderSettings(Files.createDirectories(home),root);
  settings.save(child.toString(),false);
  String firstId=settings.get().sources().getFirst().id();
  try(var k=new Knowledge(root,home)){
   KnowledgeIntegrationTest.awaitScan(k,System.currentTimeMillis()-5000);
   var args=Main.JSON.createObjectNode().put("skill",firstId).put("path","idea.md");
   var first=Main.JSON.valueToTree(k.call("get_history",args,true)).at("/items/0");
   int rev=first.path("revision").asInt();assertTrue(rev>0);
   long edit=System.currentTimeMillis();
   long reconcile=Main.JSON.valueToTree(k.call("get_status",Main.JSON.createObjectNode(),true)).path("last_reconcile_ms").asLong();
   Files.writeString(file,"Second hypothesis.");
   // External watcher must pick up ordinary edits without requesting a full scan.
   long deadline=System.currentTimeMillis()+15000;
   while(System.currentTimeMillis()<deadline&&Main.JSON.valueToTree(k.call("get_history",args,true)).path("items").size()<2)Thread.sleep(100);
   assertEquals(2,Main.JSON.valueToTree(k.call("get_history",args,true)).path("items").size());
   KnowledgeIntegrationTest.awaitScan(k,edit);
   assertEquals(reconcile,Main.JSON.valueToTree(k.call("get_status",Main.JSON.createObjectNode(),true)).path("last_reconcile_ms").asLong());
   long change=System.currentTimeMillis();k.saveSettings(parent.toString(),false);
   String parentId=k.folders.get().sources().getFirst().id();KnowledgeIntegrationTest.awaitScan(k,change);
   var moved=args.deepCopy().put("skill",parentId).put("path","project/idea.md");
   var history=Main.JSON.valueToTree(k.call("get_history",moved,true));
   assertEquals(2,history.path("items").size());
   assertEquals(rev,history.at("/items/1/revision").asInt());
   assertEquals(1,Main.JSON.valueToTree(k.call("list_documents",Main.JSON.createObjectNode().put("skill",parentId),true)).path("total").asInt());
   assertThrows(IllegalArgumentException.class,()->k.call("get_history",args,true));
   change=System.currentTimeMillis();k.saveSettings(child.toString(),false);KnowledgeIntegrationTest.awaitScan(k,change);
   assertEquals(rev,Main.JSON.valueToTree(k.call("get_history",args,true)).at("/items/1/revision").asInt());
   assertEquals(2,Main.JSON.valueToTree(k.call("get_history",args,true)).path("items").size());
  }finally{settings=new FolderSettings(home,root);settings.save("",false);}
 }
}
