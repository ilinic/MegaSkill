package win.megaskill;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.Charset;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Real ONNX model + Lucene end-to-end test (MS-02). Opt-in because it downloads ~135 MB on first use:
 *   mvn -f agent/pom.xml test -Dmegaskill.integration=true [-Dmegaskill.test.home=<cache dir with models/>]
 */
@EnabledIfSystemProperty(named="megaskill.integration",matches="true")
class KnowledgeIntegrationTest {
 @TempDir Path temp;
 static JsonNode call(Knowledge k,String tool,String json)throws Exception{return Main.JSON.valueToTree(Main.invoke(k,tool,Main.JSON.readTree(json),true));}
 static void awaitScan(Knowledge k,long after)throws Exception{
  long deadline=System.currentTimeMillis()+120_000;
  while(System.currentTimeMillis()<deadline){JsonNode s=call(k,"get_status","{}");if(!s.path("indexing").asBoolean()&&s.path("last_scan_ms").asLong()>after)return;Thread.sleep(200);}
  fail("Index scan did not finish");
 }
 static List<String> paths(JsonNode r){List<String> out=new ArrayList<>();r.path("results").forEach(x->out.add(x.path("path").asText()));return out;}

 @Test void indexSearchEditDeleteAndRestart()throws Exception{
  Path home=Path.of(System.getProperty("megaskill.test.home",temp.resolve("home").toString()));
  Path root=temp.resolve("lib"),skill=root.resolve("demo");Files.createDirectories(skill.resolve("knowledge"));
  Files.writeString(skill.resolve("SKILL.md"),"---\nname: demo\ndescription: test\n---\nUse the knowledge folder.\n");
  Files.writeString(skill.resolve("knowledge/bees.md"),"Медоносные пчёлы сообщают сородичам направление и расстояние до цветов с помощью виляющего танца.");
  Files.writeString(skill.resolve("knowledge/pricing.md"),"Startups should test willingness to pay early with a paid pilot at a clear price.");
  Files.writeString(skill.resolve("knowledge/rivers.txt"),"The Waikato River is the longest river in New Zealand.");
  Files.write(skill.resolve("knowledge/legacy.txt"),"Старая кодировка: вулканы Камчатки и гейзеры.".getBytes(Charset.forName("windows-1251")));
  long t0=System.currentTimeMillis();
  try(Knowledge k=new Knowledge(root,home)){
   awaitScan(k,t0);
   assertEquals(0,k.indexErrorCount(),"no index errors, including Windows-1251 text");
   // The folder watcher indexes a new file without any explicit scan request (fallback scan is 10 minutes away).
   assertTrue(call(k,"get_status","{}").path("watching").asBoolean());
   long tw=System.currentTimeMillis();
   Files.writeString(skill.resolve("knowledge/watched.md"),"Альпаки живут в Андах и дают тёплую шерсть.");
   awaitScan(k,tw);
   assertEquals("knowledge/watched.md",paths(call(k,"search_knowledge","{\"skill\":\"demo\",\"query\":\"alpaca wool Andes\",\"top_k\":1}")).get(0));
   // Cross-lingual semantic retrieval: Russian document for an English question and vice versa.
   assertEquals("knowledge/bees.md",paths(call(k,"search_knowledge","{\"skill\":\"demo\",\"query\":\"how do honey bees tell others where flowers are\",\"top_k\":3}")).get(0));
   assertEquals("knowledge/rivers.txt",paths(call(k,"search_knowledge","{\"skill\":\"demo\",\"query\":\"самая длинная река Новой Зеландии\",\"top_k\":3}")).get(0));
   assertEquals("knowledge/legacy.txt",paths(call(k,"search_knowledge","{\"skill\":\"demo\",\"query\":\"гейзеры Камчатки\",\"top_k\":3}")).get(0));
   JsonNode hit=call(k,"search_knowledge","{\"skill\":\"demo\",\"query\":\"paid pilot price\",\"top_k\":1}").path("results").get(0);
   assertEquals("knowledge/pricing.md",hit.path("path").asText());
   assertTrue(hit.path("matched_by").toString().contains("keyword"));
   // Long queries are truncated to the model window instead of failing.
   assertFalse(call(k,"search_knowledge","{\"skill\":\"demo\",\"query\":\""+"river ".repeat(600)+"\"}").has("error"));

   // Returned paths are skill-relative and round-trip into read/write/delete.
   JsonNode read=call(k,"read_document","{\"skill\":\"demo\",\"path\":\"knowledge/legacy.txt\"}");
   assertEquals("knowledge/legacy.txt",read.path("path").asText());assertTrue(read.path("text").asText().contains("Камчатки"));
   JsonNode created=call(k,"write_document","{\"skill\":\"demo\",\"path\":\"notes/new.md\",\"mode\":\"create\",\"text\":\"Квантовые компьютеры используют кубиты.\"}");
   assertEquals("notes/new.md",created.path("path").asText());
   String v1=created.path("version").asText();
   assertTrue(call(k,"write_document","{\"skill\":\"demo\",\"path\":\"notes/new.md\",\"mode\":\"create\",\"text\":\"x\"}").has("error"),"create must not overwrite");
   String v2=call(k,"write_document","{\"skill\":\"demo\",\"path\":\"notes/new.md\",\"mode\":\"append\",\"expected_version\":\""+v1+"\",\"text\":\" Они требуют охлаждения.\"}").path("version").asText();
   assertTrue(call(k,"write_document","{\"skill\":\"demo\",\"path\":\"notes/new.md\",\"mode\":\"replace\",\"expected_version\":\""+v1+"\",\"text\":\"stale\"}").path("error").asText().startsWith("VERSION_CONFLICT"));
   long t1=System.currentTimeMillis();k.requestScan();awaitScan(k,t1);
   assertEquals("notes/new.md",paths(call(k,"search_knowledge","{\"skill\":\"demo\",\"query\":\"quantum computers qubits\",\"top_k\":1}")).get(0));
   JsonNode deleted=call(k,"delete_document","{\"skill\":\"demo\",\"path\":\"notes/new.md\",\"expected_version\":\""+v2+"\"}");
   assertEquals("notes/new.md",deleted.path("deleted").asText());
   long t2=System.currentTimeMillis();k.requestScan();awaitScan(k,t2);
   assertFalse(paths(call(k,"search_knowledge","{\"skill\":\"demo\",\"query\":\"quantum computers qubits\",\"top_k\":5}")).contains("notes/new.md"));
   // External edit and external delete are detected by the scanner.
   Files.writeString(skill.resolve("knowledge/rivers.txt"),"Mount Ruapehu is an active volcano.");Files.delete(skill.resolve("knowledge/pricing.md"));
   long t3=System.currentTimeMillis();k.requestScan();awaitScan(k,t3);
   List<String> volcano=paths(call(k,"search_knowledge","{\"skill\":\"demo\",\"query\":\"active volcano\",\"top_k\":5}"));
   assertEquals("knowledge/rivers.txt",volcano.get(0));assertFalse(volcano.contains("knowledge/pricing.md"));
   assertTrue(call(k,"get_status","{}").path("indexed_files").asInt()>=4);

   // MS-05: fast scans trust size+mtime; an edit preserving both is found by the full SHA-256 reconciliation.
   Path rivers=skill.resolve("knowledge/rivers.txt");var mtime=Files.getLastModifiedTime(rivers);
   long len=Files.size(rivers);Files.writeString(rivers,String.format("%-"+len+"s","Lake Taupo is a caldera lake."));Files.setLastModifiedTime(rivers,mtime);assertEquals(len,Files.size(rivers)); // same size, same timestamp
   long t4=System.currentTimeMillis();k.requestScan(false);awaitScan(k,t4);
   assertTrue(call(k,"search_knowledge","{\"skill\":\"demo\",\"query\":\"active volcano\",\"top_k\":1}").path("results").get(0).path("text").asText().contains("Ruapehu"),"fast scan keeps the previous version");
   long t5=System.currentTimeMillis();k.requestScan(true);awaitScan(k,t5);
   JsonNode lake=call(k,"search_knowledge","{\"skill\":\"demo\",\"query\":\"caldera lake\",\"top_k\":1}").path("results").get(0);
   assertEquals("knowledge/rivers.txt",lake.path("path").asText());assertTrue(lake.path("text").asText().contains("caldera"));
   assertTrue(call(k,"get_status","{}").path("last_full_scan_ms").asLong()>=t5);

   // A broken file is reported on every scan without being re-parsed until it changes.
   Files.write(skill.resolve("knowledge/broken.pdf"),new byte[]{'%','P','D','F','-','1','.','4',0,1,2,3});
   long t6=System.currentTimeMillis();k.requestScan(false);awaitScan(k,t6);
   long t7=System.currentTimeMillis();k.requestScan(false);awaitScan(k,t7);
   JsonNode st=call(k,"get_status","{}");
   assertTrue(k.indexErrorCount()>=1,"failed document remains in internal scan diagnostics");
   assertFalse(st.has("errors"));assertFalse(st.has("last_error"));
   var remote=Main.JSON.valueToTree(k.callRemote("get_status",Main.JSON.createObjectNode(),true));
   assertFalse(remote.has("errors"));assertFalse(remote.has("last_error"));
   var search=call(k,"search_knowledge","{\"skill\":\"demo\",\"query\":\"caldera lake\"}");
   assertFalse(search.has("index_errors"));assertFalse(search.has("error"));
   assertTrue(paths(search).contains("knowledge/rivers.txt"));
   Files.delete(skill.resolve("knowledge/broken.pdf"));
   long t8=System.currentTimeMillis();k.requestScan(false);awaitScan(k,t8);
   assertEquals(0,k.indexErrorCount(),"deleted broken file clears its error");
  }
  // Restart: the persisted index answers before any rescan changes it.
  try(Knowledge k=new Knowledge(root,home)){
   assertEquals("knowledge/rivers.txt",paths(call(k,"search_knowledge","{\"skill\":\"demo\",\"query\":\"caldera lake\",\"top_k\":1}")).get(0));
  }
 }
}
