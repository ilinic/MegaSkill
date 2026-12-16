package win.megaskill;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.*;

/** File-modification-time helpers for search filters, the freshness boost and newest-first scanning. */
final class Recency {
 private Recency(){}
 static final long DAY_MS=86_400_000L;
 /** Default half-life of the freshness boost; 0 disables it per query. */
 static final int DEFAULT_HALF_LIFE_DAYS=90;
 static final int MAX_HALF_LIFE_DAYS=3650;
 /** Upper bound of the freshness boost: a file modified just now scores at most 10% higher than an old one. */
 static final double MAX_BOOST=0.10;
 /** Full scans first index files modified within this window, newest first. */
 static final long RECENT_WINDOW_MS=7*DAY_MS;
 static final int RECENT_FIRST_MAX=512;

 /** Multiplicative freshness boost in [1, 1+MAX_BOOST], halving every halfLifeDays. Unknown times get no boost. */
 static double multiplier(long modifiedMs,long nowMs,int halfLifeDays){
  if(halfLifeDays<=0||modifiedMs<=0)return 1.0;
  double ageDays=Math.max(0L,nowMs-modifiedMs)/(double)DAY_MS;
  return 1.0+MAX_BOOST*Math.pow(0.5,ageDays/halfLifeDays);
 }

 /**
  * Parses an optional bound: an ISO-8601 instant with timezone (2026-12-01T09:30:00Z) or a date (2026-12-01, start of
  * that day in UTC). Returns null when the argument is absent.
  */
 static Long bound(JsonNode a,String key){
  JsonNode n=a.get(key);
  if(n==null||n.isNull())return null;
  if(!n.isTextual())throw new IllegalArgumentException("Invalid "+key+": use an ISO-8601 date or timestamp");
  String s=n.asText().strip();
  try{
   if(s.length()==10)return LocalDate.parse(s).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
   return Instant.parse(s).toEpochMilli();
  }catch(DateTimeParseException|ArithmeticException e){
   throw new IllegalArgumentException("Invalid "+key+": use an ISO-8601 date (2026-12-01) or timestamp with timezone");
  }
 }

 /** Bounded selection of the newest files (min-heap), so a newest-first pass needs O(limit) memory on any corpus. */
 static final class Newest {
  record Entry(Path path,long modifiedMs){}
  private final int limit;
  private final long notBefore;
  private final PriorityQueue<Entry> heap=new PriorityQueue<>(Comparator.comparingLong(Entry::modifiedMs));
  Newest(int limit,long notBefore){this.limit=limit;this.notBefore=notBefore;}
  void offer(Path p,long modifiedMs){
   if(modifiedMs<notBefore||limit<=0)return;
   if(heap.size()<limit){heap.add(new Entry(p,modifiedMs));return;}
   if(heap.peek().modifiedMs()<modifiedMs){heap.poll();heap.add(new Entry(p,modifiedMs));}
  }
  /** Newest first. */
  List<Entry> drain(){
   List<Entry> out=new ArrayList<>(heap);
   heap.clear();
   out.sort(Comparator.comparingLong(Entry::modifiedMs).reversed());
   return out;
  }
 }
}
