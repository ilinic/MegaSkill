package win.megaskill;

import com.fasterxml.jackson.databind.JsonNode;
import org.apache.lucene.analysis.standard.StandardAnalyzer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;

class TemporalProgressTest {
 @TempDir Path temp;

 @Test void prioritizesManagedSkillsAndEnforcesGenerationCas()throws Exception{
  Path home=Files.createDirectories(temp.resolve("home"));
  Path lib=Files.createDirectories(temp.resolve("lib"));
  Path dummy=Files.writeString(lib.resolve("dummy.md"),"x");
  var attrs=Files.readAttributes(dummy,BasicFileAttributes.class);
  try(History h=new History(home,lib,String::length)){
   h.record("folder-abc123","ext.md",Filesafe.sha("ext"),"ext",attrs,"scan","filesystem",null,true);
   h.record("lab","managed.md",Filesafe.sha("m1"),"m1",attrs,"scan","filesystem",null,true);
   assertEquals(2L,TemporalStore.queueCount(h));

   var jobs=TemporalStore.jobs(h,List.of("folder-abc123"),10);
   assertEquals(2,jobs.size());
   // Managed skill must come before folder-* even if its document ID is larger.
   assertEquals("lab",jobs.get(0).skill());
   assertEquals("folder-abc123",jobs.get(1).skill());

   // Update managed.md before acknowledging stale generation -> CAS must NOT clear generation=2!
   var staleManaged=List.of(jobs.get(0));
   h.record("lab","managed.md",Filesafe.sha("m2"),"m2",attrs,"write","mcp",null,true);
   TemporalStore.acknowledge(h,staleManaged);
   assertFalse(TemporalStore.ready(h,"lab"),"Stale generation ack must not mark updated document ready");

   // Now acknowledge current jobs -> clears both.
   var currentJobs=TemporalStore.jobs(h,List.of("folder-abc123"),10);
   assertEquals(2,currentJobs.size());
   TemporalStore.acknowledge(h,currentJobs);
   assertTrue(TemporalStore.ready(h,"lab"));
   assertEquals(0L,TemporalStore.queueCount(h));
  }
 }

 @Test void skipsActiveDocumentWithoutAcknowledgingUntilReleased()throws Exception{
  Path home=Files.createDirectories(temp.resolve("home-skip"));
  Path lib=Files.createDirectories(temp.resolve("lib-skip"));
  Path f=Files.writeString(lib.resolve("dummy.md"),"x");
  var attrs=Files.readAttributes(f,BasicFileAttributes.class);
  try(History h=new History(home,lib,String::length);
      StandardAnalyzer qa=new StandardAnalyzer()){
   var head=h.record("lab","doc.md",Filesafe.sha("abc"),"abc",attrs,"scan","filesystem",null,true);
   var skippedId=new java.util.concurrent.atomic.AtomicLong(head.document());
   try(TemporalIndex ti=new TemporalIndex(home,lib,h,null,qa,()->false,()->false,List::of,id->id==skippedId.get())){
    ti.sync();
    // Active document was skipped and stays in temporal_dirty unacknowledged.
    assertEquals(1L,TemporalStore.queueCount(h));
    assertFalse(ti.ready("lab"));
   }
  }
 }

 @EnabledIfSystemProperty(named="megaskill.integration",matches="true")
 @Test void advancesCooperativelyYieldsToUrgentAndSwitchesExactVsAnn()throws Exception{
  Path home=Files.createDirectories(temp.resolve("home-int"));
  Path lib=Files.createDirectories(temp.resolve("lib-int"));
  Path lab=Files.createDirectories(lib.resolve("lab"));
  Files.writeString(lab.resolve("SKILL.md"),"Lab");
  Path f1=Files.writeString(lab.resolve("a.md"),"Cryogenic superconducting cavity Q-factor measurement.");
  Path f2=Files.writeString(lab.resolve("b.md"),"Photonic crystal waveguide dispersion engineering.");
  var attrs=Files.readAttributes(f1,BasicFileAttributes.class);

  AtomicBoolean urgent=new AtomicBoolean(false);
  AtomicBoolean bgScanning=new AtomicBoolean(true);

  try(Embedder emb=new Embedder(home);
      History h=new History(home,lib,emb::tokens);
      StandardAnalyzer qa=new StandardAnalyzer()){
   var rev1=h.record("lab","a.md",Filesafe.sha("Cryogenic superconducting cavity Q-factor measurement."),
       "Cryogenic superconducting cavity Q-factor measurement.",attrs,"scan","filesystem",null,true);
   var rev2=h.record("lab","b.md",Filesafe.sha("Photonic crystal waveguide dispersion engineering."),
       "Photonic crystal waveguide dispersion engineering.",attrs,"scan","filesystem",null,true);

   // While urgent=true, TemporalIndex defers and search_at_date uses exact_history fallback.
   urgent.set(true);
   try(TemporalIndex ti=new TemporalIndex(home,lib,h,emb,qa,urgent::get,bgScanning::get,List::of)){
    ti.sync();
    assertFalse(ti.ready("lab"));
    float[] qv=emb.embed("query: superconducting cavity");
    assertNull(ti.search("lab","superconducting cavity",rev1.time(),qv,5));
    var exact=Main.JSON.valueToTree(HistorySearch.search(h,emb,"lab","superconducting cavity",rev1.time(),qv,5));
    assertEquals("exact_history",exact.path("retrieval_mode").asText());
    assertFalse(exact.path("approximate").asBoolean());
    assertEquals(rev1.id(),exact.at("/results/0/revision").asInt());

    // Clear urgent while bgScanning is STILL true -> cooperative progress finishes dirty queue!
    urgent.set(false);
    ti.sync();
    assertTrue(ti.ready("lab"),"Historical index must advance during background scanning");

    var ann=Main.JSON.valueToTree(ti.search("lab","superconducting cavity",rev1.time(),qv,5));
    assertEquals("temporal_ann",ann.path("retrieval_mode").asText());
    assertTrue(ann.path("approximate").asBoolean());
    assertEquals(rev1.id(),ann.at("/results/0/revision").asInt());

    // Edit + delete + restore across timestamps -> exact fallback while dirty, then temporal_ann once synced.
    bgScanning.set(false);
    var rev3=h.record("lab","a.md",Filesafe.sha("Graphene Josephson junction bolometer."),
        "Graphene Josephson junction bolometer.",attrs,"replace","mcp",null,true);
    assertFalse(ti.ready("lab"));
    assertNull(ti.search("lab","Graphene bolometer",rev3.time(),emb.embed("query: Graphene bolometer"),5));
    ti.sync();
    assertTrue(ti.ready("lab"));
    var afterEdit=Main.JSON.valueToTree(ti.search("lab","Graphene bolometer",rev3.time(),emb.embed("query: Graphene bolometer"),5));
    assertEquals(rev3.id(),afterEdit.at("/results/0/revision").asInt());
    var beforeEdit=Main.JSON.valueToTree(ti.search("lab","superconducting cavity",rev1.time(),qv,5));
    assertEquals(rev1.id(),beforeEdit.at("/results/0/revision").asInt());

    var del=h.delete("lab","a.md","mcp");
    ti.sync();
    var afterDel=Main.JSON.valueToTree(ti.search("lab","Graphene bolometer",del.time(),emb.embed("query: Graphene bolometer"),5));
    assertFalse(afterDel.path("results").toString().contains("a.md"));
   }
  }
 }
}
