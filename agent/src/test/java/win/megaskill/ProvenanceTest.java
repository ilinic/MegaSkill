package win.megaskill;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ProvenanceTest {
 @TempDir Path dir;
 static ObjectNode n(String json)throws Exception{return (ObjectNode)Main.JSON.readTree(json);}
 static JsonNode json(Object x){return Main.JSON.valueToTree(x);}
 static History.Head add(History h,Path file,String text)throws Exception{
  Files.writeString(file,text);
  return h.record("demo","notes.md",Filesafe.sha(text),text,Files.readAttributes(file,BasicFileAttributes.class),"replace","mcp",null,true);
 }
 @Test void publicRpcRejectsLegacyNames()throws Exception{
  var req=n("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"delete_document\",\"arguments\":{}}}");
  var res=json(Main.rpc(req,(name,args)->{throw new AssertionError("legacy must not dispatch");}));
  assertTrue(res.at("/result/isError").asBoolean());
 }
 @Test void declaredAndRegisteredIdentity(){
  var blank=Main.JSON.createObjectNode();
  assertThrows(IllegalArgumentException.class,()->Provenance.resolve(blank,null));
  var trusted=Provenance.Identity.registered("chatgpt");
  assertEquals("registered_client",Provenance.resolve(blank,trusted).platformSource());
  assertThrows(IllegalArgumentException.class,()->Provenance.resolve(blank.deepCopy().put("platform","claude"),trusted));
  var declared=Provenance.resolve(blank.deepCopy().put("platform","Claude").put("model","opus"),null);
  assertEquals("claude",declared.platform());assertEquals("declared",declared.modelSource());
  assertEquals("unknown",Provenance.resolve(blank,trusted).model());
  assertThrows(IllegalArgumentException.class,()->Provenance.resolve(blank.deepCopy().put("conversation_url","https://example.org/?token=x"),trusted));
  assertThrows(IllegalArgumentException.class,()->Provenance.resolve(blank.deepCopy().put("platform","legacy_unknown"),null));
 }
 @Test void provenanceAndLinkedEventCommitTogether()throws Exception{
  Path root=Files.createDirectory(dir.resolve("root")),home=Files.createDirectory(dir.resolve("home")),file=root.resolve("notes.md");
  try(var h=new History(home,root,String::length)){
   History.Head r1,r2;
   var first=Provenance.resolve(n("{\"platform\":\"chatgpt\",\"model\":\"gpt-test\"}"),null);
   try(var w=new Provenance.Write(first,n("{\"idea\":\"A\",\"status\":\"decision\",\"note\":\"test\",\"expected_version\":\"new\"}"))){
    h.stageWrite("demo","notes.md",Filesafe.sha("old"),"replace","mcp",w);
    r1=add(h,file,"old");assertNotNull(w.result);assertNull(h.pending("demo","notes.md"));
   }
   var second=Provenance.resolve(n("{}"),Provenance.Identity.registered("claude"));
   try(var w=new Provenance.Write(second,null)){r2=add(h,file,"new");}
   assertEquals("chatgpt",h.provenance(r1.id()).get("platform"));
   assertEquals("claude",h.provenance(r2.id()).get("platform"));
   assertEquals("gpt-test",h.provenance(r1.id()).get("model"));
   assertEquals(r1.id(),json(h.events("demo",n("{\"idea\":\"A\"}"))).at("/items/0/revision").asInt());
   assertEquals("chatgpt",json(h.events("demo",n("{}"))).at("/items/0/provenance/platform").asText());
   assertEquals(1,json(h.list("demo","notes.md",n("{\"platform\":\"claude\"}"))).path("items").size());
   assertEquals("chatgpt",json(h.get("demo","notes.md",n("{\"revision\":"+r1.id()+"}"))).at("/provenance/platform").asText());
   try(var w=new Provenance.Write(first,n("{\"idea\":\"A\",\"status\":\"decision\",\"note\":\"conflict\",\"expected_version\":\"new\"}"))){
    assertThrows(IllegalArgumentException.class,()->add(h,file,"conflict"));
   }
   assertEquals(r2,h.head("demo","notes.md"));
   assertEquals(2,json(h.list("demo","notes.md",n("{}"))).path("items").size());
  }
 }
 @Test void migratesLegacyRowsWithoutChangingRevisions()throws Exception{
  Path root=Files.createDirectory(dir.resolve("root")),home=Files.createDirectory(dir.resolve("home"));
  Path db=Files.createDirectory(home.resolve("history")).resolve(Filesafe.sha(root.toString())+".sqlite");
  String hash=Filesafe.sha("old");
  try(var c=DriverManager.getConnection("jdbc:sqlite:"+db);var st=c.createStatement()){
   st.execute("CREATE TABLE documents(id INTEGER PRIMARY KEY,skill TEXT NOT NULL,path TEXT NOT NULL,UNIQUE(skill,path))");
   st.execute("CREATE TABLE versions(id INTEGER PRIMARY KEY,document INTEGER NOT NULL REFERENCES documents(id),version TEXT NOT NULL,observed INTEGER NOT NULL,created INTEGER,modified INTEGER,action TEXT NOT NULL,author TEXT NOT NULL,restored_from INTEGER REFERENCES versions(id),restorable INTEGER NOT NULL,chars INTEGER NOT NULL,deleted INTEGER NOT NULL)");
   st.execute("CREATE TABLE chunks(id INTEGER PRIMARY KEY,sha TEXT UNIQUE NOT NULL,body TEXT NOT NULL)");
   st.execute("CREATE TABLE version_chunks(revision INTEGER REFERENCES versions(id),pos INTEGER,chunk INTEGER NOT NULL REFERENCES chunks(id),original INTEGER NOT NULL,PRIMARY KEY(revision,original,pos)) WITHOUT ROWID");
   st.execute("CREATE TABLE knowledge_events(id INTEGER PRIMARY KEY,skill TEXT NOT NULL,idea TEXT NOT NULL,observed INTEGER NOT NULL,status TEXT NOT NULL,note TEXT NOT NULL,author TEXT NOT NULL,revision INTEGER REFERENCES versions(id),previous TEXT NOT NULL,version TEXT NOT NULL UNIQUE)");
   st.execute("INSERT INTO documents VALUES(5,'demo','notes.md')");
   st.execute("INSERT INTO versions VALUES(7,5,'"+hash+"',1,1,1,'create','mcp',NULL,1,3,0)");
   st.execute("INSERT INTO chunks VALUES(3,'"+hash+"','old')");
   st.execute("INSERT INTO version_chunks VALUES(7,0,3,0)");
   st.execute("INSERT INTO knowledge_events VALUES(2,'demo','A',1,'decision','old note','mcp',7,'new','event-hash')");
  }
  for(int i=0;i<2;i++)try(var h=new History(home,root,String::length)){
   assertEquals("legacy_unknown",h.provenance(7).get("platform"));
   assertEquals(hash,h.head("demo","notes.md").version());
   assertEquals("old",h.revision("demo","notes.md",7).text());
   assertEquals("event-hash",json(h.events("demo",n("{}"))).at("/items/0/version").asText());
   assertEquals("legacy_unknown",json(h.events("demo",n("{}"))).at("/items/0/provenance/platform").asText());
  }
 }
}
