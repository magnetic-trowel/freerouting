package app.freerouting.autoroute.pipeline;

import java.util.HashMap;
import java.util.Map;
import java.util.function.IntFunction;

/**
 * The work the job's connections spent, and from it the share of the work left that a first-pass
 * connection may use.
 *
 * <p>A connection's expected need is the mean work (search steps and metered work, with all its
 * retries) of the connections of its net that were searched, routed or not; without one, that of
 * its net class; without one, that of all. A connection that failed counts at the work it spent,
 * one that reached its share at its share, so the need is not biased toward the easy ones.
 *
 * <p>Every connection gets at least the equal share: the work left over the connections the pass
 * has still to try. A connection whose expected need is above the equal share gets extra, and the
 * extra comes from the slack of the others: the work that the connections expected to need less
 * than the equal share are expected to leave of it. The extra of all above-share connections
 * together never exceeds that slack, so the expected work of the connections still to try stays
 * within the work left; when the slack does not cover every excess, each gets the same fraction of
 * its excess. Wide power nets search wider rooms and take need-width retries, so they need more per
 * connection than signals; on a board whose signals are cheap they get the room the signals leave.
 * Each share is finite, so one blocked connection cannot spend the budget of the others. Before any
 * connection has been searched nothing is measured, and each gets the equal share.
 */
final class ConnectionNeed {

  /** Sum and count of the spent work, by net number. */
  private final Map<Integer, long[]> byNet = new HashMap<>();

  /** Sum and count of the spent work, by net class (any key; null: none). */
  private final Map<Object, long[]> byClass = new HashMap<>();

  private final long[] all = new long[2];

  /**
   * Records that a connection of net {@code netNo} (class {@code netClass}) was searched and spent
   * {@code work}, routed or not.
   */
  void tried(int netNo, Object netClass, long work) {
    long w = Math.max(0, work);
    add(byNet.computeIfAbsent(netNo, k -> new long[2]), w);
    if (netClass != null) {
      add(byClass.computeIfAbsent(netClass, k -> new long[2]), w);
    }
    add(all, w);
  }

  private static void add(long[] sumCount, long work) {
    sumCount[0] += work;
    sumCount[1]++;
  }

  /** Whether any connection has been searched yet. */
  boolean measured() {
    return all[1] > 0;
  }

  /** The expected work of a connection of net {@code netNo}; NaN before anything is measured. */
  double expected(int netNo, Object netClass) {
    long[] s = byNet.get(netNo);
    if (s == null && netClass != null) {
      s = byClass.get(netClass);
    }
    if (s == null) {
      s = all;
    }
    return s[1] > 0 ? (double) s[0] / s[1] : Double.NaN;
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
    double need = expected(netNo, classOf.apply(netNo));
    if (!(need > equalShare)) {
      return equal;
    }
    // the slack the connections expected below the equal share leave, and the excess of those
    // expected above it
    double slack = 0;
    double excess = 0;
    for (Map.Entry<Integer, Integer> e : remaining.entrySet()) {
      if (e.getValue() <= 0) {
        continue;
      }
      double netNeed = expected(e.getKey(), classOf.apply(e.getKey()));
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
