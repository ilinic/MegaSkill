package win.megaskill;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named="megaskill.integration",matches="true")
class HistoryIntegrationTest {
    @TempDir Path temp;
    static ObjectNode file(){return Main.JSON.createObjectNode().put("skill","lab").put("path","data.md");}
    static JsonNode call(Knowledge k,String tool,JsonNode input)throws Exception{
        JsonNode request=Main.JSON.readTree("""
            {"id":1,"method":"tools/call","params":{}}
            """);
        ((ObjectNode)request.get("params")).put("name",tool).set("arguments",input);
        var result=Main.JSON.valueToTree(Main.rpc(request,(name,args)->Main.invoke(k,name,args,true)))
            .at("/result/structuredContent");
        assertFalse(result.has("error"),()->tool+" "+result);
        return result;
    }
    static ObjectNode restore(JsonNode target,JsonNode head){
        return file().put("revision",target.path("revision").asInt()).put("expected_revision",head.path("revision").asInt())
            .put("expected_version",head.path("version").asText());
    }
    static void scan(Knowledge k)throws Exception{
        long now=System.currentTimeMillis();
        k.requestScan(true);
        KnowledgeIntegrationTest.awaitScan(k,now);
        assertEquals(0,call(k,"get_status",Main.JSON.createObjectNode()).path("errors").asInt());
    }

    @Test void cachedVectorsAndRawText() throws Exception {
        Path home=Path.of(System.getProperty("megaskill.test.home",temp.resolve("home").toString()));
        Path root=temp.resolve("docs"), lab=Files.createDirectories(root.resolve("lab"));
        Files.writeString(lab.resolve("SKILL.md"),"Test.");
        String html="<html><body>Glaciers<!-- hiddenmarker --></body></html>";
        Files.writeString(lab.resolve("page.html"),html);
        String text="\uFEFFComet\n\nPlanets\n\nSolar system";
        Files.writeString(lab.resolve("data.md"),text);
        try(Knowledge k=new Knowledge(root,home)){
            scan(k);
            var raw=file().put("path","page.html");
            var htmlHead=call(k,"get_history",raw).at("/items/0");
            assertEquals(html,call(k,"get_version",raw.deepCopy().put("revision",htmlHead.get("revision").asInt())).path("text").asText());
            var head=call(k,"get_history",file()).at("/items/0");
            assertEquals(text,call(k,"get_version",file().put("revision",head.get("revision").asInt())).path("text").asText());
            var q=Main.JSON.createObjectNode().put("skill","lab").put("query","glaciers");
            assertFalse(call(k,"search_knowledge",q).toString().contains("hiddenmarker"));
            assertFalse(call(k,"search_at_date",q.put("at","2099-01-01T00:00:00Z")).toString().contains("hiddenmarker"));
            try(var db=k.history.open();var st=db.createStatement()){
                int before;
                try(var r=st.executeQuery("SELECT count(*) FROM embeddings")){assertTrue(r.next());before=r.getInt(1);}
                String newer=text.replace("Planets","Moons");
                Files.writeString(lab.resolve("data.md"),newer);
                Files.writeString(lab.resolve("same.md"),newer);
                scan(k);
                try(var r=st.executeQuery("SELECT count(*) FROM embeddings")){
                    assertTrue(r.next());assertEquals(before+1,r.getInt(1));
                }
            }
        }
    }

    @Test void dateSearchDeletionEventsAndRestore()throws Exception{
        Path home=Path.of(System.getProperty("megaskill.test.home",temp.resolve("home").toString()));
        Path root=temp.resolve("docs"), lab=Files.createDirectories(root.resolve("lab"));
        Files.writeString(lab.resolve("SKILL.md"),"Laboratory");
        Files.writeString(lab.resolve("data.md"),"Original meteorology");
        Files.createDirectories(root.resolve("hidden"));
        Files.writeString(root.resolve("hidden/SKILL.md"),"Chemical reactions");
        Files.writeString(root.resolve("hidden/data.md"),"Secret meteorology chlorophyll");
        String old="Первый эксперимент с фотосинтезом 🌿\r\n\r\nLeaves contain chlorophyll.";
        JsonNode first,restored;
        try(Knowledge k=new Knowledge(root,home)){
            scan(k);
            var head=call(k,"get_history",file()).at("/items/0");
            first=call(k,"write_document",file().put("mode","replace").put("expected_version",head.path("version").asText())
                .put("text",old).put("author","test"));
            // The scanner may not run between these two writes.
            var next=call(k,"write_document",file().put("mode","replace").put("text","Mars has two moons.")
                .put("expected_version",first.path("version").asText()));
            scan(k);
            assertEquals(3,call(k,"get_history",file()).path("items").size());
            var q=Main.JSON.createObjectNode().put("skill","lab").put("query","chlorophyll").put("at",first.path("observed_at").asText());
            var hit=call(k,"search_at_date",q).at("/results/0");
            assertEquals("data.md",hit.path("path").asText());
            assertEquals(first.get("revision"),hit.get("revision"));
            assertTrue(hit.path("matched_by").toString().contains("keyword"));
            assertTrue(hit.path("matched_by").toString().contains("semantic"));
            assertFalse(call(k,"search_at_date",q).toString().contains("Secret"));
            assertEquals(0,call(k,"search_at_date",q.deepCopy().put("at","2000-01-01T00:00:00Z")).get("results").size());
            assertFalse(call(k,"search_knowledge",q.deepCopy().without("at")).toString().contains("chlorophyll."));
            assertThrows(IllegalArgumentException.class,()->k.call("get_history",file().put("path","../data.md"),true));
            assertThrows(IllegalArgumentException.class,()->k.call("restore_version",restore(first,next),false));
            assertThrows(IllegalArgumentException.class,()->k.call("restore_version",restore(first,first),true));
            var e=file().put("idea","leaf").put("status","verified").put("revision",first.get("revision").asInt())
                .put("note","pigment").put("expected_version","new");
            assertThrows(IllegalArgumentException.class,()->k.call("record_knowledge_event",e,false));
            call(k,"record_knowledge_event",e);
            var deleted=call(k,"delete_document",file().put("expected_version",next.get("version").asText()));
            assertTrue(call(k,"get_history",file()).at("/items/0/deleted").asBoolean());
            assertFalse(call(k,"search_at_date",q.put("at",deleted.get("observed_at").asText())).toString().contains("data.md"));
            restored=call(k,"restore_version",restore(first,deleted));
            assertEquals(first.get("version"),restored.get("version"));
            assertNotEquals(first.get("revision"),restored.get("revision"));
            assertEquals(old,Files.readString(lab.resolve("data.md")));
            assertThrows(IllegalArgumentException.class,()->k.call("restore_version",restore(next,first),true));
            scan(k);
            assertEquals(first.get("revision"),call(k,"get_history",file()).at("/items/0/restored_from"));
        }
        try(Knowledge k=new Knowledge(root,home)){
            scan(k);
            assertEquals(5,call(k,"get_history",file()).get("items").size());
            assertEquals("pigment",call(k,"get_knowledge_history",Main.JSON.createObjectNode().put("skill","lab")).at("/items/0/note").asText());
            assertEquals(old,call(k,"get_version",file().put("revision",first.get("revision").asInt())).get("text").asText());
            Files.writeString(lab.resolve("data.md"),"external update");
            var changed=call(k,"write_document",file().put("mode","append").put("text","!").put("expected_version",Filesafe.sha("external update")));
            var diff=call(k,"compare_versions",file().put("from_revision",restored.get("revision").asInt()).put("to_revision",changed.get("revision").asInt()));
            assertEquals("external update!",diff.path("added").asText());
            assertEquals(7,call(k,"get_history",file()).get("items").size());
            call(k,"restore_version",restore(first,changed));
            Files.delete(lab.resolve("data.md"));
            scan(k);
            assertTrue(call(k,"get_history",file()).at("/items/0/deleted").asBoolean());
        }
    }
    @Test void temporalIndexReturnsExactRevisionAndHonorsDeletion()throws Exception{
        Path home=Path.of(System.getProperty("megaskill.test.home",temp.resolve("home").toString()));
        Path root=temp.resolve("docs"),lab=Files.createDirectories(root.resolve("lab"));
        Files.writeString(lab.resolve("SKILL.md"),"Laboratory");
        Files.writeString(lab.resolve("data.md"),"Original chlorophyll hypothesis.");
        try(Knowledge k=new Knowledge(root,home)){
            scan(k);
            assertNotNull(k.temporal);
            var first=call(k,"get_history",file()).at("/items/0");
            var next=call(k,"write_document",file().put("mode","replace").put("text","New lunar hypothesis.")
                .put("expected_version",first.path("version").asText()));
            scan(k);
            var deleted=call(k,"delete_document",file().put("expected_version",next.path("version").asText()));
            scan(k);
            long deadline=System.currentTimeMillis()+30000;
            while(!k.temporal.ready("lab")&&System.currentTimeMillis()<deadline)Thread.sleep(100);
            assertTrue(k.temporal.ready("lab"),k.temporal.status());
            var q=Main.JSON.createObjectNode().put("skill","lab").put("query","chlorophyll").put("at",first.path("observed_at").asText());
            var result=call(k,"search_at_date",q);
            assertEquals("temporal_ann",result.path("retrieval_mode").asText());
            assertEquals(first.path("revision").asInt(),result.at("/results/0/revision").asInt());
            assertEquals("data.md",result.at("/results/0/path").asText());
            var newer=call(k,"search_at_date",q.deepCopy().put("query","lunar").put("at",next.path("observed_at").asText()));
            assertEquals(next.path("revision").asInt(),newer.at("/results/0/revision").asInt());
            assertFalse(call(k,"search_at_date",q.deepCopy().put("at",deleted.path("observed_at").asText())).toString().contains("data.md"));
        }
    }
}
