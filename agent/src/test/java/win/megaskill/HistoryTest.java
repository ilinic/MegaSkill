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
}
