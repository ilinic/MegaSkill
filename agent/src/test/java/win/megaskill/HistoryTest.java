package win.megaskill;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class HistoryTest {
    @TempDir Path dir;
    History h;
    BasicFileAttributes attrs;
    @BeforeEach void init() throws Exception {
        h=new History(dir,dir.resolve("lib"),String::length);
        attrs=Files.readAttributes(dir,BasicFileAttributes.class);
    }
    @AfterEach void close() throws Exception {h.close();}
    static JsonNode node(Object value){return Main.JSON.valueToTree(value);}
    History.Head add(String s,String path,String text)throws Exception{
        return h.record(s,path,Filesafe.sha(text),text,attrs,"scan","filesystem",null,true);
    }
    int count(String table)throws Exception{
        try(var db=h.open();var p=db.prepareStatement("SELECT count(*) FROM "+table);var r=p.executeQuery()){
            assertTrue(r.next());return r.getInt(1);
        }
    }
    @Test void losslessDedupAcrossFilesAndStableHistory()throws Exception {
        String a="\uFEFFα😀\r\n\r\n", b="β\n\n", c="🐺\n\n";
        var first=add("demo","a.md",a+b+c);
        assertEquals(first,add("demo","a.md",a+b+c));
        var second=add("demo","a.md",a+"two\n\n"+c);
        add("other","a.md",a+b+c);
        assertEquals(4,count("chunks"));
        assertEquals(9,count("version_chunks"));
        assertEquals(3,count("versions"));
        assertEquals(a+b+c,h.revision("demo","a.md",first.id()).text());
        assertThrows(IllegalArgumentException.class,()->h.revision("other","a.md",first.id()));
        assertThrows(IllegalArgumentException.class,()->h.revision("demo","b.md",first.id()));
        var diff=node(h.compare("demo","a.md",node(Map.of("from_revision",first.id(),"to_revision",second.id()))));
        assertEquals("β",diff.get("removed").asText());assertEquals("two",diff.get("added").asText());
        var before=node(h.list("demo","a.md",node(Map.of("at",History.instant(first.time())))));
        assertEquals(1,before.path("items").size());
        assertEquals(1,node(h.list("demo","a.md",node(Map.of("limit",1)))).path("next_offset").asInt());
        var marker=h.delete("demo","a.md","editor");
        assertEquals(marker,h.delete("demo","a.md","editor"));
        assertTrue(marker.deleted());
        assertNotEquals(first,add("demo","a.md",a+b+c));
        assertEquals(4,count("chunks"));
    }
    @Test void unicodePagingAndLongParagraphs()throws Exception {
        for(String text:List.of(""," \n","😀🐝","A".repeat(1399)+"🌎"+"ёж ".repeat(1500))) {
            var v=add("demo","x.txt",text);
            var out=new StringBuilder();
            for(int off=0;off!=-1;){
                var page=node(h.get("demo","x.txt",node(Map.of("revision",v.id(),"offset",off,"limit",text.length()<10?1:1000))));
                out.append(page.path("text").asText()); off=page.path("next_offset").asInt();
            }
            assertEquals(text,out.toString());
        }
        assertThrows(IllegalArgumentException.class,()->History.cutoff(node(Map.of("at","yesterday"))));
    }
    @Test void ideaEventsSurviveEditsAndRequireLatestVersion()throws Exception {
        int revision=add("demo","source.md","evidence").id();
        var a=Main.JSON.createObjectNode().put("idea","H1").put("status","hypothesis").put("note","some claim")
            .put("expected_version","new").put("path","source.md").put("revision",revision);
        assertThrows(IllegalArgumentException.class,()->h.addEvent("other",a));
        var first=node(h.addEvent("demo",a));
        assertThrows(IllegalArgumentException.class,()->h.addEvent("demo",a));
        a.put("expected_version",first.path("version").asText()).put("status","rejected").put("note","falsified by test");
        h.addEvent("demo",a);
        h.delete("demo","source.md","editor");
        assertEquals(0,node(h.events("demo",node(Map.of("mode","current")))).path("items").size());
        assertEquals(2,node(h.events("demo",node(Map.of("mode","historical")))).path("items").size());
        assertEquals(1,node(h.events("demo",node(Map.of("at",first.path("observed_at"))))).path("items").size());
        assertEquals("source.md",node(h.events("demo",node(Map.of("query","falsified")))).at("/items/0/path").asText());
        assertEquals(0,node(h.events("other",node(Map.of()))).path("items").size());
    }
    @Test void noPartialRevisionOnFailure()throws Exception {
        var first=add("demo","a.md","old");
        try(var c=h.open();var st=c.createStatement()){
            st.execute("CREATE TRIGGER test_error BEFORE INSERT ON version_chunks BEGIN SELECT RAISE(ABORT,'test'); END");
        }
        assertThrows(java.sql.SQLException.class,()->add("demo","a.md","new"));
        assertEquals(first,h.head("demo","a.md"));assertEquals(1,count("chunks"));
    }

    @Test void structuredEventsLifecycleConflictStatusesAndToolDiscovery()throws Exception {
        // Verify MCP tools/list exposes all 17 tools including v2 get_knowledge_map & structured events.
        var listResp=node(Main.rpc(Main.JSON.readTree("{\"id\":1,\"method\":\"tools/list\"}"),(n,a)->Map.of()));
        var tools=listResp.path("result").path("tools");
        assertEquals(17,tools.size());
        Set<String> toolNames=new HashSet<>();
        tools.forEach(t->toolNames.add(t.path("name").asText()));
        assertTrue(toolNames.containsAll(List.of("get_history","get_knowledge_history","record_knowledge_event","write_document","get_knowledge_map")));

        // Write document revisions and link structured knowledge events through statuses.
        var r1=add("demo","notes/ideas.md","Hypothesis MS-100: bounded batching avoids drift.");
        var r2=add("demo","notes/ideas.md","Experiment MS-100: cosine >= 0.997 on bounded lengths.");

        var e1=node(h.addEvent("demo",node(Map.of(
            "idea","MS-100","status","hypothesis","note","Bounded padding keeps quantized cosine >= 0.995.",
            "path","notes/ideas.md","revision",r1.id(),"expected_version","new"))));
        // Duplicate "new" must raise VERSION_CONFLICT.
        var conflict=assertThrows(IllegalArgumentException.class,()->h.addEvent("demo",node(Map.of(
            "idea","MS-100","status","experiment","note","Concurrent overwrite",
            "expected_version","new"))));
        assertTrue(conflict.getMessage().startsWith("VERSION_CONFLICT"));

        var e2=node(h.addEvent("demo",node(Map.of(
            "idea","MS-100","status","experiment","note","Tested across batches 2..32.",
            "path","notes/ideas.md","revision",r2.id(),"expected_version",e1.path("version").asText()))));
        var e3=node(h.addEvent("demo",node(Map.of(
            "idea","MS-100","status","partial","note","Equal-length batches exact; band 3 wide ratios drift.",
            "expected_version",e2.path("version").asText()))));
        var e4=node(h.addEvent("demo",node(Map.of(
            "idea","MS-100","status","verified","note","Confirmed with per-band drift isolation.",
            "path","notes/ideas.md","revision",r2.id(),"expected_version",e3.path("version").asText()))));
        var e5=node(h.addEvent("demo",node(Map.of(
            "idea","MS-100","status","decision","note","Adopt bounded padding + per-band backoff.",
            "expected_version",e4.path("version").asText()))));

        var all=node(h.events("demo",node(Map.of("idea","MS-100","mode","all"))));
        assertEquals(5,all.path("items").size());
        assertEquals("decision",all.at("/items/0/status").asText());
        assertEquals(e4.path("observed_at").asText(),all.at("/items/0/last_verified_at").asText());

        var atExp=node(h.events("demo",node(Map.of("idea","MS-100","at",e2.path("observed_at").asText()))));
        assertEquals(2,atExp.path("items").size());
        assertEquals("experiment",atExp.at("/items/0/status").asText());

        var research=node(h.events("demo",node(Map.of("idea","MS-100","mode","research"))));
        assertEquals(4,research.path("items").size());

        // Transition to obsolete/archived hides from mode=current while preserving document history.
        h.addEvent("demo",node(Map.of("idea","MS-100","status","archived","note","Superseded by v2.",
            "expected_version",e5.path("version").asText())));
        assertEquals(0,node(h.events("demo",node(Map.of("idea","MS-100","mode","current")))).path("items").size());
        assertEquals(2,node(h.list("demo","notes/ideas.md",node(Map.of()))).path("items").size());
    }

    @Test void attachesSingleLineHeadingToFollowingParagraph()throws Exception {
        String md="# Title\n\nBody paragraph with details.\n\nSecond paragraph.";
        var parts=h.split(md);
        assertEquals(2,parts.size());
        assertEquals("# Title\n\nBody paragraph with details.\n\n",parts.get(0).text());
        assertEquals("Second paragraph.",parts.get(1).text());
        var head=add("demo","headings.md",md);
        assertEquals(md,h.revision("demo","headings.md",head.id()).text());
    }
}
