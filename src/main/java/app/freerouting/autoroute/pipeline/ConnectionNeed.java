package app.freerouting.autoroute.pipeline;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;

/**
 * The work the job's connections spent, and from it the share of the work left that a first-pass
 * connection may use.
 *
 * <p><b>Observations.</b> Each searched connection is one observation of its net's need: the work
 * it spent (search steps and metered work, with all its retries). A connection that ended without
 * reaching its share (routed or not) is uncensored: its need is the work it spent. A connection
 * that reached its share and failed is censored at that share: its need is at least the share, not
 * equal to it.
 *
 * <p><b>A censored connection's value</b> is the mean of the uncensored work above its share, of
 * its own net, or of its net class when the net has no uncensored observation: the expected need
 * given that the need is at least the share. With no uncensored observation above the share there
 * is no evidence of how much more it needs; it is valued at its share and gives no claim to extra.
 *
 * <p><b>A net's expected need</b> is the mean value of its observations; without one, that of its
 * net class; without one, that of all.
 *
 * <p><b>Shares.</b> Every connection gets at least the equal share: the work left over the
 * connections the pass has still to try. A connection whose expected need is above the equal share
 * gets extra, and the extra comes from the slack of the others: the work that the connections
 * expected to need less than the equal share are expected to leave of it. The extra of all
 * above-share connections together never exceeds that slack, so the expected work of the
 * connections still to try stays within the work left; when the slack does not cover every excess,
 * each gets the same fraction of its excess. A net whose observations are all censored without
 * evidence (a net that always fails at its share, such as a ground net whose connections all run
 * out) takes part in neither: it gets the equal share, and its lower bounds lend no slack. Each
 * share is finite, so one blocked connection cannot spend the budget of the others. Before any
 * connection has been searched nothing is measured, and each gets the equal share.
 */
final class ConnectionNeed {

  /** The uncensored work of a net or a net class, sorted on use, with suffix sums. */
  private static final class Pool {
    private final List<Long> values = new ArrayList<>();
    private long[] sorted = new long[0];
    private double[] suffix = new double[1];
    private boolean dirty;

    void add(long work) {
      values.add(work);
      dirty = true;
    }

    boolean isEmpty() {
      return values.isEmpty();
    }

    /** The mean of the values above {@code point}; NaN without one. */
    double meanAbove(long point) {
      if (dirty) {
        sorted = values.stream().mapToLong(Long::longValue).sorted().toArray();
        suffix = new double[sorted.length + 1];
        for (int i = sorted.length - 1; i >= 0; i--) {
          suffix[i] = suffix[i + 1] + sorted[i];
        }
        dirty = false;
      }
      int i = Arrays.binarySearch(sorted, point);
      i = i < 0 ? -i - 1 : i;
      while (i < sorted.length && sorted[i] <= point) {
        i++;
      }
      return i < sorted.length ? suffix[i] / (sorted.length - i) : Double.NaN;
    }
  }

  /** A sum and count of observation values, and whether any of them is evidenced. */
  private static final class Stat {
    double sum;
    long count;
    boolean evidenced;

    void add(double value, boolean evidence) {
      sum += value;
      count++;
      evidenced |= evidence;
    }

    void add(Stat other) {
      sum += other.sum;
      count += other.count;
      evidenced |= other.evidenced;
    }

    double mean() {
      return count > 0 ? sum / count : Double.NaN;
    }
  }

  /** The observations of each net: the work spent, and the share it was censored at (0: none). */
  private final Map<Integer, List<long[]>> byNet = new HashMap<>();

  private final Map<Integer, Object> classOfNet = new HashMap<>();
  private final Map<Integer, Pool> uncensoredByNet = new HashMap<>();
  private final Map<Object, Pool> uncensoredByClass = new HashMap<>();

  /** The statistics by net, recomputed after a new observation; null: stale. */
  private Map<Integer, Stat> netStats;

  private Map<Object, Stat> classStats;
  private Stat allStat;

  /** Records an uncensored connection of net {@code netNo} that spent {@code work}. */
  void tried(int netNo, Object netClass, long work) {
    tried(netNo, netClass, work, 0);
  }

  /**
   * Records that a connection of net {@code netNo} (class {@code netClass}) was searched and spent
   * {@code work}: censored at {@code censoredAt} when it reached that share and failed, uncensored
   * when {@code censoredAt} is 0.
   */
  void tried(int netNo, Object netClass, long work, long censoredAt) {
    long w = Math.max(0, work);
    long c = Math.max(0, censoredAt);
    byNet.computeIfAbsent(netNo, k -> new ArrayList<>()).add(new long[] {w, c});
    if (netClass != null) {
      classOfNet.put(netNo, netClass);
    }
    if (c == 0) {
      uncensoredByNet.computeIfAbsent(netNo, k -> new Pool()).add(w);
      if (netClass != null) {
        uncensoredByClass.computeIfAbsent(netClass, k -> new Pool()).add(w);
      }
    }
    netStats = null;
  }

  /** Whether any connection has been searched yet. */
  boolean measured() {
    return !byNet.isEmpty();
  }

  private void refresh() {
    if (netStats != null) {
      return;
    }
    netStats = new HashMap<>();
    classStats = new HashMap<>();
    allStat = new Stat();
    for (Map.Entry<Integer, List<long[]>> e : byNet.entrySet()) {
      int netNo = e.getKey();
      Object netClass = classOfNet.get(netNo);
      Pool pool = uncensoredByNet.get(netNo);
      if (pool == null && netClass != null) {
        pool = uncensoredByClass.get(netClass);
      }
      Stat stat = new Stat();
      for (long[] o : e.getValue()) {
        if (o[1] == 0) {
          stat.add(o[0], true);
        } else {
          double above = pool != null ? pool.meanAbove(o[1]) : Double.NaN;
          stat.add(Double.isNaN(above) ? o[1] : above, !Double.isNaN(above));
        }
      }
      netStats.put(netNo, stat);
      if (netClass != null) {
        classStats.computeIfAbsent(netClass, k -> new Stat()).add(stat);
      }
      allStat.add(stat);
    }
  }

  private Stat stat(int netNo, Object netClass) {
    refresh();
    Stat s = netStats.get(netNo);
    if (s == null && netClass != null) {
      s = classStats.get(netClass);
    }
    return s != null ? s : allStat;
  }

  /** The expected work of a connection of net {@code netNo}; NaN before anything is measured. */
  double expected(int netNo, Object netClass) {
    return stat(netNo, netClass).mean();
  }

  /**
   * The work the next connection (net {@code netNo}) of the first pass may use: at least the equal
   * share of the work left, at least 1.
   *
   * @param workLeft the work left of the job's budget
   * @param remaining connections the pass has still to try by net, this one included
   * @param classOf the net class of a net number (null: none)
   * @param connectionsToTry the connections the pass has still to try, this one included
   */
  long bound(
      long workLeft,
      int netNo,
      Map<Integer, Integer> remaining,
      IntFunction<Object> classOf,
      int connectionsToTry) {
    double equalShare = Math.max(0, workLeft) / (double) Math.max(1, connectionsToTry);
    long equal = Math.max(1, (long) equalShare);
    if (!measured()) {
      return equal;
    }
    Stat own = stat(netNo, classOf.apply(netNo));
    double need = own.mean();
    if (!own.evidenced || !(need > equalShare)) {
      return equal;
    }
    // the slack the connections expected below the equal share leave, and the excess of those
    // expected above it; nets without evidence take part in neither
    double slack = 0;
    double excess = 0;
    for (Map.Entry<Integer, Integer> e : remaining.entrySet()) {
      if (e.getValue() <= 0) {
        continue;
      }
      Stat s = stat(e.getKey(), classOf.apply(e.getKey()));
      if (!s.evidenced) {
        continue;
      }
      double netNeed = s.mean();
      if (netNeed < equalShare) {
        slack += e.getValue() * (equalShare - netNeed);
      } else {
        excess += e.getValue() * (netNeed - equalShare);
      }
    }
    if (!(excess > 0) || !(slack > 0)) {
      return equal;
    }
    double extra = (need - equalShare) * Math.min(1, slack / excess);
    return Math.max(equal, (long) (equalShare + extra));
  }
}
