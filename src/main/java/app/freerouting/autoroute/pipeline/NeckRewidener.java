package app.freerouting.autoroute.pipeline;

import app.freerouting.board.facade.RoutingBoard;
import app.freerouting.board.model.items.ConductionArea;
import app.freerouting.board.model.items.Item;
import app.freerouting.board.model.items.Pin;
import app.freerouting.board.model.items.Trace;
import app.freerouting.board.model.items.Via;
import app.freerouting.board.model.structure.FixedState;
import app.freerouting.board.trace.PolylineTrace;
import app.freerouting.geometry.planar.FloatPoint;
import app.freerouting.geometry.planar.IntPoint;
import app.freerouting.geometry.planar.Line;
import app.freerouting.geometry.planar.Polyline;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * {@code router.autorouter.neck_rewiden}: widens the traces of a connection that routed only at a
 * neck width back to the class width wherever that width fits, right after the connection is
 * inserted, so that the connections routed after it lay themselves around the wide copper.
 *
 * <p>Each narrow trace of the connection is cut into its segments, and a segment that does not fit
 * at the class width as a whole is cut once more where the wide part ends: its longest wide start
 * and its longest wide end are found by bisection. A part that does not fit at the class width is
 * tried at 3/4 and then 1/2 of it; what fits at none of them keeps the neck width. Parts of equal
 * width are joined to one trace again. Every wide part is checked with {@link
 * RoutingBoard#checkPolylineTrace} before it is inserted, the new traces are checked with the
 * board's clearance check after, and a trace whose replacement has a clearance violation or does
 * not connect what the trace connected is put back as it was. Arcs and vias are not touched: a via
 * of the connection keeps its padstack, and only polyline traces of the connection's single net are
 * widened.
 */
public final class NeckRewidener {

  /** Fractions of the class half width tried, widest first, before the neck stays. */
  private static final double[] WIDTH_FRACTIONS = {1.0, 0.75, 0.5};

  /**
   * Fractions tried when a trace narrowed to make room gives back what it can (widenTrace): in
   * eighths, so a trace keeps nearly all the width its neighbours leave it.
   */
  private static final double[] FINE_FRACTIONS = {1.0, 0.875, 0.75, 0.625, 0.5, 0.375, 0.25};

  private final double[] fractions;

  /** Bisection steps when looking for the end of the wide part of a segment. */
  private static final int BISECTION_STEPS = 16;

  /**
   * What one call widened: the narrow traces looked at, those widened at least in part, and the
   * length (board units) now wider than the neck and now at the full class width.
   */
  record Result(int traces, int widened, double widenedLength, double classWidthLength) {}

  private final RoutingBoard board;
  private final int netNo;

  private NeckRewidener(RoutingBoard board, int netNo) {
    this(board, netNo, WIDTH_FRACTIONS);
  }

  private NeckRewidener(RoutingBoard board, int netNo, double[] fractions) {
    this.board = board;
    this.netNo = netNo;
    this.fractions = fractions;
  }

  /**
   * Widens the traces of net {@code netNo} with an id above {@code maxItemIdBefore} that are
   * narrower than {@code classHalfWidth} on their layer.
   *
   * @return what was widened
   */
  static Result rewiden(RoutingBoard board, int netNo, int[] classHalfWidth, int maxItemIdBefore) {
    return new NeckRewidener(board, netNo).run(classHalfWidth, maxItemIdBefore);
  }

  /**
   * HaslamPCB narrow_before_ripup ({@link app.freerouting.autoroute.maze.RipupNarrower}): widens one
   * trace narrowed to make room for another connection back toward {@code targetHalfWidth}, as far
   * as fits, piece by piece (each piece checked; the trace is restored when anything is wrong).
   * Returns whether it changed.
   */
  public static boolean widenTrace(RoutingBoard board, PolylineTrace trace, int targetHalfWidth) {
    if (trace.netCount() != 1 || trace.getHalfWidth() >= targetHalfWidth) {
      return false;
    }
    NeckRewidener rewidener = new NeckRewidener(board, trace.getNetNumber(0), FINE_FRACTIONS);
    if (rewidener.rewidenTrace(trace, targetHalfWidth).isEmpty()) {
      return false;
    }
    board.combineTraces(rewidener.netNo);
    board.normalizeTraces(rewidener.netNo);
    return true;
  }

  private Result run(int[] classHalfWidth, int maxItemIdBefore) {
    List<PolylineTrace> narrow = new ArrayList<>();
    for (Trace trace : board.getTraces()) {
      if (trace instanceof PolylineTrace polylineTrace
          && trace.getId() > maxItemIdBefore
          && trace.isOnTheBoard()
          && trace.netCount() == 1
          && trace.containsNet(netNo)
          && trace.getLayer() < classHalfWidth.length
          && trace.getHalfWidth() < classHalfWidth[trace.getLayer()]
          && !trace.isUserFixed()
          && !trace.isDeletionForbidden()) {
        narrow.add(polylineTrace);
      }
    }
    narrow.sort(Comparator.comparingInt(Item::getId));
    int widened = 0;
    double widenedLength = 0;
    double classWidthLength = 0;
    for (PolylineTrace trace : narrow) {
      int layerClassHalfWidth = classHalfWidth[trace.getLayer()];
      List<PolylineTrace> pieces = rewidenTrace(trace, layerClassHalfWidth);
      if (pieces.isEmpty()) {
        continue;
      }
      widened++;
      for (PolylineTrace piece : pieces) {
        if (piece.getHalfWidth() > trace.getHalfWidth()) {
          widenedLength += piece.getLength();
        }
        if (piece.getHalfWidth() >= layerClassHalfWidth) {
          classWidthLength += piece.getLength();
        }
      }
    }
    if (widened > 0) {
      board.combineTraces(netNo);
      board.normalizeTraces(netNo);
    }
    return new Result(narrow.size(), widened, widenedLength, classWidthLength);
  }

  /** One segment of a trace: the line it lies on, the lines that end it, and its half width. */
  private record Span(Line start, Line middle, Line end, int halfWidth) {

    Span withHalfWidth(int newHalfWidth) {
      return new Span(start, middle, end, newHalfWidth);
    }

    Polyline polyline() {
      return new Polyline(new Line[] {start, middle, end});
    }

    FloatPoint from() {
      return start.intersectionApprox(middle);
    }

    FloatPoint to() {
      return middle.intersectionApprox(end);
    }

    double length() {
      return from().distance(to());
    }
  }

  /**
   * Replaces {@code trace} by pieces as wide as fits. Returns the pieces, or an empty list if the
   * trace is unchanged.
   */
  private List<PolylineTrace> rewidenTrace(PolylineTrace trace, int classHalfWidth) {
    if (!trace.clearanceViolations().isEmpty()) {
      // A trace that already violates clearance is left alone: its pieces would inherit the
      // violation and could not be told apart from new ones.
      return List.of();
    }
    int neckHalfWidth = trace.getHalfWidth();
    Line[] lines = trace.polyline().lines;
    if (lines.length < 3) {
      return List.of();
    }
    List<Span> spans = new ArrayList<>();
    for (int i = 0; i + 2 < lines.length; i++) {
      spans.add(new Span(lines[i], lines[i + 1], lines[i + 2], neckHalfWidth));
    }
    LinkedHashSet<Integer> candidates = new LinkedHashSet<>();
    for (double fraction : fractions) {
      int halfWidth = (int) Math.round(fraction * classHalfWidth);
      if (halfWidth > neckHalfWidth) {
        candidates.add(halfWidth);
      }
    }
    for (int candidate : candidates) {
      spans = widenSpans(trace, spans, candidate);
    }
    if (spans.stream().allMatch(span -> span.halfWidth() == neckHalfWidth)) {
      return List.of();
    }
    List<Piece> pieces = pieces(trace, spans, neckHalfWidth);
    if (pieces == null) {
      return List.of();
    }
    return replace(trace, pieces);
  }

  /** Sets the spans narrower than {@code halfWidth} to it where they fit, in part or whole. */
  private List<Span> widenSpans(PolylineTrace trace, List<Span> spans, int halfWidth) {
    List<Span> result = new ArrayList<>();
    for (Span span : spans) {
      if (span.halfWidth() >= halfWidth) {
        result.add(span);
        continue;
      }
      if (fits(trace, span, halfWidth)) {
        result.add(span.withHalfWidth(halfWidth));
        continue;
      }
      // A wide part shorter than its own width is not worth a junction.
      double minPartLength = 2.0 * halfWidth;
      if (span.length() < 2 * minPartLength) {
        result.add(span);
        continue;
      }
      Span rest = span;
      Span head = null;
      Line headCut = longestWidePart(trace, rest, halfWidth, minPartLength, true);
      if (headCut != null) {
        head = new Span(rest.start(), rest.middle(), headCut, halfWidth);
        rest = new Span(headCut, rest.middle(), rest.end(), rest.halfWidth());
      }
      Span tail = null;
      if (rest.length() >= 2 * minPartLength) {
        Line tailCut = longestWidePart(trace, rest, halfWidth, minPartLength, false);
        if (tailCut != null) {
          tail = new Span(tailCut, rest.middle(), rest.end(), halfWidth);
          rest = new Span(rest.start(), rest.middle(), tailCut, rest.halfWidth());
        }
      }
      if (head != null) {
        result.add(head);
      }
      result.add(rest);
      if (tail != null) {
        result.add(tail);
      }
    }
    return result;
  }

  /**
   * The line that ends the longest part of {@code span} at its start ({@code atStart}) or at its
   * end that fits at {@code halfWidth}, at least {@code minPartLength} long and leaving at least
   * that much of the span; null if there is none.
   */
  private Line longestWidePart(
      PolylineTrace trace, Span span, int halfWidth, double minPartLength, boolean atStart) {
    FloatPoint from = span.from();
    FloatPoint to = span.to();
    double length = from.distance(to);
    if (length <= 0) {
      return null;
    }
    double minT = minPartLength / length;
    double maxT = 1 - minPartLength / length;
    if (minT >= maxT) {
      return null;
    }
    // t is the length of the wide part as a fraction of the span.
    Line best = null;
    double lo = minT;
    double hi = maxT;
    Line cut = cutLine(span, atStart ? lo : 1 - lo);
    if (cut == null || !fits(trace, part(span, cut, halfWidth, atStart), halfWidth)) {
      return null;
    }
    best = cut;
    Line atMax = cutLine(span, atStart ? hi : 1 - hi);
    if (atMax != null && fits(trace, part(span, atMax, halfWidth, atStart), halfWidth)) {
      return atMax;
    }
    for (int i = 0; i < BISECTION_STEPS && (hi - lo) * length > 1; i++) {
      double mid = 0.5 * (lo + hi);
      Line midCut = cutLine(span, atStart ? mid : 1 - mid);
      if (midCut != null && fits(trace, part(span, midCut, halfWidth, atStart), halfWidth)) {
        lo = mid;
        best = midCut;
      } else {
        hi = mid;
      }
    }
    return best;
  }

  private static Span part(Span span, Line cut, int halfWidth, boolean atStart) {
    return atStart
        ? new Span(span.start(), span.middle(), cut, halfWidth)
        : new Span(cut, span.middle(), span.end(), halfWidth);
  }

  /**
   * A line across {@code span} at {@code t} (0 its start, 1 its end), perpendicular to it; null if
   * its crossing with the span is not strictly inside the span.
   */
  private static Line cutLine(Span span, double t) {
    FloatPoint from = span.from();
    FloatPoint to = span.to();
    IntPoint at =
        new IntPoint(
            (int) Math.round(from.x + t * (to.x - from.x)),
            (int) Math.round(from.y + t * (to.y - from.y)));
    Line cut = new Line(at, span.middle().direction().turn45Degree(2));
    FloatPoint crossing = span.middle().intersectionApprox(cut);
    double length = from.distance(to);
    double along =
        ((crossing.x - from.x) * (to.x - from.x) + (crossing.y - from.y) * (to.y - from.y))
            / length;
    if (!(along > 1 && along < length - 1)) {
      return null;
    }
    return cut;
  }

  /** Whether {@code span} at {@code halfWidth} can be inserted without clearance violation. */
  private boolean fits(PolylineTrace trace, Span span, int halfWidth) {
    Polyline polyline = span.polyline();
    if (polyline.lines.length != 3) {
      return false;
    }
    return board.checkPolylineTrace(
        polyline, trace.getLayer(), halfWidth, trace.netNumbers, trace.clearanceClassIndex());
  }

  /** A trace to insert: its polyline and its half width. */
  private record Piece(Polyline polyline, int halfWidth) {}

  /**
   * Joins runs of spans of equal width to one piece each. A wide run whose joined trace does not
   * pass the check is inserted span by span (each span was checked on its own). Returns null if a
   * piece cannot be built.
   */
  private List<Piece> pieces(PolylineTrace trace, List<Span> spans, int neckHalfWidth) {
    List<Piece> result = new ArrayList<>();
    int i = 0;
    while (i < spans.size()) {
      int j = i;
      while (j + 1 < spans.size() && spans.get(j + 1).halfWidth() == spans.get(i).halfWidth()) {
        j++;
      }
      List<Span> run = spans.subList(i, j + 1);
      int halfWidth = spans.get(i).halfWidth();
      Polyline joined = join(run);
      boolean joinedOk =
          joined != null
              && joined.lines.length >= 3
              && joined.firstCorner().equals(run.get(0).polyline().firstCorner())
              && joined.lastCorner().equals(run.get(run.size() - 1).polyline().lastCorner());
      if (joinedOk
          && halfWidth > neckHalfWidth
          && !board.checkPolylineTrace(
              joined, trace.getLayer(), halfWidth, trace.netNumbers, trace.clearanceClassIndex())) {
        joinedOk = false;
      }
      if (joinedOk) {
        result.add(new Piece(joined, halfWidth));
      } else {
        for (Span span : run) {
          Polyline single = span.polyline();
          if (single.lines.length != 3) {
            return null;
          }
          result.add(new Piece(single, halfWidth));
        }
      }
      i = j + 1;
    }
    return result;
  }

  private static Polyline join(List<Span> run) {
    List<Line> lines = new ArrayList<>();
    lines.add(run.get(0).start());
    lines.add(run.get(0).middle());
    for (int k = 1; k < run.size(); k++) {
      if (run.get(k).middle() != run.get(k - 1).middle()) {
        lines.add(run.get(k).middle());
      }
    }
    lines.add(run.get(run.size() - 1).end());
    return new Polyline(lines.toArray(new Line[0]));
  }

  /**
   * Replaces {@code trace} by {@code pieces}. Keeps them only if none of them violates clearance
   * and they connect everything the trace connected; otherwise puts the trace back. Returns the
   * inserted traces, or an empty list if the trace was put back.
   */
  private List<PolylineTrace> replace(PolylineTrace trace, List<Piece> pieces) {
    Set<Item> anchors = anchors(trace.getConnectedSet(netNo));
    Polyline original = trace.polyline();
    int layer = trace.getLayer();
    int[] nets = trace.netNumbers.clone();
    int clearanceClass = trace.clearanceClassIndex();
    FixedState fixedState = trace.getFixedState();
    int neckHalfWidth = trace.getHalfWidth();

    board.removeItem(trace);
    List<PolylineTrace> inserted = new ArrayList<>();
    boolean ok = true;
    for (Piece piece : pieces) {
      PolylineTrace newTrace =
          board.insertTraceWithoutCleaning(
              piece.polyline(), layer, piece.halfWidth(), nets, clearanceClass, fixedState);
      if (newTrace == null) {
        ok = false;
        break;
      }
      inserted.add(newTrace);
    }
    if (ok) {
      for (PolylineTrace newTrace : inserted) {
        if (!newTrace.clearanceViolations().isEmpty()) {
          ok = false;
          break;
        }
      }
    }
    if (ok) {
      Set<Item> connected = inserted.get(0).getConnectedSet(netNo);
      ok = connected.containsAll(inserted) && anchors(connected).containsAll(anchors);
    }
    if (ok) {
      return inserted;
    }
    for (PolylineTrace newTrace : inserted) {
      board.removeItem(newTrace);
    }
    board.insertTraceWithoutCleaning(
        original, layer, neckHalfWidth, nets, clearanceClass, fixedState);
    return List.of();
  }

  /** The pins, vias and conduction areas of a connected set. */
  private static Set<Item> anchors(Set<Item> connected) {
    Set<Item> result = new HashSet<>();
    for (Item item : connected) {
      if (item instanceof Pin || item instanceof Via || item instanceof ConductionArea) {
        result.add(item);
      }
    }
    return result;
  }
}
