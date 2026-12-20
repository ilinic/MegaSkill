package win.megaskill;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named="megaskill.integration",matches="true")
class McpV2IntegrationTest {
 @TempDir Path temp;
 JsonNode call(Knowledge k,String name,ObjectNode args,Provenance.Identity identity)throws Exception{
  var request=Main.JSON.createObjectNode().put("jsonrpc","2.0").put("id",1).put("method","tools/call");
  request.putObject("params").put("name",name).set("arguments",args);
  var res=Main.JSON.valueToTree(Main.rpc(request,(tool,input)->Main.invokeMcp(k,tool,input,true,false,identity))).at("/result/structuredContent");
  assertFalse(res.has("error"),res.toString());return res;
 }
 ObjectNode file(){return Main.JSON.createObjectNode().put("skill","demo").put("path","SKILL.md");}
 @Test void twoIdentitiesWriteAndCrossReadWithVersionGuards()throws Exception{
  Path home=Path.of(System.getProperty("megaskill.test.home",temp.resolve("home").toString()));
  try(var k=new Knowledge(temp.resolve("library"),home)){
   var chat=Provenance.Identity.registered("chatgpt");
   var newFile=file().put("mode","create").put("text","Water hydraulics experiment.");
   assertThrows(IllegalArgumentException.class,()->k.callMcp("write",newFile,true,false,null));
   assertFalse(Files.exists(temp.resolve("library/demo/SKILL.md")));
   var first=call(k,"write",newFile.deepCopy().put("model","gpt-test"),chat);
   var secondArgs=file().put("mode","append").put("text","\nPump result.").put("expected_version",first.path("version").asText()).put("platform","claude");
   secondArgs.putObject("event").put("idea","test").put("status","decision").put("note","verified").put("expected_version","new");
   assertThrows(IllegalArgumentException.class,()->k.callMcp("write",secondArgs,true,false,chat));
   var second=call(k,"write",secondArgs,null);
   assertEquals("claude",second.at("/provenance/platform").asText());
   assertEquals("unknown",second.at("/provenance/model").asText());
   assertEquals("claude",second.at("/event/provenance/platform").asText());
   assertEquals(second.path("revision").asInt(),second.at("/event/revision").asInt());
   assertThrows(IllegalArgumentException.class,()->k.callMcp("write",secondArgs,true,false,null));
   var history=call(k,"history",file(),chat);
   assertEquals(2,history.path("items").size());
   assertEquals("chatgpt",history.at("/items/1/provenance/platform").asText());
   var old=call(k,"read",file().put("revision",first.path("revision").asInt()),null);
   assertEquals("gpt-test",old.at("/provenance/model").asText());
   var current=call(k,"read",file(),chat);
   assertEquals("claude",current.at("/provenance/platform").asText());
   var browse=call(k,"browse",Main.JSON.createObjectNode().put("skill","demo"),chat);
   assertEquals("claude",browse.at("/items/0/provenance/platform").asText());
   var historical=call(k,"search",Main.JSON.createObjectNode().put("skill","demo").put("query","water hydraulics").put("at",first.path("observed_at").asText()).put("platform","chatgpt"),chat);
   assertFalse(historical.path("results").isEmpty());
   assertEquals("chatgpt",historical.at("/results/0/provenance/platform").asText());
   var global=call(k,"search",Main.JSON.createObjectNode().put("query","pump result").put("platform","claude"),chat);
   assertFalse(global.path("results").isEmpty());
   assertEquals("demo",global.at("/results/0/skill").asText());
   var independent=file().put("mode","event").put("platform","codex");
   independent.putObject("event").put("idea","test").put("status","verified").put("note","independent event").put("revision",second.path("revision").asInt()).put("expected_version",second.at("/event/version").asText());
   var third=call(k,"write",independent,null);
   assertEquals("codex",third.at("/provenance/platform").asText());
   assertEquals(second.path("revision").asInt(),third.path("revision").asInt());
   assertEquals(2,call(k,"history",file(),chat).path("items").size());
   assertThrows(IllegalArgumentException.class,()->k.callMcp("get_status",Main.JSON.createObjectNode(),true,false,chat));
  }
 }
}
