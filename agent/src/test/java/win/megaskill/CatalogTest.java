package win.megaskill;

import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class CatalogTest {
 @TempDir Path temp;
 @Test void migratesAndMaintainsSnapshotAndCursor()throws Exception{
  Path lib=Files.createDirectories(temp.resolve("lib")),home=Files.createDirectories(temp.resolve("home"));
  Path file=Files.writeString(lib.resolve("dummy.md"),"text");
  var attrs=Files.readAttributes(file,BasicFileAttributes.class);
  try(var h=new History(home,lib,String::length)){
   for(String p:List.of("c.md","a.md","b.md"))h.record("lab",p,Filesafe.sha(p),p,attrs,"scan","filesystem",null,true);
   // Model an existing DB from before the catalogue was introduced.
   try(var c=h.open();var s=c.createStatement()){
    s.execute("DROP TRIGGER catalog_revision");
    s.execute("DROP TRIGGER catalog_insert");
    s.execute("DROP TRIGGER catalog_delete");
    s.execute("DROP TABLE live_catalog");
    s.execute("DROP TABLE catalog_counts");
    s.execute("DROP TABLE catalog_meta");
   }
  }
  try(var h=new History(home,lib,String::length)){
   var first=Catalog.page(h,"lab",0,2,null);
   assertEquals(List.of("a.md","b.md"),first.get("items"));
   assertEquals(3L,first.get("total"));
   assertEquals("b.md",first.get("next_path"));
   assertEquals(List.of("c.md"),Catalog.page(h,"lab",0,2,"b.md").get("items"));
   assertThrows(IllegalArgumentException.class,()->Catalog.page(h,"lab",1,2,"b.md"));
   h.record("lab","a.md",Filesafe.sha("changed"),"changed",attrs,"scan","filesystem",null,true);
   assertEquals(3L,Catalog.page(h,"lab",0,10,null).get("total"));
   h.delete("lab","b.md","filesystem");
   assertEquals(List.of("a.md","c.md"),Catalog.page(h,"lab",0,10,null).get("items"));
   assertEquals(2L,Catalog.page(h,"lab",0,10,null).get("total"));
   assertEquals(2,Main.JSON.valueToTree(h.list("lab","b.md",Main.JSON.createObjectNode())).path("items").size());
   h.record("lab","b.md",Filesafe.sha("new"),"new",attrs,"scan","filesystem",null,true);
  }
  try(var h=new History(home,lib,String::length)){assertEquals(3L,Catalog.page(h,"lab",0,10,null).get("total"));}
 }
 @Test void largeCatalogueUsesBoundedPages()throws Exception{
  Path lib=Files.createDirectories(temp.resolve("lib")),home=Files.createDirectories(temp.resolve("home"));
  int n=Integer.getInteger("megaskill.catalog.benchmark",100_000);
  try(var h=new History(home,lib,String::length)){
   try(var c=h.open();var s=c.createStatement()){
    c.setAutoCommit(false);
    s.execute("WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM seq WHERE n<"+n+") INSERT INTO documents(id,skill,path) SELECT n,'large',printf('doc-%09d.md',n) FROM seq");
    s.execute("INSERT INTO versions(document,version,observed,action,author,restorable,chars,deleted,provenance) SELECT id,'test',1,'scan','test',0,0,0,json_object('platform','filesystem','model','unknown','platform_source','local_operation','model_source','unknown','recorded_at','1970-01-01T00:00:00.001Z') FROM documents");
    c.commit();
   }
   String after=String.format("doc-%09d.md",n-100);
   long start=System.nanoTime();
   var first=Catalog.page(h,"large",0,50,null);
   var last=Catalog.page(h,"large",0,50,after);
   double ms=(System.nanoTime()-start)/1e6;
   System.out.printf(Locale.ROOT,"CATALOG benchmark %,d rows: first + deep page %.3f ms%n",n,ms);
   assertEquals((long)n,first.get("total"));assertEquals(50,((List<?>)first.get("items")).size());
   assertEquals(String.format("doc-%09d.md",n-99),((List<?>)last.get("items")).getFirst());
   assertEquals(String.format("doc-%09d.md",n-50),last.get("next_path"));
   // Verify SQLite uses the primary-key range rather than scanning/sorting the catalogue.
   try(var c=h.open();var p=History.sql(c,"EXPLAIN QUERY PLAN SELECT path FROM live_catalog WHERE skill=? AND path>? ORDER BY path LIMIT ?","large",after,50);var r=p.executeQuery()){
    assertTrue(r.next());String plan=r.getString(4).toLowerCase(Locale.ROOT);
    assertTrue(plan.contains("search")&&plan.contains("path>"),plan);
   }
  }
 }
}
