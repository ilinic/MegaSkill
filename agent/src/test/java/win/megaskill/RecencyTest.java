package win.megaskill;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.nio.file.Path;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class RecencyTest {
 static final ObjectMapper JSON=new ObjectMapper();

 @Test void boostIsBoundedHalvesPerHalfLifeAndCanBeDisabled(){
  long now=1_800_000_000_000L,day=Recency.DAY_MS;
  assertEquals(1.0+Recency.MAX_BOOST,Recency.multiplier(now,now,90),1e-9);
  assertEquals(1.0+Recency.MAX_BOOST/2,Recency.multiplier(now-90*day,now,90),1e-9);
  assertEquals(1.0+Recency.MAX_BOOST/4,Recency.multiplier(now-180*day,now,90),1e-9);
  assertTrue(Recency.multiplier(now-3650*day,now,90)<1.0001);
  // Future timestamps (clock skew) are treated as "now", never above the cap.
  assertEquals(1.0+Recency.MAX_BOOST,Recency.multiplier(now+day,now,90),1e-9);
  assertEquals(1.0,Recency.multiplier(now,now,0));
  assertEquals(1.0,Recency.multiplier(0,now,90));
 }

 @Test void boundsAcceptDatesAndTimestamps()throws Exception{
  var a=JSON.readTree("{\"d\":\"2026-12-01\",\"t\":\"2026-12-01T09:30:00Z\",\"o\":\"2026-12-01T09:30:00+13:00\",\"bad\":\"yesterday\",\"num\":5}");
  assertEquals(java.time.Instant.parse("2026-12-01T00:00:00Z").toEpochMilli(),Recency.bound(a,"d"));
  assertEquals(java.time.Instant.parse("2026-12-01T09:30:00Z").toEpochMilli(),Recency.bound(a,"t"));
  assertEquals(java.time.Instant.parse("2026-11-30T20:30:00Z").toEpochMilli(),Recency.bound(a,"o"));
  assertNull(Recency.bound(a,"missing"));
  assertThrows(IllegalArgumentException.class,()->Recency.bound(a,"bad"));
  assertThrows(IllegalArgumentException.class,()->Recency.bound(a,"num"));
 }

 @Test void newestKeepsOnlyTheMostRecentWithinWindow(){
  var n=new Recency.Newest(3,100);
  for(int i=0;i<10;i++)n.offer(Path.of("f"+i),i*20L); // 0..180; window keeps >=100
  n.offer(Path.of("old"),50);
  List<Recency.Newest.Entry> out=n.drain();
  assertEquals(List.of(Path.of("f9"),Path.of("f8"),Path.of("f7")),out.stream().map(Recency.Newest.Entry::path).toList());
  assertTrue(n.drain().isEmpty());
  var none=new Recency.Newest(0,0);none.offer(Path.of("x"),1);assertTrue(none.drain().isEmpty());
 }
}
