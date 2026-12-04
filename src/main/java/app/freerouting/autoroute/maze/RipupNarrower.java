package app.freerouting.autoroute.maze;

import app.freerouting.autoroute.AutorouteAttemptResult;
import app.freerouting.autoroute.AutorouteAttemptState;
import app.freerouting.autoroute.pipeline.NeckRewidener;
import app.freerouting.board.facade.RoutingBoard;
import app.freerouting.board.model.items.Item;
import app.freerouting.board.model.items.Trace;
import app.freerouting.board.model.structure.FixedState;
import app.freerouting.board.trace.PolylineTrace;
import app.freerouting.geometry.planar.Polyline;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;

/**
 * HaslamPCB {@code router.autorouter.narrow_before_ripup}: wide first, narrowed where another
 * connection needs the room, ripped only where narrowing is not enough.
 *
 * <p>Power traces route at their wide class width where there is room. When the maze finds that a
 * connection needs room such a trace holds (it would rip it), the trace is narrowed instead:
 *
 * <ol>
 *   <li>{@link #candidates}: the traces the found route would rip that are wider than the neck width
 *       and whose connection loses nothing else (a connection that also loses a via or a narrow
 *       trace is torn up anyway).
 *   <li>{@link #narrowThenRoute}: each is replaced by a copy at the neck width on its own polyline
 *       (connectivity unchanged), and the connection is searched again on that board: the room the
 *       traces gave up is free space now; their cores are obstacles, ripped at the full cost where
 *       the connection cannot do without (the maze prices crossing a wider trace as narrowing it,
 *       {@link MazeRipupResolver}: the core at a rip-up's cost, the width beyond at {@code
 *       narrow_cost} of it).
 *   <li>The narrowed copies still on the board are re-widened toward their old width wherever the
 *       new connection leaves room ({@link NeckRewidener#widenTrace}: piecewise, each piece checked,
 *       restored when anything is wrong).
 *   <li>If the second search finds nothing, the traces are put back as they were and the connection
 *       is routed as without this setting (it rips them).
 * </ol>
 */
public final class RipupNarrower {

  /** Over the run: traces narrowed instead of ripped / re-widened in part / restored after a failed retry. */
  public static final AtomicLong NARROWED = new AtomicLong();

  public static final AtomicLong REWIDENED = new AtomicLong();
  public static final AtomicLong RESTORED = new AtomicLong();

  /** Connections the narrowed retry routed / that fell back to ripping. */
  public static final AtomicLong ROUTED = new AtomicLong();

  public static final AtomicLong FELL_BACK = new AtomicLong();

  private RipupNarrower() {}

  /** Whether {@code trace} may give up width down to {@code floorHalfWidth} instead of being ripped. */
  static boolean narrowable(Trace trace, int floorHalfWidth) {
    return trace instanceof PolylineTrace
        && trace.netCount() == 1
        && trace.getHalfWidth() > floorHalfWidth
        && trace.isOnTheBoard()
        && !trace.isUserFixed()
        && !trace.isDeletionForbidden();
  }

  /** The traces of {@code rippedItems} to narrow instead of ripping (see the class comment). */
  static List<PolylineTrace> candidates(Collection<Item> rippedItems, int floorHalfWidth) {
    if (rippedItems == null || rippedItems.isEmpty()) {
      return List.of();
    }
    Set<Item> others = new HashSet<>();
    List<PolylineTrace> wide = new ArrayList<>();
    for (Item item : rippedItems) {
      if (item instanceof Trace trace && narrowable(trace, floorHalfWidth)) {
        wide.add((PolylineTrace) trace);
      } else {
        others.add(item);
      }
    }
    List<PolylineTrace> out = new ArrayList<>();
    for (PolylineTrace trace : wide) {
      boolean torn = false;
      for (Item other : trace.getConnectionItems()) {
        if (others.contains(other)) {
          torn = true;
          break;
        }
      }
      if (!torn) {
        out.add(trace);
      }
    }
    return out;
  }

  /** A trace as it was, and the neck-width copy that replaced it. */
  private record Narrowed(
      Polyline polyline,
      int layer,
      int halfWidth,
      int[] nets,
      int clearanceClass,
      FixedState fixed,
      PolylineTrace copy) {}

  /**
   * Narrows {@code traces} and routes the connection again (see the class comment). Fills {@code
   * rippedItemList} and {@code ripupCosts} as the routing that succeeded did.
   */
  static AutorouteAttemptResult narrowThenRoute(
      AutorouteEngine engine,
      RoutingBoard board,
      List<PolylineTrace> traces,
      Set<Item> startSet,
      Set<Item> destSet,
      AutorouteControl ctrl,
      SortedSet<Item> rippedItemList,
      Map<Item, Integer> ripupCosts) {
    int floor = ctrl.narrowFloorHalfWidth;
    List<Narrowed> narrowed = new ArrayList<>();
    for (PolylineTrace trace : traces) {
      if (!trace.isOnTheBoard()) {
        continue;
      }
      Narrowed was =
          new Narrowed(
              trace.polyline(),
              trace.getLayer(),
              trace.getHalfWidth(),
              trace.netNumbers.clone(),
              trace.clearanceClassIndex(),
              trace.getFixedState(),
              null);
      board.removeItem(trace);
      PolylineTrace copy =
          board.insertTraceWithoutCleaning(
              was.polyline(), was.layer(), floor, was.nets(), was.clearanceClass(), was.fixed());
      narrowed.add(
          new Narrowed(
              was.polyline(), was.layer(), was.halfWidth(), was.nets(), was.clearanceClass(),
              was.fixed(), copy));
    }
    SortedSet<Item> ripped = new TreeSet<>();
    Map<Item, Integer> costs = ripupCosts == null ? null : new HashMap<>();
    ctrl.narrowRetry = true;
    AutorouteAttemptResult result;
    try {
      result = engine.autorouteConnection(startSet, destSet, ctrl, ripped, costs);
    } finally {
      ctrl.narrowRetry = false;
    }
    if (result.state == AutorouteAttemptState.ROUTED) {
      ROUTED.incrementAndGet();
      rippedItemList.clear();
      rippedItemList.addAll(ripped);
      if (ripupCosts != null) {
        ripupCosts.clear();
        ripupCosts.putAll(costs);
      }
      for (Narrowed n : narrowed) {
        if (n.copy() == null || !n.copy().isOnTheBoard()) {
          continue; // its core was ripped after all: its connection is routed again later
        }
        NARROWED.incrementAndGet();
        if (NeckRewidener.widenTrace(board, n.copy(), n.halfWidth())) {
          REWIDENED.incrementAndGet();
        }
      }
      return result;
    }
    // Nothing found even with the room: put the traces back and route as without narrowing.
    FELL_BACK.incrementAndGet();
    for (Narrowed n : narrowed) {
      if (n.copy() != null && n.copy().isOnTheBoard()) {
        board.removeItem(n.copy());
      }
      board.insertTraceWithoutCleaning(
          n.polyline(), n.layer(), n.halfWidth(), n.nets(), n.clearanceClass(), n.fixed());
      RESTORED.incrementAndGet();
    }
    ctrl.narrowRetry = true;
    try {
      return engine.autorouteConnection(startSet, destSet, ctrl, rippedItemList, ripupCosts);
    } finally {
      ctrl.narrowRetry = false;
    }
  }

  /** One line for the log: what narrow_before_ripup did over the run. */
  public static String summary() {
    return "Narrow before ripup: "
        + ROUTED.get()
        + " connection(s) routed through room narrowed traces gave up ("
        + NARROWED.get()
        + " traces narrowed instead of ripped, "
        + REWIDENED.get()
        + " re-widened in part), "
        + FELL_BACK.get()
        + " fell back to ripping";
  }

  /** Resets the counters (tests). */
  public static void reset() {
    NARROWED.set(0);
    REWIDENED.set(0);
    RESTORED.set(0);
    ROUTED.set(0);
    FELL_BACK.set(0);
  }
}
