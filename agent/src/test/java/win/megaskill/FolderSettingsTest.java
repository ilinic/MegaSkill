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
 @Test void normalizesOverlapsAndSkipsPrivateAndGeneratedFiles()throws Exception{
  Path home=Files.createDirectories(temp.resolve("home")),lib=Files.createDirectories(temp.resolve("library"));
  Path project=Files.createDirectories(temp.resolve("project")),nested=Files.createDirectories(project.resolve("src"));
  Path doc=Files.writeString(nested.resolve("note.md"),"example");
  Files.writeString(project.resolve(".env"),"secret");
  Files.writeString(project.resolve("passwords.txt"),"secret");
  Files.writeString(Files.createDirectories(project.resolve("node_modules")).resolve("a.js"),"generated");
  var settings=new FolderSettings(home,lib);
  assertThrows(IllegalArgumentException.class,()->settings.save(home.toString(),false));
  settings.save(project+"\n"+nested,false);
  assertEquals(1,settings.get().sources().size());
  assertThrows(IllegalArgumentException.class,()->settings.save("relative/path",false));
  settings.save(project.toString(),false);
  var src=settings.get().sources().getFirst();
  assertEquals(java.util.List.of(doc.toRealPath()),FolderSettings.files(src));
  assertTrue(src.acceptsExtension("md"));
  assertTrue(src.acceptsExtension("txt"));
  assertTrue(src.acceptsExtension("pdf"));
  assertTrue(src.acceptsExtension("doc"));
  assertTrue(src.acceptsExtension("docx"));
  assertFalse(src.acceptsExtension("json"));
  assertFalse(src.acceptsExtension("py"));
 }
 @Test void supportsAndPreservesPerFolderExtensionOverrides()throws Exception{
  Path home=Files.createDirectories(temp.resolve("home")),lib=Files.createDirectories(temp.resolve("library"));
  Path docsDir=Files.createDirectories(temp.resolve("docs")),codeDir=Files.createDirectories(temp.resolve("code"));
  Files.writeString(home.resolve("sources.json"),Main.JSON.writeValueAsString(java.util.Map.of(
      "localModel",true,
      "extensions",java.util.List.of("md",".txt","pdf"),
      "folders",java.util.List.of(
          docsDir.toString(),
          java.util.Map.of("path",codeDir.toString(),"extensions",java.util.List.of("md",".py",".json"))
      ))));
  var settings=new FolderSettings(home,lib);
  assertEquals(2,settings.get().sources().size());
  var first=settings.get().sources().get(0);
  var second=settings.get().sources().get(1);
  assertFalse(first.customExtensions());
  assertTrue(first.acceptsExtension("txt"));
  assertFalse(first.acceptsExtension("docx"));
  assertFalse(first.acceptsExtension("py"));
  assertTrue(second.customExtensions());
  assertTrue(second.acceptsExtension("py"));
  assertTrue(second.acceptsExtension("json"));
  assertFalse(second.acceptsExtension("txt"));
  // Saving via the Desktop UI string list must keep top-level & per-folder extension overrides.
  settings.save(docsDir+"\n"+codeDir,true);
  var reloaded=new FolderSettings(home,lib);
  assertTrue(reloaded.get().sources().get(1).acceptsExtension("py"));
  assertFalse(reloaded.get().sources().get(0).acceptsExtension("docx"));
  assertTrue(reloaded.get().localModelFolders());
 }
 @Test void defaultsAndPreservesLocalModelFoldersOptOut()throws Exception{
  Path home=Files.createDirectories(temp.resolve("home-lm")),lib=Files.createDirectories(temp.resolve("lib-lm"));
  Path docsDir=Files.createDirectories(temp.resolve("docs-lm"));
  Files.writeString(home.resolve("sources.json"),Main.JSON.writeValueAsString(java.util.Map.of(
      "localModel",true,
      "localModelFolders",false,
      "folders",java.util.List.of(docsDir.toString()))));
  var settings=new FolderSettings(home,lib);
  assertFalse(settings.get().localModelFolders());
  settings.save(docsDir.toString(),true);
  assertFalse(new FolderSettings(home,lib).get().localModelFolders());
 }
 @Test void acceptsQuotedParentAndExcludesManagedLibrary()throws Exception{
  Path home=Files.createDirectories(temp.resolve("home"));
  Path docs=Files.createDirectories(temp.resolve("Documents"));
  Path lib=Files.createDirectories(docs.resolve("MegaSkills"));
  Path project=Files.createDirectories(docs.resolve("project"));
  Path nested=Files.createDirectories(project.resolve("notes"));
  Path managed=Files.writeString(lib.resolve("private.md"),"managed");
  Path publicDoc=Files.writeString(nested.resolve("idea.md"),"idea");
  var settings=new FolderSettings(home,lib);
  settings.save(nested+"\n\""+docs+"\"\n"+lib+"\n"+project+"\n"+docs+"\n\n",true);
  assertEquals(1,settings.get().sources().size());
  var src=settings.get().sources().getFirst();
  assertEquals(docs.toRealPath(),src.path());
  assertEquals(java.util.List.of(publicDoc.toRealPath()),FolderSettings.files(src));
  assertFalse(FolderSettings.safeFile(src,managed.toRealPath()));
  assertEquals(src.id(),new FolderSettings(home,lib).get().sources().getFirst().id());
  settings.save(lib.toString(),false);
  assertTrue(settings.get().sources().isEmpty());
  assertTrue(Files.exists(managed));
 }
}
