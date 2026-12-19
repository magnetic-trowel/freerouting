package app.freerouting.autoroute.pipeline;

import java.util.HashMap;
import java.util.Map;
import java.util.function.IntFunction;

/**
 * The work the job's routed connections measured, and from it the share of the work left that a
 * first-pass connection may use.
 *
 * <p>A connection's expected need is the mean work (search steps and metered work, with all its
 * retries) of the connections of its net that routed; without one, that of its net class; without
 * one, that of all. Wide power nets search wider rooms and need-width retries, so they need more
 * per connection than signals, and their shares are larger in proportion.
 *
 * <p>The bound only binds where the budget is short. When the expected need of all connections the
 * pass has still to try fits in the work left, no connection is bounded. Otherwise each gets the
 * work left in proportion to its expected need. Before any connection has routed there is nothing
 * measured, and each gets an equal share, so a first blocked connection still cannot spend the
 * budget of all the others.
 */
final class ConnectionNeed {

  /** Sum and count of the routed work, by net number. */
  private final Map<Integer, long[]> byNet = new HashMap<>();

  /** Sum and count of the routed work, by net class (any key; null: none). */
  private final Map<Object, long[]> byClass = new HashMap<>();

  private final long[] all = new long[2];

  /**
   * Records that a connection of net {@code netNo} (class {@code netClass}) routed for {@code
   * work}.
   */
  void routed(int netNo, Object netClass, long work) {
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

  /** Whether any connection has routed yet. */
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
   * The work the next connection (net {@code netNo}) of the first pass may use, 0 for no bound.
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
    if (!measured()) {
      return Math.max(1, workLeft / Math.max(1, connectionsToTry));
    }
    double total = 0;
    for (Map.Entry<Integer, Integer> e : remaining.entrySet()) {
      if (e.getValue() > 0) {
        total += e.getValue() * expected(e.getKey(), classOf.apply(e.getKey()));
      }
    }
    if (total <= workLeft) {
      return 0;
    }
    double share = workLeft * expected(netNo, classOf.apply(netNo)) / total;
    return Math.max(1, (long) share);
  }
}
