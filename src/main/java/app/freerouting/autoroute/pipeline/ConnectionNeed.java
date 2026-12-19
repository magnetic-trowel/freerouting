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
 * one that reached its share at its share, so the need is not biased toward the connections that
 * were easy enough to route. Wide power nets search wider rooms and take need-width retries, so
 * they need more per connection than signals, and their shares are larger in proportion.
 *
 * <p>Each connection gets the work left in proportion to its expected need among the connections
 * the pass has still to try, so the shares of all of them add up to the work left. There is no
 * unbounded case: the work of a connection that reached its share is only a lower bound of its
 * need, so no total can show that the pass fits. Before any connection has been searched there is
 * nothing measured, and each gets an equal share.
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
   * The work the next connection (net {@code netNo}) of the first pass may use, at least 1.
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
    long equal = Math.max(1, workLeft / Math.max(1, connectionsToTry));
    if (!measured()) {
      return equal;
    }
    double total = 0;
    for (Map.Entry<Integer, Integer> e : remaining.entrySet()) {
      if (e.getValue() > 0) {
        total += e.getValue() * expected(e.getKey(), classOf.apply(e.getKey()));
      }
    }
    double need = expected(netNo, classOf.apply(netNo));
    if (!(total > 0) || !(need > 0)) {
      // nothing measured that could weigh this connection against the others
      return equal;
    }
    return Math.max(1, (long) (workLeft * need / total));
  }
}
