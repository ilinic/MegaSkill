package win.megaskill;

import java.nio.file.Path;
import java.util.*;

/**
 * Bounded, deduplicated priority queue for document indexing with aging and anti-starvation.
 */
final class IndexQueue {
 enum Priority {
  AGENT_WRITE(1, "agent_write"),
  RECENT_READ(2, "recent_read"),
  WATCHER(3, "watcher"),
  ACTIVE_PROJECT(4, "active_project"),
  NORMAL_SCAN(5, "normal_scan"),
  ARCHIVE_LARGE(6, "archive_large");

  final int rank;
  final String label;
  Priority(int rank, String label) { this.rank = rank; this.label = label; }
 }

 record Item(Path path, Priority priority, boolean fullHash, long enqueuedAtNanos, long seq) {}

 static final int MAX_TOTAL = 16_384;
 static final int RESERVED_HIGH = 4_096;
 static final int HIGH_STREAK_LIMIT = 6;
 static final long AGING_STEP_MS = 60_000L;
 static final int ACTIVE_DIR_CAP = 16;

 private final Map<Path, Item> byPath = new LinkedHashMap<>();
 private final Map<Path, Long> activeDirs = new LinkedHashMap<>(16, 0.75f, true) {
  @Override protected boolean removeEldestEntry(Map.Entry<Path, Long> eldest) {
   return size() > ACTIVE_DIR_CAP;
  }
 };
 private long seqCounter;
 private int highStreak;
 private boolean overflow;

 synchronized void markActiveDir(Path dir) {
  if (dir == null) return;
  activeDirs.put(dir.normalize(), System.nanoTime());
 }

 synchronized boolean isActiveDir(Path file) {
  if (file == null || activeDirs.isEmpty()) return false;
  Path parent = file.normalize().getParent();
  return parent != null && activeDirs.containsKey(parent);
 }

 synchronized boolean enqueue(Path path, Priority priority, boolean fullHash) {
  return enqueueAt(path, priority, fullHash, System.nanoTime());
 }

 synchronized boolean enqueueAt(Path path, Priority priority, boolean fullHash, long enqueuedAtNanos) {
  if (path == null || priority == null) return false;
  Path key = path.normalize();
  Item existing = byPath.get(key);
  if (existing != null) {
   Priority best = existing.priority.rank <= priority.rank ? existing.priority : priority;
   boolean nextFull = existing.fullHash || fullHash;
   if (best != existing.priority || nextFull != existing.fullHash) {
    byPath.put(key, new Item(key, best, nextFull, existing.enqueuedAtNanos, existing.seq));
   }
   return true;
  }
  if (priority.rank >= Priority.NORMAL_SCAN.rank && byPath.size() >= MAX_TOTAL - RESERVED_HIGH) {
   overflow = true;
   return false;
  }
  if (priority.rank <= Priority.ACTIVE_PROJECT.rank && byPath.size() >= MAX_TOTAL) {
   if (!evictOneLow()) {
    overflow = true;
    return false;
   }
   overflow = true;
  }
  byPath.put(key, new Item(key, priority, fullHash, enqueuedAtNanos, ++seqCounter));
  return true;
 }

 private boolean evictOneLow() {
  Path candidate = null;
  for (Item item : byPath.values()) {
   if (item.priority.rank >= Priority.NORMAL_SCAN.rank) {
    if (candidate == null || item.priority.rank > byPath.get(candidate).priority.rank) {
     candidate = item.path;
    }
   }
  }
  if (candidate != null) {
   byPath.remove(candidate);
   return true;
  }
  return false;
 }

 synchronized void requeue(Item item) {
  if (item == null) return;
  Item existing = byPath.get(item.path);
  if (existing == null) {
   if (byPath.size() < MAX_TOTAL) byPath.put(item.path, item);
   else overflow = true;
   return;
  }
  Priority best = existing.priority.rank <= item.priority.rank ? existing.priority : item.priority;
  boolean nextFull = existing.fullHash || item.fullHash;
  long earliest = Math.min(existing.enqueuedAtNanos, item.enqueuedAtNanos);
  long seq = Math.min(existing.seq, item.seq);
  byPath.put(item.path, new Item(item.path, best, nextFull, earliest, seq));
 }

 synchronized Item poll() { return poll(System.nanoTime()); }

 synchronized Item poll(long nowNanos) {
  if (byPath.isEmpty()) return null;
  boolean forceLow = highStreak >= HIGH_STREAK_LIMIT && hasLowLocked();
  Item chosen = null;
  int chosenEff = Integer.MAX_VALUE;
  for (Item item : byPath.values()) {
   if (forceLow && item.priority.rank < Priority.NORMAL_SCAN.rank) continue;
   int eff = effectiveRank(item, nowNanos);
   if (chosen == null || eff < chosenEff
       || (eff == chosenEff && (item.priority.rank < chosen.priority.rank
       || (item.priority.rank == chosen.priority.rank && item.seq < chosen.seq)))) {
    chosen = item;
    chosenEff = eff;
   }
  }
  if (chosen == null) return null;
  byPath.remove(chosen.path);
  if (chosen.priority.rank <= Priority.ACTIVE_PROJECT.rank) highStreak++;
  else highStreak = 0;
  return chosen;
 }

 private static int effectiveRank(Item item, long nowNanos) {
  if (item.priority.rank <= Priority.RECENT_READ.rank) return item.priority.rank;
  long ageMs = Math.max(0L, (nowNanos - item.enqueuedAtNanos) / 1_000_000L);
  int boost = (int) Math.min(3L, ageMs / AGING_STEP_MS);
  return Math.max(Priority.WATCHER.rank, item.priority.rank - boost);
 }

 private boolean hasLowLocked() {
  for (Item item : byPath.values()) {
   if (item.priority.rank >= Priority.NORMAL_SCAN.rank) return true;
  }
  return false;
 }

 synchronized boolean hasUrgent() {
  for (Item item : byPath.values()) {
   if (item.priority.rank <= Priority.WATCHER.rank) return true;
  }
  return false;
 }

 synchronized boolean hasHigherPriorityThan(Priority p) {
  if (p == null) return !byPath.isEmpty();
  for (Item item : byPath.values()) {
   if (item.priority.rank < p.rank) return true;
  }
  return false;
 }

 synchronized int size() { return byPath.size(); }
 synchronized boolean isEmpty() { return byPath.isEmpty(); }
 synchronized boolean consumeOverflow() { boolean prev = overflow; overflow = false; return prev; }

 synchronized int urgentCount() {
  int c = 0;
  for (Item item : byPath.values()) if (item.priority.rank <= Priority.WATCHER.rank) c++;
  return c;
 }

 synchronized long oldestAgeMs(long nowNanos) {
  long oldest = 0;
  for (Item item : byPath.values()) {
   long age = Math.max(0L, (nowNanos - item.enqueuedAtNanos) / 1_000_000L);
   if (age > oldest) oldest = age;
  }
  return oldest;
 }

 synchronized int[] countsByPriority() {
  int[] counts = new int[Priority.values().length];
  for (Item item : byPath.values()) counts[item.priority.rank - 1]++;
  return counts;
 }
}
