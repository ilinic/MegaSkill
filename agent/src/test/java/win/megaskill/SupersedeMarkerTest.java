package win.megaskill;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SupersedeMarkerTest {
 @Test void recognizesExplicitMarkerLines(){
  String doc="knowledge/final-spec-v1-14.md";
  assertEquals("knowledge/final-spec-v1-15.md",SupersedeMarker.find("# Spec\n\n> **SUPERSEDED** by [ТЗ 1.15](final-spec-v1-15.md): history only.\n",doc).target());
  assertEquals("knowledge/final-spec-v1-15.md",SupersedeMarker.find("Status: SUPERSEDED by final-spec-v1-15.md\n",doc).target());
  assertEquals("knowledge/final-spec-v1-15.md",SupersedeMarker.find("**Статус:** SUPERSEDED, см. [x](./final-spec-v1-15.md)",doc).target());
  assertEquals("knowledge/final-spec-v1-15.md",SupersedeMarker.find("---\nsuperseded_by: knowledge/final-spec-v1-15.md\n---\n",doc).target());
  assertEquals("specs/new.md",SupersedeMarker.find("SUPERSEDED by [new](../specs/new.md)",doc).target());
  assertNull(SupersedeMarker.find("SUPERSEDED (no successor named)",doc).target());
  assertNull(SupersedeMarker.find("SUPERSEDED by [site](https://example.com/a.md)",doc).target());
  assertNull(SupersedeMarker.find("SUPERSEDED by [x](../../escape.md)",doc).target());
 }

 @Test void ignoresMentionsInRunningText(){
  String doc="knowledge/a.md";
  assertNull(SupersedeMarker.find("The old plan was SUPERSEDED by the spec.",doc));
  assertNull(SupersedeMarker.find("> **Superseded for pilot execution:** see pilot-spec.md",doc));
  assertNull(SupersedeMarker.find("Supersedes 1.14. SUPERSEDES nothing else.",doc));
  assertNull(SupersedeMarker.find("> **СТАТУС: ЧЕРНОВИК, ВОШЁЛ В ТЗ 1.4 (SUPERSEDED).**",doc));
  assertNull(SupersedeMarker.find("",doc));
  assertNull(SupersedeMarker.find(null,doc));
 }
}
