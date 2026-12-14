package win.megaskill;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

/** Compare 859dd3d with d4c9c38 using only temporary libraries. */
@EnabledIfSystemProperty(named = "megaskill.integration", matches = "true")
class WriteIndexRegressionTest {
    @TempDir Path temp;

    private Knowledge openLibrary() throws Exception {
        Path root = temp.resolve("library");
        Path lab = Files.createDirectories(root.resolve("lab"));
        Files.writeString(lab.resolve("SKILL.md"), "Test skill");
        Files.writeString(lab.resolve("data.md"), "red apple");
        Knowledge k = new Knowledge(root, temp.resolve("home"));
        KnowledgeIntegrationTest.awaitScan(k, 0);
        return k;
    }

    private String firstText(Knowledge k) throws Exception {
        JsonNode result = Main.JSON.valueToTree(k.call("search_knowledge",
            Main.JSON.createObjectNode().put("skill", "lab").put("path_prefix", "data.md")
                .put("query", "blue moon"), true));
        return result.at("/results/0/text").asText();
    }

    @Test void successfulWriteShouldRefreshEvenIfWatcherMissesEvent() throws Exception {
        try (Knowledge k = openLibrary()) {
            assertEquals("red apple", firstText(k));
            // Simulate a missed filesystem notification without affecting the user's watcher.
            var field = Knowledge.class.getDeclaredField("watcher");
            field.setAccessible(true);
            WatchService watcher = (WatchService) field.get(k);
            if (watcher != null) watcher.close();
            Path file = temp.resolve("library/lab/data.md");
            JsonNode result = Main.JSON.valueToTree(k.call("write_document",
                Main.JSON.createObjectNode().put("skill","lab").put("path","data.md")
                    .put("mode","replace").put("expected_version", Filesafe.sha(file))
                    .put("text","blue moon"), true));
            assertFalse(result.has("error"), result.toString());
            assertEquals("blue moon", Files.readString(file));
            assertEquals(Filesafe.sha(file), k.history.head("lab","data.md").version());
            k.worker.submit(() -> {}).get(60, TimeUnit.SECONDS);
            String text = firstText(k);
            k.requestScan(true);
            k.worker.submit(() -> {}).get(60, TimeUnit.SECONDS);
            assertEquals("blue moon", firstText(k), "A full scan should repair the index");
            assertEquals("blue moon", text, "Search after the write queue drained, before full scan");
        }
    }

    @Test void historyFailureAfterDeleteMustReportFileState() throws Exception {
        try (Knowledge k = openLibrary()) {
            Path file = temp.resolve("library/lab/data.md");
            try (var db = k.history.open(); var stmt = db.createStatement()) {
                stmt.execute("CREATE TRIGGER fail_delete BEFORE INSERT ON versions "
                    + "WHEN NEW.deleted=1 BEGIN SELECT RAISE(ABORT,'fixture'); END");
            }
            JsonNode result = Main.JSON.valueToTree(Main.invoke(k, "delete_document",
                Main.JSON.createObjectNode().put("skill","lab").put("path","data.md")
                    .put("expected_version", Filesafe.sha(file)), true));
            assertTrue(Files.exists(file) || result.toString().contains("OUTCOME_UNKNOWN")
                || result.toString().contains("HISTORY_PENDING"),
                "Original was deleted, client received " + result);
        }
    }
}
