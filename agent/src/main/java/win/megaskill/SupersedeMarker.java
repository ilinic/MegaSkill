package win.megaskill;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Explicit, author-written supersede markers. Unlike the local-model check (which needs a newer similar document and a
 * model verdict), a marker is deterministic: the document says itself that it is obsolete. Recognized in the first or
 * last chunk of a document:
 * <pre>
 * &gt; **SUPERSEDED** by [Spec 1.15](final-spec-v1-15.md): reason        (line starting with uppercase SUPERSEDED)
 * Status: SUPERSEDED by final-spec-v1-15.md                           (also "Статус:")
 * superseded_by: knowledge/final-spec-v1-15.md                         (YAML-style key, path from skill root)
 * </pre>
 * Links on marker lines are resolved relative to the document's folder.
 * Markdown decoration (&gt;, *, _, #, -) before the keyword is ignored. Mentions inside running text do not count.
 */
final class SupersedeMarker {
 private SupersedeMarker(){}
 private static final String DECOR="[\\s>*_#`-]*";
 private static final Pattern LINE=Pattern.compile(
     "(?m)^"+DECOR+"(?:(?iu:status|статус)"+DECOR+":"+DECOR+")?SUPERSEDED\\b(.*)$");
 private static final Pattern KEY=Pattern.compile("(?im)^"+DECOR+"superseded_by"+DECOR+":\\s*(\\S.*)$");
 private static final Pattern LINK=Pattern.compile("\\]\\(\\s*<?([^)\\s>]+?\\.md)>?\\s*(?:\"[^\"]*\")?\\)");
 private static final Pattern BARE=Pattern.compile("([\\w./\\-]+\\.md)\\b");

 /** Result: superseded, with an optional skill-relative target path (null when the marker names none). */
 record Marker(String target){}

 /**
  * @param text a chunk of the document (first or last)
  * @param docPath skill-relative path of the document, used to resolve relative links
  * @return the marker, or null when the text carries none
  */
 static Marker find(String text,String docPath){
  if(text==null||text.isEmpty())return null;
  Matcher m=KEY.matcher(text);
  if(m.find())return new Marker(target(m.group(1),""));
  m=LINE.matcher(text);
  if(m.find())return new Marker(target(m.group(1),docPath));
  return null;
 }

 private static String target(String rest,String docPath){
  if(rest==null)return null;
  Matcher l=LINK.matcher(rest);
  String raw=l.find()?l.group(1):null;
  if(raw==null){Matcher b=BARE.matcher(rest);if(b.find())raw=b.group(1);}
  if(raw==null||raw.contains("://"))return null;
  return resolve(raw,docPath);
 }

 /** Resolves a link relative to the document's folder; returns null if it escapes the skill. */
 static String resolve(String link,String docPath){
  String base=docPath==null?"":docPath.replace('\\','/');
  int slash=base.lastIndexOf('/');
  String dir=slash>=0?base.substring(0,slash+1):"";
  String joined=link.startsWith("/")?link.substring(1):dir+link;
  java.util.Deque<String> parts=new java.util.ArrayDeque<>();
  for(String part:joined.split("/")){
   if(part.isEmpty()||part.equals("."))continue;
   if(part.equals("..")){if(parts.isEmpty())return null;parts.removeLast();}
   else parts.addLast(part);
  }
  return parts.isEmpty()?null:String.join("/",parts);
 }
}
