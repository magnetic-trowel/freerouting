package app.freerouting.datastructures;

/**
 * Counts, per thread, the nodes the shape search trees visit: in overlap queries and in the
 * completion of expansion rooms. That is most of what routing a connection costs beyond its maze
 * search steps: setting up the search (the rooms around its start and destination), the rooms a
 * step opens, and inserting what it found. A maze step counts once whether it opens no room or a
 * large one, so on a board with many items a short search can cost far more than its steps. The
 * count is deterministic: the same queries on the same trees give the same count on any machine. A
 * pass loop runs on one thread, so the difference of two readings on that thread is its tree work.
 */
public final class TreeWorkMeter {

  private static final ThreadLocal<long[]> COUNT = ThreadLocal.withInitial(() -> new long[1]);

  private TreeWorkMeter() {}

  /** Counts {@code nodes} tree nodes visited on the current thread. */
  public static void add(long nodes) {
    if (nodes > 0) {
      COUNT.get()[0] += nodes;
    }
  }

  /** The tree nodes counted on the current thread so far. */
  public static long count() {
    return COUNT.get()[0];
  }
}
