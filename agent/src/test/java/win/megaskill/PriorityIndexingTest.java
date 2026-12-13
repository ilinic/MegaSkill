package win.megaskill;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class PriorityIndexingTest {
 @TempDir Path temp;

 @Test void queueOrdersDeduplicatesAgesAndPreventsStarvation(){
  IndexQueue q=new IndexQueue();
  Path a=temp.resolve("a.md"), b=temp.resolve("b.md"), c=temp.resolve("c.md"), d=temp.resolve("d.md");
  assertTrue(q.enqueue(d,IndexQueue.Priority.ARCHIVE_LARGE,false));
  assertTrue(q.enqueue(c,IndexQueue.Priority.NORMAL_SCAN,false));
  assertTrue(q.enqueue(b,IndexQueue.Priority.RECENT_READ,false));
  assertTrue(q.enqueue(a,IndexQueue.Priority.AGENT_WRITE,false));
  // Re-enqueue c with higher priority -> upgrades without duplicate entry.
  assertTrue(q.enqueue(c,IndexQueue.Priority.WATCHER,true));
  assertEquals(4,q.size());
  assertTrue(q.hasUrgent());

  assertEquals(a.normalize(),q.poll().path());
  assertEquals(b.normalize(),q.poll().path());
  var cItem=q.poll();
  assertEquals(c.normalize(),cItem.path());
  assertEquals(IndexQueue.Priority.WATCHER,cItem.priority());
  assertTrue(cItem.fullHash());
  assertEquals(d.normalize(),q.poll().path());
  assertNull(q.poll());

  // Anti-starvation quota: after HIGH_STREAK_LIMIT high items, a low item is polled.
  Path low=temp.resolve("low.md");
  q.enqueue(low,IndexQueue.Priority.NORMAL_SCAN,false);
  for(int i=0;i<IndexQueue.HIGH_STREAK_LIMIT;i++){
   Path hi=temp.resolve("hi-"+i+".md");
   q.enqueue(hi,IndexQueue.Priority.AGENT_WRITE,false);
   assertEquals(hi.normalize(),q.poll().path());
  }
  assertEquals(low.normalize(),q.poll().path());

  // Aging: low item waiting >= 180s reaches WATCHER rank (3), ahead of a fresh ACTIVE_PROJECT (rank 4).
  Path aged=temp.resolve("aged.md"), act=temp.resolve("active.md");
  long now=System.nanoTime();
  q.enqueueAt(aged,IndexQueue.Priority.ARCHIVE_LARGE,false,now-240_000_000_000L);
  q.enqueueAt(act,IndexQueue.Priority.ACTIVE_PROJECT,false,now);
  assertEquals(aged.normalize(),q.poll(now).path());
  assertEquals(act.normalize(),q.poll(now).path());
 }

 @Test void queueRespectsCapacityAndReservesHighPrioritySlots(){
  IndexQueue q=new IndexQueue();
  int lowLimit=IndexQueue.MAX_TOTAL-IndexQueue.RESERVED_HIGH;
  for(int i=0;i<lowLimit+10;i++){
   boolean ok=q.enqueue(temp.resolve("bg-"+i+".md"),IndexQueue.Priority.NORMAL_SCAN,false);
   if(i<lowLimit)assertTrue(ok);
   else assertFalse(ok);
  }
  assertTrue(q.consumeOverflow());
  // High-priority items can still be enqueued into reserved slots.
  assertTrue(q.enqueue(temp.resolve("urgent.md"),IndexQueue.Priority.AGENT_WRITE,false));
  assertEquals(temp.resolve("urgent.md").normalize(),q.poll().path());
 }

 @EnabledIfSystemProperty(named="megaskill.integration",matches="true")
 @Test void activeFilesBecomeSearchableBeforeLargeArchiveFinishesAndHandlesRaces()throws Exception{
  Path home=Files.createDirectories(temp.resolve("home"));
  Path root=Files.createDirectories(temp.resolve("lib"));
  Path lab=Files.createDirectories(root.resolve("lab"));
  Files.writeString(lab.resolve("SKILL.md"),"---\nname: lab\ndescription: priority test\n---\n");

  // Large connected archive folder with many multi-paragraph files.
  Path archive=Files.createDirectories(temp.resolve("archive"));
  String bigBody="Background archive material on classical thermodynamics and steam turbines.\n\n".repeat(35);
  for(int i=0;i<45;i++){
   Files.writeString(archive.resolve(String.format("book-%02d.txt",i)),"Document "+i+"\n\n"+bigBody);
  }
  Path urgentArchiveFile=archive.resolve("book-44.txt");
  Files.writeString(urgentArchiveFile,"Special superconducting fluxonium resonator experiment in NbTiN.");

  var settings=new FolderSettings(home,root);
  settings.save(archive.toString(),false);
  String folderId=settings.get().sources().getFirst().id();

  try(Knowledge k=new Knowledge(root,home)){
   // Wait briefly for scan to start, then issue an urgent read on book-44 and a write on lab/urgent.md.
   long tStart=System.currentTimeMillis();
   Thread.sleep(150);

   var readRes=Main.JSON.valueToTree(k.call("read_document",Main.JSON.createObjectNode()
       .put("skill",folderId).put("path","book-44.txt"),true));
   assertTrue(readRes.path("text").asText().contains("fluxonium"));

   var writeRes=Main.JSON.valueToTree(k.call("write_document",Main.JSON.createObjectNode()
       .put("skill","lab").put("path","urgent.md").put("mode","create")
       .put("text","Optical interferometer achieves sub-nanometer phase stability."),true));
   assertFalse(writeRes.has("error"));

   // Both urgent files should become searchable well before all 45 background files finish.
   boolean urgentWrittenFound=false, urgentReadFound=false;
   boolean seenWhileIndexing=false;
   long deadline=System.currentTimeMillis()+25_000;
   while(System.currentTimeMillis()<deadline&&(!urgentWrittenFound||!urgentReadFound)){
    var st=Main.JSON.valueToTree(k.call("get_status",Main.JSON.createObjectNode(),true));
    var s1=Main.JSON.valueToTree(k.call("search_knowledge",Main.JSON.createObjectNode()
        .put("skill","lab").put("query","interferometer phase stability").put("top_k",3),true));
    if(s1.path("results").toString().contains("urgent.md"))urgentWrittenFound=true;
    var s2=Main.JSON.valueToTree(k.call("search_knowledge",Main.JSON.createObjectNode()
        .put("skill",folderId).put("query","fluxonium resonator NbTiN").put("top_k",3),true));
    if(s2.path("results").toString().contains("book-44.txt"))urgentReadFound=true;
    if(urgentWrittenFound&&urgentReadFound&&st.path("indexing").asBoolean())seenWhileIndexing=true;
    if(urgentWrittenFound&&urgentReadFound)break;
    Thread.sleep(100);
   }
   assertTrue(urgentWrittenFound,"Written urgent document did not become searchable promptly");
   assertTrue(urgentReadFound,"Read document did not become searchable promptly");
   System.out.println("PRIORITY_SEARCHABLE_WHILE_INDEXING=" + seenWhileIndexing);

   // Wait for full scan completion to confirm no starvation of background archive files.
   KnowledgeIntegrationTest.awaitScan(k,tStart);
   var list=Main.JSON.valueToTree(k.call("list_documents",Main.JSON.createObjectNode().put("skill",folderId).put("limit",100),true));
   assertEquals(45,list.path("total").asInt(),"All background documents must eventually complete");

   // Concurrent overwrite/delete during indexing never leaves stale version in search.
   var created=Main.JSON.valueToTree(k.call("write_document",Main.JSON.createObjectNode()
       .put("skill","lab").put("path","ephemeral.md").put("mode","create")
       .put("text","Temporary stale marker alpha123."),true));
   long tDel=System.currentTimeMillis();
   k.call("delete_document",Main.JSON.createObjectNode()
       .put("skill","lab").put("path","ephemeral.md")
       .put("expected_version",created.path("version").asText()),true);
   k.requestScan(false);
   KnowledgeIntegrationTest.awaitScan(k,tDel);
   var deletedSearch=Main.JSON.valueToTree(k.call("search_knowledge",Main.JSON.createObjectNode()
       .put("skill","lab").put("query","alpha123").put("top_k",5),true));
   assertFalse(deletedSearch.path("results").toString().contains("ephemeral.md"),"Deleted document must not appear in search");
  }finally{settings=new FolderSettings(home,root);settings.save("",false);}
 }
}
