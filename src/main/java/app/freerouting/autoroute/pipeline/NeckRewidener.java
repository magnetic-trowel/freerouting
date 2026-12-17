package app.freerouting.autoroute.pipeline;

import app.freerouting.board.facade.RoutingBoard;
import app.freerouting.board.model.structure.Component;
import app.freerouting.board.model.items.Item;
import app.freerouting.board.model.items.Pin;
import app.freerouting.board.model.items.Trace;
import app.freerouting.board.model.structure.FixedState;
import app.freerouting.board.trace.PolylineTrace;
import app.freerouting.board.model.structure.Unit;
import app.freerouting.datastructures.ShapeTree.TreeEntry;
import app.freerouting.geometry.planar.Direction;
import app.freerouting.geometry.planar.FloatPoint;
import app.freerouting.geometry.planar.IntPoint;
import app.freerouting.geometry.planar.Line;
import app.freerouting.geometry.planar.Point;
import app.freerouting.geometry.planar.Polyline;
import app.freerouting.geometry.planar.TileShape;
import app.freerouting.logger.FRLogger;
import app.freerouting.rules.Net;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * HaslamPCB: re-widens a connection the necked retry routed. A connection whose class-width search
 * failed is routed whole at the neck width; usually only the stretch next to a crowded pin needs
 * the neck. This walks each new neck-width trace of the net in short pieces, gives every piece the
 * widest of the candidate widths (class width first, then {@code steps - 1} widths between class
 * and neck) that clears every obstacle on its own, and re-inserts the trace split into runs of
 * equal width. The geometry stays the necked route's; only widths change, so connectivity is
 * unchanged and every widened run is checked against the board's clearance rules before insertion.
 * Pieces next to other nets' pins, traces or vias keep the neck.
 */
final class NeckRewidener {

  /** Sample piece length in micrometres. */
  static final double STEP_UM = 100.0;

  private final RoutingBoard board;
  private final int steps;
  private final boolean log;

  /**
   * Trace length re-widened to class width / to an intermediate width / left at the neck (board
   * units).
   */
  double classLength;

  double partialLength;
  double neckLength;

  /** Length left below class width, by the obstacle that blocked class width (board units). */
  final Map<String, Double> blockers = new LinkedHashMap<>();

  /** Segments (pairs of points) within keepNarrowRadius of which every piece keeps its width. */
  final List<FloatPoint[]> keepNarrow = new ArrayList<>();

  double keepNarrowRadius;

  NeckRewidener(RoutingBoard board, int steps, boolean log) {
    this.board = board;
    this.steps = Math.max(1, steps);
    this.log = log;
  }

  /**
   * Re-widens the traces of net {@code netNo} with an id above {@code maxIdBefore} that are
   * narrower than {@code classHalfWidth} on their layer. Returns the number of traces changed.
   */
  int rewiden(int netNo, int maxIdBefore, int[] classHalfWidth) {
    List<PolylineTrace> narrow = new ArrayList<>();
    for (Trace t : board.getTraces()) {
      if (t instanceof PolylineTrace pt
          && t.getId() > maxIdBefore
          && t.netCount() == 1
          && t.getNetNumber(0) == netNo
          && t.getLayer() < classHalfWidth.length
          && t.getHalfWidth() < classHalfWidth[t.getLayer()]
          && t.getFixedState().ordinal() < FixedState.USER_FIXED.ordinal()
          && !t.isDeletionForbidden()) {
        narrow.add(pt);
      }
    }
    int changed = 0;
    for (PolylineTrace t : narrow) {
      if (t.isOnTheBoard() && rewidenTrace(t, classHalfWidth[t.getLayer()])) {
        changed++;
      }
    }
    if (log && !narrow.isEmpty()) {
      Net net = board.rules.nets.get(netNo);
      StringBuilder sb = new StringBuilder("Neck rewiden net '");
      sb.append(net != null ? net.name : "#" + netNo)
          .append("': ")
          .append(changed)
          .append(" of ")
          .append(narrow.size())
          .append(" traces changed, class ")
          .append(mm(classLength))
          .append(" mm, partial ")
          .append(mm(partialLength))
          .append(" mm, neck ")
          .append(mm(neckLength))
          .append(" mm");
      if (!blockers.isEmpty()) {
        sb.append("; below class width beside:");
        blockers.entrySet().stream()
            .sorted((a, b) -> Double.compare(b.getValue(), a.getValue()))
            .limit(8)
            .forEach(
                e ->
                    sb.append(" [")
                        .append(e.getKey())
                        .append(' ')
                        .append(mm(e.getValue()))
                        .append(" mm]"));
      }
      FRLogger.info(sb.toString());
    }
    return changed;
  }

  private String mm(double boardUnits) {
    return String.format(
        java.util.Locale.ROOT,
        "%.2f",
        boardUnits / board.communication.physicalToBoard(1.0, Unit.MM));
  }

  /** One sample piece of a trace segment: segment line index, start and end fraction. */
  private record Piece(int line, double t0, double t1, FloatPoint a, FloatPoint b) {}

  private boolean rewidenTrace(PolylineTrace trace, int classHalf) {
    int neckHalf = trace.getHalfWidth();
    int layer = trace.getLayer();
    int[] nets = trace.netNumbers;
    int cc = trace.clearanceClassIndex();
    int[] widths = new int[steps];
    for (int k = 0; k < steps; k++) {
      widths[k] =
          neckHalf + (int) Math.round((classHalf - neckHalf) * (double) (steps - k) / steps);
    }
    Polyline p = trace.polyline();
    double step = Math.max(1.0, board.communication.physicalToBoard(STEP_UM, Unit.UM));

    List<Piece> pieces = new ArrayList<>();
    for (int i = 1; i <= p.lines.length - 2; i++) {
      FloatPoint a = p.cornerApprox(i - 1);
      FloatPoint b = p.cornerApprox(i);
      double len = a.distance(b);
      int k = Math.max(1, (int) Math.ceil(len / step));
      for (int j = 0; j < k; j++) {
        double t0 = (double) j / k;
        double t1 = (double) (j + 1) / k;
        pieces.add(new Piece(i, t0, t1, lerp(a, b, t0), lerp(a, b, t1)));
      }
    }
    if (pieces.isEmpty()) {
      return false;
    }
    int[] pieceWidth = new int[pieces.size()];
    boolean any = false;
    for (int n = 0; n < pieces.size(); n++) {
      Piece pc = pieces.get(n);
      pieceWidth[n] = neckHalf;
      IntPoint a = pc.a.round();
      IntPoint b = pc.b.round();
      if (a.equals(b) || nearKeepNarrow(pc.a, pc.b)) {
        continue;
      }
      Polyline probe = new Polyline(new Point[] {a, b});
      double len = pc.a.distance(pc.b);
      for (int k = 0; k < widths.length; k++) {
        // +1: the probe's rounded end points may lie up to one unit off the trace
        Item blocker = firstObstacle(probe, layer, widths[k] + 1, nets, cc);
        if (blocker == null) {
          pieceWidth[n] = widths[k];
          any = true;
          break;
        }
        if (k == 0 && log) {
          blockers.merge(describe(blocker), len, Double::sum);
        }
      }
    }
    if (!any) {
      neckLength += trace.getLength();
      return false;
    }

    // Runs of equal width; a boundary that falls on a corner moves into the wider run's segment
    // (narrower copper inside a checked wider piece is always clear).
    List<int[]> runs = new ArrayList<>(); // {firstPiece, lastPiece, halfWidth}
    for (int n = 0; n < pieces.size(); n++) {
      if (!runs.isEmpty() && runs.get(runs.size() - 1)[2] == pieceWidth[n]) {
        runs.get(runs.size() - 1)[1] = n;
      } else {
        runs.add(new int[] {n, n, pieceWidth[n]});
      }
    }
    // Split points between runs, as (line index, fraction).
    int bc = runs.size() - 1;
    int[] bLine = new int[bc];
    double[] bT = new double[bc];
    for (int r = 0; r < bc; r++) {
      Piece last = pieces.get(runs.get(r)[1]);
      Piece next = pieces.get(runs.get(r + 1)[0]);
      boolean leftWider = runs.get(r)[2] > runs.get(r + 1)[2];
      if (last.line == next.line) {
        bLine[r] = last.line;
        bT[r] = last.t1;
      } else if (leftWider) {
        // boundary at the corner: move it back into the wider (left) run's segment
        bLine[r] = last.line;
        bT[r] = last.t1 - 0.25 * (last.t1 - last.t0);
      } else {
        bLine[r] = next.line;
        bT[r] = next.t0 + 0.25 * (next.t1 - next.t0);
      }
    }

    // Split from the last boundary backwards: earlier line indices stay valid.
    Polyline[] parts = new Polyline[runs.size()];
    Polyline cur = p;
    for (int r = bc - 1; r >= 0; r--) {
      // fractions refer to the original segment (cur may already end inside it)
      FloatPoint a = p.cornerApprox(bLine[r] - 1);
      FloatPoint b = p.cornerApprox(bLine[r]);
      IntPoint at = lerp(a, b, bT[r]).round();
      Direction dir = cur.lines[bLine[r]].direction().turn45Degree(2);
      Polyline[] split = cur.split(bLine[r], new Line(at, dir));
      if (split == null) {
        neckLength += trace.getLength();
        return false;
      }
      parts[r + 1] = split[1];
      cur = split[0];
    }
    parts[0] = cur;

    int[] partWidth = new int[parts.length];
    boolean wider = false;
    for (int r = 0; r < parts.length; r++) {
      partWidth[r] = neckHalf;
      for (int w : widths) {
        if (w <= runs.get(r)[2] && firstObstacle(parts[r], layer, w, nets, cc) == null) {
          partWidth[r] = w;
          break;
        }
      }
      double len = parts[r].lengthApprox();
      if (partWidth[r] >= classHalf) {
        classLength += len;
      } else if (partWidth[r] > neckHalf) {
        partialLength += len;
      } else {
        neckLength += len;
      }
      wider |= partWidth[r] > neckHalf;
    }
    if (!wider) {
      return false;
    }
    FixedState fixed = trace.getFixedState();
    board.removeItem(trace);
    for (int r = 0; r < parts.length; r++) {
      board.insertTraceWithoutCleaning(parts[r], layer, partWidth[r], nets, cc, fixed);
    }
    return true;
  }

  private boolean nearKeepNarrow(FloatPoint a, FloatPoint b) {
    for (FloatPoint[] s : keepNarrow) {
      if (segmentDistance(a, b, s[0], s[1]) < keepNarrowRadius) {
        return true;
      }
    }
    return false;
  }

  /** Distance between segments ab and cd (they do not cross in the cases that matter here). */
  static double segmentDistance(FloatPoint a, FloatPoint b, FloatPoint c, FloatPoint d) {
    return Math.min(
        Math.min(pointSegment(a, c, d), pointSegment(b, c, d)),
        Math.min(pointSegment(c, a, b), pointSegment(d, a, b)));
  }

  private static double pointSegment(FloatPoint p, FloatPoint a, FloatPoint b) {
    double dx = b.x - a.x;
    double dy = b.y - a.y;
    double len2 = dx * dx + dy * dy;
    double t = len2 > 0 ? ((p.x - a.x) * dx + (p.y - a.y) * dy) / len2 : 0;
    t = Math.max(0, Math.min(1, t));
    return p.distance(new FloatPoint(a.x + t * dx, a.y + t * dy));
  }

  /**
   * Re-widens, once routing has ended, every unfixed trace narrower than its net class of the nets
   * the router necked, except within the keep-out radius of the airline of a connection still
   * open. Returns a one-line summary for the log.
   */
  static String sweep(RoutingBoard board, BatchAutorouter router) {
    NeckRewidener rw = new NeckRewidener(board, router.neckRewidenSteps, false);
    rw.keepNarrowRadius =
        board.communication.physicalToBoard(router.neckRewidenKeepoutUm, Unit.UM);
    app.freerouting.drc.DesignRulesChecker drc =
        new app.freerouting.drc.DesignRulesChecker(board, null);
    drc.calculateAllIncompletes();
    app.freerouting.drc.AirLine[] airlines = drc.getAllAirlines();
    int open = airlines == null ? 0 : airlines.length;
    if (airlines != null) {
      for (app.freerouting.drc.AirLine airline : airlines) {
        rw.keepNarrow.add(new FloatPoint[] {airline.fromCorner, airline.toCorner});
      }
    }
    int changed = 0;
    int seen = 0;
    // the nets with a trace at or above the neck width and below the class width (necked
    // retries and pin neck-downs; narrower ties and the like stay as they are)
    int neckHalf =
        app.freerouting.autoroute.maze.AutorouteControl.neckHalfWidth(board, router.settings);
    java.util.SortedSet<Integer> nets = new java.util.TreeSet<>();
    for (Trace t : board.getTraces()) {
      if (t.netCount() == 1
          && board.rules.nets.get(t.getNetNumber(0)) != null
          && t.getHalfWidth() >= neckHalf
          && t.getHalfWidth() < board.rules.getTraceHalfWidth(t.getNetNumber(0), t.getLayer())) {
        nets.add(t.getNetNumber(0));
      }
    }
    for (int net : nets) {
      Net n = board.rules.nets.get(net);
      if (n == null || n.getNetClass() == null) {
        continue;
      }
      int[] classHalfWidth = new int[board.getLayerCount()];
      for (int i = 0; i < classHalfWidth.length; i++) {
        classHalfWidth[i] = board.rules.getTraceHalfWidth(net, i);
      }
      List<PolylineTrace> narrow = new ArrayList<>();
      for (Trace t : board.getTraces()) {
        if (t instanceof PolylineTrace pt
            && t.netCount() == 1
            && t.getNetNumber(0) == net
            && t.getLayer() < classHalfWidth.length
            && t.getHalfWidth() >= neckHalf
            && t.getHalfWidth() < classHalfWidth[t.getLayer()]
            && t.getFixedState().ordinal() < FixedState.USER_FIXED.ordinal()
            && !t.isDeletionForbidden()) {
          narrow.add(pt);
        }
      }
      for (PolylineTrace t : narrow) {
        seen++;
        if (t.isOnTheBoard() && rw.rewidenTrace(t, classHalfWidth[t.getLayer()])) {
          changed++;
        }
      }
    }
    return "Neck rewiden at end: "
        + changed
        + " of "
        + seen
        + " narrow traces of "
        + nets.size()
        + " nets re-widened ("
        + rw.mm(rw.classLength)
        + " mm at class width, "
        + rw.mm(rw.partialLength)
        + " mm between, "
        + rw.mm(rw.neckLength)
        + " mm kept), "
        + open
        + " open connection(s) kept narrow around.";
  }

  private static FloatPoint lerp(FloatPoint a, FloatPoint b, double t) {
    return new FloatPoint(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t);
  }

  /**
   * The first item a trace on polyline at halfWidth would violate clearance to, or null. The same
   * test as {@code BasicBoard.checkPolylineTrace}: same-net pins other than those at the end
   * corners count as obstacles. Returns the trace itself as a marker when a shape leaves the board.
   */
  private Item firstObstacle(Polyline polyline, int layer, int halfWidth, int[] nets, int cc) {
    PolylineTrace tmp =
        new PolylineTrace(polyline, layer, halfWidth, nets, cc, 0, 0, FixedState.UNFIXED, board);
    Set<Pin> contactPins = tmp.touchingPinsAtEndCorners();
    for (int i = 0; i < tmp.tileShapeCount(); i++) {
      TileShape shape = tmp.getTileShape(i);
      if (!shape.isContainedIn(board.boundingBox)) {
        return tmp;
      }
      Collection<TreeEntry> entries = new LinkedList<>();
      board.searchTreeManager
          .getDefaultTree()
          .overlappingTreeEntriesWithClearance(shape, layer, new int[0], cc, entries);
      for (TreeEntry e : entries) {
        if (!(e.object instanceof Item item)) {
          continue;
        }
        if (contactPins.contains(item)) {
          continue;
        }
        if (item instanceof Pin) {
          return item;
        }
        boolean obstacle = true;
        for (int net : nets) {
          if (!item.isTraceObstacle(net)) {
            obstacle = false;
          }
        }
        if (obstacle && item instanceof PolylineTrace) {
          // foreign traces at tie pins are ignored inside the pin shape
          TileShape inter = null;
          for (Pin pin : contactPins) {
            if (pin.netCount() <= 1 || !pin.sharesNet(item)) {
              continue;
            }
            if (inter == null) {
              inter = shape.intersection(item.getTileShape(e.shapeIndexInObject));
            }
            if (pin.getTileShapeOnLayer(layer).containsApprox(inter)) {
              obstacle = false;
              break;
            }
          }
        }
        if (obstacle) {
          return item;
        }
      }
    }
    return null;
  }

  private String describe(Item item) {
    String net = "";
    if (item.netCount() > 0) {
      Net n = board.rules.nets.get(item.getNetNumber(0));
      net = n != null ? " " + n.name : "";
    }
    if (item instanceof Pin pin) {
      Component c = board.components.get(pin.getComponentId());
      return "pin " + (c != null ? c.name : "?") + "." + pin.name() + net;
    }
    if (item instanceof Trace) {
      return "trace" + net;
    }
    String kind = item.getClass().getSimpleName();
    if (item.getComponentId() > 0) {
      Component c = board.components.get(item.getComponentId());
      if (c != null) {
        kind += " " + c.name;
      }
    }
    return kind + net;
  }
}
