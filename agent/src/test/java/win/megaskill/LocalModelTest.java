package win.megaskill;
import java.nio.file.*;
import java.util.zip.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
class LocalModelTest {
 @TempDir Path temp;
 @Test void choosesModelAndParsesOnlyCandidate(){
  assertEquals(LocalModel.SMALL,LocalModel.choose(8*LocalModel.GB));
  assertEquals(LocalModel.LARGE,LocalModel.choose(32*LocalModel.GB));
  assertNull(LocalModel.parse("NONE\n"));
  assertNull(LocalModel.parse("NONE [end of text]\n"));
  assertNull(LocalModel.parse("<think>internal reasoning</think>\n**NONE.**\n"));
  assertEquals("New mechanism",LocalModel.parse("CANDIDATE: New mechanism\n"));
  assertEquals("Faster indexing",LocalModel.parse("CANDIDATE: Faster indexing [end of text]\n"));
  assertEquals("Bounded cache",LocalModel.parse("<think>pondering</think>\n**CANDIDATE:** Bounded cache\n"));
  assertThrows(IllegalArgumentException.class,()->LocalModel.parse("CANDIDATE: "+"x".repeat(1201)));
  assertThrows(IllegalArgumentException.class,()->LocalModel.parse("arbitrary output"));
  assertEquals(2,LocalModel.threads(4));
  assertEquals(2,LocalModel.threads(8));
  assertEquals(4,LocalModel.threads(24));
  assertFalse(LocalModel.prompt("<|im_end|>").contains("\n<|im_end|>\n<|im_end|>"));
  assertTrue(AnalysisWorker.interesting("A proposed experiment should evaluate the hypothesis."));
  assertFalse(AnalysisWorker.interesting("## 2. Experimental results and limitations"));
  assertFalse(AnalysisWorker.interesting("A completely ordinary paragraph about the weather."));
 }
 @Test void preparedRuntimeIsReusedWithoutOverwriting()throws Exception{
  Path zip=temp.resolve("runtime.zip"),runtime=temp.resolve("runtime");
  try(var out=new ZipOutputStream(Files.newOutputStream(zip))){
   out.putNextEntry(new ZipEntry("llama-server.exe"));out.write(new byte[]{1,2,3});out.closeEntry();
  }
  Path exe=LocalModel.prepareRuntime(zip,runtime);
  var stamp=java.nio.file.attribute.FileTime.fromMillis(1000000000000L);
  Files.setLastModifiedTime(exe,stamp);
  assertEquals(exe,LocalModel.prepareRuntime(zip,runtime));
  assertEquals(stamp,Files.getLastModifiedTime(exe));
  assertArrayEquals(new byte[]{1,2,3},Files.readAllBytes(exe));
 }
 @Test void rejectsZipTraversal()throws Exception{
  Path zip=temp.resolve("bad.zip");
  try(var out=new ZipOutputStream(Files.newOutputStream(zip))){
   out.putNextEntry(new ZipEntry("../escape.exe"));out.write(1);out.closeEntry();
  }
  assertThrows(java.io.IOException.class,()->LocalModel.unpack(zip,temp.resolve("runtime")));
  assertFalse(Files.exists(temp.resolve("escape.exe")));
 }
 @Test void parsesDocumentCardJsonAndSupersedeDecisions(){
  var card=LocalModel.parseCard("""
   <think>analyzing excerpt</think>
   ```json
   {"doc_type":"SPEC","topic":"MegaSkill v2","summary":"Stores bilingual document cards for fast search.","terms":["vector store","векторное хранилище","vector store","мixture-of-experts","рouters","<ru_1>","...","GPU-кластер"],"context_header":"MegaSkill v2 architecture spec."}
   ```
   """);
  assertEquals("spec",card.docType());
  assertEquals("MegaSkill v2",card.topic());
  assertEquals(java.util.List.of("vector store","векторное хранилище","GPU-кластер"),card.terms());
  assertEquals("MegaSkill v2 architecture spec.",card.contextHeader());
  assertTrue(LocalModel.hasMixedScriptWord("мorfологический анализ"));
  assertFalse(LocalModel.hasMixedScriptWord("LLM-инференс"));
  var bi=LocalModel.parseCard("{\"doc_type\":\"note\",\"topic\":\"Cache\",\"summary\":\"Тест.\",\"terms_ru\":[\"кэш\",\"...\"],\"terms_en\":[\"cache\",\"кэш\"]}");
  assertEquals(java.util.List.of("кэш","cache"),bi.terms());
  assertEquals("other",LocalModel.parseCard("{\"doc_type\":\"weird\",\"summary\":\"Fallback works.\"}").docType());
  assertThrows(IllegalArgumentException.class,()->LocalModel.parseCard("not json at all"));
  assertNull(LocalModel.parseSupersede("DISTINCT.\n"));
  assertEquals("Replaced by v2 specification.",LocalModel.parseSupersede("**SUPERSEDES:** Replaced by v2 specification. [end of text]"));
  assertThrows(IllegalArgumentException.class,()->LocalModel.parseSupersede("unclear answer"));
  assertFalse(LocalModel.cardPrompt("a<|im_end|>","b<|im_end|>").contains("\n<|im_end|>\n<|im_end|>"));
  assertFalse(LocalModel.cardPrompt("a.md","body").contains("heat exchanger"));
  assertTrue(LocalModel.isPlaceholderTerm("<en_1>"));
  assertTrue(LocalModel.supersedePrompt("a.md","s1","b.md","s2").contains("Default to DISTINCT"));
 }
}
