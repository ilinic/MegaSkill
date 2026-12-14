package win.megaskill;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
class AnalysisQueueTest {
 @TempDir Path temp;
 static void cacheVector(History h,History.AnalysisJob job)throws Exception{
  float[] v=new float[Embedder.DIM];v[0]=1;
  try(var c=h.open();var p=History.sql(c,"INSERT OR REPLACE INTO embeddings(chunk,model,vector) VALUES(?,?,?)",job.chunk(),History.MODEL,History.encode(v))){p.executeUpdate();}
 }
 @Test void persistsAndDoesNotRepeatUnchangedChunksOrInventVerification()throws Exception{
  Path lib=Files.createDirectories(temp.resolve("lib")),home=Files.createDirectories(temp.resolve("home"));
  Path file=Files.writeString(lib.resolve("doc.md"),"Hypothesis one.\n\nSecond paragraph.");
  try(var h=new History(home,lib,String::length)){
   String body=Files.readString(file);
   var first=h.record("lab","doc.md",Filesafe.sha(body),body,Files.readAttributes(file,BasicFileAttributes.class),"scan","filesystem",null,true);
   var job=h.nextAnalysis(java.util.List.of());
   assertEquals(first.id(),job.revision());
   cacheVector(h,job);
   h.finishAnalysis(job,"Hypothesis one.");
   h.finishAnalysis(job,"Hypothesis one."); // retry idempotency
   h.finishAnalysis(h.nextAnalysis(java.util.List.of()),null);
   assertNull(h.nextAnalysis(java.util.List.of()));
   String newer="Hypothesis two.\n\nSecond paragraph.";
   h.record("lab","doc.md",Filesafe.sha(newer),newer,Files.readAttributes(file,BasicFileAttributes.class),"scan","filesystem",null,true);
  }
  try(var h=new History(home,lib,String::length)){
   var next=h.nextAnalysis(java.util.List.of());assertNotNull(next);
   assertTrue(next.body().contains("Hypothesis two."));
   cacheVector(h,next);
   h.finishAnalysis(next,"Hypothesis two.");
   assertNull(h.nextAnalysis(java.util.List.of()));
   var events=Main.JSON.valueToTree(h.events("lab",Main.JSON.createObjectNode()));
   assertEquals(2,events.path("items").size());
   assertEquals("hypothesis",events.at("/items/0/status").asText());
   assertEquals("local-model",events.at("/items/0/author").asText());
   assertTrue(events.at("/items/0/note").asText().contains("Possible related candidate IDs"));
  }
 }
 @Test void stopsRetryingAfterMaxAttempts()throws Exception{
  Path lib=Files.createDirectories(temp.resolve("lib2")),home=Files.createDirectories(temp.resolve("home2"));
  Path file=Files.writeString(lib.resolve("doc.md"),"A proposed hypothesis with bad output.");
  try(var h=new History(home,lib,String::length)){
   String body=Files.readString(file);
   h.record("lab","doc.md",Filesafe.sha(body),body,Files.readAttributes(file,BasicFileAttributes.class),"scan","filesystem",null,true);
   var job=h.nextAnalysis(java.util.List.of());
   assertNotNull(job);
   for(int i=0;i<History.MAX_ANALYSIS_RETRIES;i++)h.deferAnalysis(job);
   assertNull(h.nextAnalysis(java.util.List.of()));
   try(var c=h.open();var p=History.sql(c,"SELECT count(*) FROM analysis_retry");var r=p.executeQuery()){
    assertTrue(r.next());
    assertEquals(0,r.getInt(1));
   }
  }
 }
 @Test void prioritizesManagedAndNewestLiveRevisionsAndSkipsDeleted()throws Exception{
  Path lib=Files.createDirectories(temp.resolve("lib3")),home=Files.createDirectories(temp.resolve("home3"));
  Path file=Files.writeString(lib.resolve("doc.md"),"A proposed design one.\n\nAnother proposed design.");
  var attrs=Files.readAttributes(file,BasicFileAttributes.class);
  try(var h=new History(home,lib,String::length)){
   h.record("folder-ext1","ext.md",Filesafe.sha("Hypothesis in external folder."),"Hypothesis in external folder.",attrs,"scan","filesystem",null,true);
   h.record("lab","old.md",Filesafe.sha("Hypothesis older managed."),"Hypothesis older managed.",attrs,"scan","filesystem",null,true);
   h.record("lab","new.md",Filesafe.sha("Hypothesis newest managed."),"Hypothesis newest managed.",attrs,"scan","filesystem",null,true);
   var first=h.nextAnalysis(java.util.List.of("folder-ext1"));
   assertNotNull(first);
   assertEquals("lab",first.skill());
   assertEquals("new.md",first.path());
   h.delete("lab","new.md","editor");
   var second=h.nextAnalysis(java.util.List.of("folder-ext1"));
   assertNotNull(second);
   assertEquals("old.md",second.path());
   h.finishAnalysis(second,null);
   var third=h.nextAnalysis(java.util.List.of("folder-ext1"));
   assertNotNull(third);
   assertEquals("folder-ext1",third.skill());
   assertNull(h.nextAnalysis(java.util.List.of()));
  }
 }
 @Test void buildsDocumentCardsDetectsSupersedeAndBuildsKnowledgeMap()throws Exception{
  Path lib=Files.createDirectories(temp.resolve("lib4")),home=Files.createDirectories(temp.resolve("home4"));
  Path file=Files.writeString(lib.resolve("doc.md"),"# Draft\n\nInitial design.");
  var attrs=Files.readAttributes(file,BasicFileAttributes.class);
  try(var h=new History(home,lib,String::length)){
   h.record("folder-ext1","books/guide.pdf",Filesafe.sha("Guide text"),"Guide text",attrs,"scan","filesystem",null,true);
   var oldHead=h.record("lab","specs/v1.md",Filesafe.sha("# V1\n\nOld spec details."),
       "# V1\n\nOld spec details.",attrs,"scan","filesystem",null,true);
   var job1=h.nextCardJob(java.util.List.of("folder-ext1"));
   assertNotNull(job1);
   assertEquals("lab",job1.skill());
   assertEquals("specs/v1.md",job1.path());
   float[] v=new float[Embedder.DIM]; v[0]=1;
   assertEquals(1,h.saveDocumentCard(job1,new LocalModel.CardDraft("spec","Lab Spec","Old spec.",java.util.List.of("spec","спека"),"Lab v1 spec."),v));

   // Deferred card stops after MAX_ANALYSIS_RETRIES for the same revision, resets on new revision.
   var jobFolder=h.nextCardJob(java.util.List.of("folder-ext1"));
   assertNotNull(jobFolder);
   assertEquals("folder-ext1",jobFolder.skill());
   for(int i=0;i<History.MAX_ANALYSIS_RETRIES;i++)h.deferDocumentCard(jobFolder);
   assertNull(h.nextCardJob(java.util.List.of("folder-ext1")));
   h.record("folder-ext1","books/guide.pdf",Filesafe.sha("Updated guide"),"Updated guide",attrs,"scan","filesystem",null,true);
   assertNotNull(h.nextCardJob(java.util.List.of("folder-ext1")));

   // Newer spec finds old one as supersede candidate and marks it superseded.
   var newHead=h.record("lab","specs/v2.md",Filesafe.sha("# V2\n\nUpdated spec details."),
       "# V2\n\nUpdated spec details.",attrs,"scan","filesystem",null,true);
   var job2=h.nextCardJob(java.util.List.of());
   assertNotNull(job2);
   assertEquals("specs/v2.md",job2.path());
   h.saveDocumentCard(job2,new LocalModel.CardDraft("spec","Lab Spec v2","Updated spec.",java.util.List.of("spec","обновление"),"Lab v2 spec."),v);
   var cands=h.findSupersedeCandidates(newHead.document(),newHead.id(),"lab","specs/v2.md","spec",v,2);
   assertEquals(1,cands.size());
   assertEquals(oldHead.document(),cands.getFirst().document());
   assertTrue(h.markSuperseded(oldHead.document(),newHead.document(),"specs/v2.md","Replaced by v2"));
   var oldCard=h.documentCard(oldHead.document());
   assertNotNull(oldCard);
   assertEquals("specs/v2.md",oldCard.supersededByPath());

   // Knowledge map groups specs and omits superseded from active highlights.
   var map=Main.JSON.valueToTree(h.knowledgeMap("lab",null,null,10,3));
   assertEquals(2,map.path("total_documents").asInt());
   assertEquals(2,map.path("carded_documents").asInt());
   assertEquals(1,map.path("superseded_documents").asInt());
   assertEquals(1,map.at("/groups/0/active_documents").asInt());
   assertEquals("specs/v2.md",map.at("/groups/0/highlights/0/path").asText());
  }
 }
 @Test void guardsSupersedeCandidatesAndCleansFalseSupersededOnStartup()throws Exception{
  Path lib=Files.createDirectories(temp.resolve("lib5")),home=Files.createDirectories(temp.resolve("home5"));
  Path file=Files.writeString(lib.resolve("doc.md"),"seed");
  var attrs=Files.readAttributes(file,BasicFileAttributes.class);
  float[] base=new float[Embedder.DIM]; base[0]=1f;
  // Two distinct vectors each having dot = 0.86 with base, and dot = 0.7396 with each other
  float[] sim86a=new float[Embedder.DIM]; sim86a[0]=0.86f; sim86a[1]=(float)Math.sqrt(1.0-0.86*0.86);
  float[] sim86b=new float[Embedder.DIM]; sim86b[0]=0.86f; sim86b[2]=(float)Math.sqrt(1.0-0.86*0.86);
  long skillDoc,logDoc,noteDoc,specDoc,newerSpecDoc;
  try(var h=new History(home,lib,String::length)){
   var skillH=h.record("lab","SKILL.md",Filesafe.sha("skill"),"skill",attrs,"scan","filesystem",null,true);
   var logH=h.record("lab","knowledge/project-log.md",Filesafe.sha("log"),"log",attrs,"scan","filesystem",null,true);
   var noteH=h.record("lab","knowledge/discovery-spec-v1-0.md",Filesafe.sha("note"),"note",attrs,"scan","filesystem",null,true);
   var specH=h.record("lab","knowledge/discovery-spec-draft.md",Filesafe.sha("spec"),"spec",attrs,"scan","filesystem",null,true);
   skillDoc=skillH.document(); logDoc=logH.document(); noteDoc=noteH.document(); specDoc=specH.document();
   h.saveDocumentCard(new History.CardJob(skillDoc,skillH.id(),"lab","SKILL.md","skill"),new LocalModel.CardDraft("spec","Lab","Skill.",java.util.List.of(),"Skill"),base);
   h.saveDocumentCard(new History.CardJob(logDoc,logH.id(),"lab","knowledge/project-log.md","log"),new LocalModel.CardDraft("log","Log","Log.",java.util.List.of(),"Log"),base);
   h.saveDocumentCard(new History.CardJob(noteDoc,noteH.id(),"lab","knowledge/discovery-spec-v1-0.md","note"),new LocalModel.CardDraft("note","Note","Note.",java.util.List.of(),"Note"),base);
   h.saveDocumentCard(new History.CardJob(specDoc,specH.id(),"lab","knowledge/discovery-spec-draft.md","spec"),new LocalModel.CardDraft("spec","Spec","Draft.",java.util.List.of(),"Draft"),base);

   // Different filename prefix with similarity 0.86 -> rejected (< 0.90)
   var otherH=h.record("lab","knowledge/initial-corpus-strategy.md",Filesafe.sha("strat"),"strat",attrs,"scan","filesystem",null,true);
   h.saveDocumentCard(new History.CardJob(otherH.document(),otherH.id(),"lab","knowledge/initial-corpus-strategy.md","strat"),new LocalModel.CardDraft("spec","Strategy","Strat.",java.util.List.of(),"Strat"),sim86a);
   assertTrue(h.findSupersedeCandidates(otherH.document(),otherH.id(),"lab","knowledge/initial-corpus-strategy.md","spec",sim86a,5).isEmpty());

   // Same filename prefix (discovery-spec-*) with similarity 0.86 -> matches only same doc_type non-protected spec
   var newSpecH=h.record("lab","knowledge/discovery-spec-v1-1.md",Filesafe.sha("spec11"),"spec11",attrs,"scan","filesystem",null,true);
   newerSpecDoc=newSpecH.document();
   h.saveDocumentCard(new History.CardJob(newerSpecDoc,newSpecH.id(),"lab","knowledge/discovery-spec-v1-1.md","spec11"),new LocalModel.CardDraft("spec","Spec 1.1","Spec 1.1.",java.util.List.of(),"Spec 1.1"),sim86b);
   var cands=h.findSupersedeCandidates(newerSpecDoc,newSpecH.id(),"lab","knowledge/discovery-spec-v1-1.md","spec",sim86b,5);
   assertEquals(1,cands.size());
   assertEquals(specDoc,cands.getFirst().document());

   // Simulate legacy false superseded flags before restart (including same-type spec with different prefix & sim < 0.90)
   assertTrue(h.markSuperseded(skillDoc,newerSpecDoc,"knowledge/discovery-spec-v1-1.md","false"));
   assertTrue(h.markSuperseded(logDoc,newerSpecDoc,"knowledge/discovery-spec-v1-1.md","false"));
   assertTrue(h.markSuperseded(noteDoc,newerSpecDoc,"knowledge/discovery-spec-v1-1.md","false"));
   assertTrue(h.markSuperseded(otherH.document(),newerSpecDoc,"knowledge/discovery-spec-v1-1.md","false same-type"));
   assertTrue(h.markSuperseded(specDoc,newerSpecDoc,"knowledge/discovery-spec-v1-1.md","valid"));
  }
  // On restart, false superseded flags (SKILL.md, log, different doc_type, low-sim different prefix) are cleared; valid same-type spec remains.
  try(var h=new History(home,lib,String::length)){
   assertNull(h.documentCard(skillDoc).supersededByDocument());
   assertNull(h.documentCard(logDoc).supersededByDocument());
   assertNull(h.documentCard(noteDoc).supersededByDocument());
   assertNull(h.documentCard(h.head("lab","knowledge/initial-corpus-strategy.md").document()).supersededByDocument());
   assertEquals(newerSpecDoc,h.documentCard(specDoc).supersededByDocument());
  }
 }
}
