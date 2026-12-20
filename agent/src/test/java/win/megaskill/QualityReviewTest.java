package win.megaskill;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.List;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

/** Regression expectations for 859dd3d and subsequent fixes. Run in an isolated test checkout. */
@EnabledIfSystemProperty(named="megaskill.integration", matches="true")
class QualityReviewTest {
    @TempDir Path temp;
    Knowledge k;
    Path file;

    @BeforeEach void start() throws Exception {
        Path root = temp.resolve("lib");
        Path skill = Files.createDirectories(root.resolve("lab"));
        Files.writeString(skill.resolve("SKILL.md"), "Test library");
        file = Files.writeString(skill.resolve("data.md"), "red apple");
        k = new Knowledge(root, temp.resolve("home"));
        KnowledgeIntegrationTest.awaitScan(k, 0);
        assertNotNull(k.history.head("lab", "data.md"));
    }

    @AfterEach void stop() throws Exception { if (k != null) k.close(); }

    ObjectNode args() {
        return Main.JSON.createObjectNode().put("skill","lab").put("path","data.md");
    }

    JsonNode call(String tool, ObjectNode args) throws Exception {
        return Main.JSON.valueToTree(k.call(tool, args, true));
    }

    JsonNode search(String query) throws Exception {
        return call("search_knowledge", Main.JSON.createObjectNode()
                .put("skill","lab").put("path_prefix","data.md").put("query",query))
                .get("results");
    }

    void drain() throws Exception {
        k.worker.submit(() -> {}).get(60, TimeUnit.SECONDS);
    }

    void fullScan() throws Exception {
        k.requestScan(true);
        drain();
    }

    void card() throws Exception {
        var h = k.history.head("lab","data.md");
        var job = new History.CardJob(h.document(), h.id(), "lab","data.md","red apple");
        var draft = new LocalModel.CardDraft("spec","Orchard","Red apple.", List.of("apple"),"Fruit");
        k.history.saveDocumentCard(job, draft, null);
    }

    @Test void oneBadPreviewMustNotHideOtherSkills() throws Exception {
        Path other = Files.createDirectory(temp.resolve("lib/broken"));
        Files.write(other.resolve("SKILL.md"), new byte[]{(byte)0xff, (byte)0xfe, 65, 0});
        JsonNode page = Main.JSON.valueToTree(Main.invoke(k, "list_skills",
                Main.JSON.createObjectNode(), true));
        assertTrue(page.path("items").findValuesAsText("skill").contains("lab"), page.toString());
    }

    @Test void ordinaryTextEndingInAcronymMustAllowSemanticSearch() throws Exception {
        var result=Main.JSON.valueToTree(Main.invoke(k,"search_knowledge",
                Main.JSON.createObjectNode().put("skill","lab").put("query","logic gate AND"),true));
        assertTrue(result.has("results"),result.toString());
    }

    @Test void changedFileWithFailedExtractionMustNotLookCurrent() throws Exception {
        assertEquals("red apple", search("apple").at("/0/text").asText());
        Files.writeString(file, "x".repeat(Knowledge.MAX_TEXT));
        fullScan();
        assertTrue(k.indexErrorCount() > 0);
        var hits = search("apple");
        assertTrue(hits.isEmpty() || hits.at("/0/stale").asBoolean(), hits.toString());
    }

    @Test void permanentFailureIsCachedAcrossScansAndRestart() throws Exception {
        Files.writeString(file, "x".repeat(Knowledge.MAX_TEXT));
        fullScan();
        Path report=temp.resolve("home/index-errors.json");
        JsonNode failed=Main.JSON.readTree(report.toFile()).path("files").get(0);
        assertEquals("TEXT_TOO_LARGE",failed.path("reason").asText());
        assertEquals("lab/data.md",failed.path("source").asText());
        Path log=temp.resolve("home/index-errors.log");
        String logText=Files.readString(log);
        // The agent canonicalizes its library root; Windows temp directories may use path aliases.
        String canonicalPath=file.toRealPath().toString();
        assertTrue(logText.contains(canonicalPath),logText);
        assertTrue(logText.contains("TEXT_TOO_LARGE"),logText);
        fullScan();
        assertEquals(failed,Main.JSON.readTree(report.toFile()).path("files").get(0));
        k.close();k=null;
        k=new Knowledge(temp.resolve("lib"),temp.resolve("home"));
        KnowledgeIntegrationTest.awaitScan(k,0);
        assertEquals(failed,Main.JSON.readTree(report.toFile()).path("files").get(0));
        Files.writeString(file,"recovered apple");
        fullScan();
        assertEquals(0,Main.JSON.readTree(report.toFile()).path("count").asInt());
        assertTrue(Files.readString(log).contains("No indexing errors recorded."));
        assertFalse(Files.readString(log).contains(canonicalPath));
        assertEquals("recovered apple",search("apple").at("/0/text").asText());
    }

    @Test void confirmedHashMismatchShouldRefreshSearch() throws Exception {
        var stamp = Files.getLastModifiedTime(file);
        Files.writeString(file, "blue moon");
        Files.setLastModifiedTime(file, stamp);
        var current = call("read_document",args());
        assertEquals("blue moon", current.get("text").asText());
        drain();
        assertEquals("blue moon",search("moon").at("/0/text").asText());
    }

    @Test void cardNotificationShouldRefreshUnchangedFile() throws Exception {
        card();
        var callback = Knowledge.class.getDeclaredMethod("refreshDocumentCard",String.class,String.class);
        callback.setAccessible(true);
        callback.invoke(k,"lab","data.md");
        drain();
        assertEquals("Orchard",search("apple").at("/0/topic").asText());
    }

    @Test void differentRevisionMustNotInheritOldCard() throws Exception {
        card();
        fullScan();
        assertEquals("Orchard",search("apple").at("/0/topic").asText());
        Files.writeString(file,"Thermal analysis of a turbine");
        fullScan();
        var hit = search("turbine").get(0);
        assertEquals("Thermal analysis of a turbine",hit.get("text").asText());
        assertNotEquals("Orchard",hit.path("topic").asText());
    }

    @Test void historyFailureAfterWriteMustReportFileState() throws Exception {
        try(var db=k.history.open(); var stmt=db.createStatement()) {
            stmt.execute("CREATE TRIGGER fail_test BEFORE INSERT ON versions BEGIN SELECT RAISE(ABORT,'fixture'); END");
        }
        var result=Main.JSON.valueToTree(Main.invoke(k,"write_document",
                args().put("mode","replace").put("expected_version",Filesafe.sha(file))
                      .put("text","replacement"),true));
        String contents=Files.readString(file);
        assertTrue(contents.equals("red apple") || result.toString().contains("OUTCOME_UNKNOWN")
                || result.toString().contains("HISTORY_PENDING"),
                "File on disk = "+contents+", response = "+result);
    }
}
