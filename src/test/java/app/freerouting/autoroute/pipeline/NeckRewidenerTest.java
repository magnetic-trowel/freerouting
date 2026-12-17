package app.freerouting.autoroute.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.freerouting.autoroute.AutorouteAttemptResult;
import app.freerouting.autoroute.AutorouteAttemptState;
import app.freerouting.board.facade.RoutingBoard;
import app.freerouting.board.model.items.Item;
import app.freerouting.board.model.items.Pin;
import app.freerouting.board.model.items.Trace;
import app.freerouting.board.model.structure.FixedState;
import app.freerouting.core.StoppableThread;
import app.freerouting.drc.DesignRulesChecker;
import app.freerouting.geometry.planar.FloatPoint;
import app.freerouting.geometry.planar.Point;
import app.freerouting.geometry.planar.Polyline;
import app.freerouting.io.BoardReadResult;
import app.freerouting.io.specctra.DsnReader;
import app.freerouting.settings.RouterSettings;
import app.freerouting.settings.SettingsMerger;
import app.freerouting.settings.sources.DefaultSettings;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * HaslamPCB: NeckRewidener keeps the neck only where the class width does not clear. Net X runs
 * from A to B; net N's pins D and E sit 0.74 mm above and below X's line 1.5 mm before B, a gap
 * where the neck (half width 75) fits and the class width (200) does not (pin radius 400,
 * clearance 200: half widths up to 140 clear).
 */
class NeckRewidenerTest {

  private static final String DSN =
      """
      (pcb rewiden (resolution um 1)
        (structure (layer top (type signal))
          (boundary (rect pcb 0 0 20000 10000))
          (via V) (rule (width 400) (clearance 200)))
        (placement (component C (place A 3000 3000 front 0) (place B 17000 3000 front 0)
          (place D 15500 3740 front 0) (place E 15500 2260 front 0)))
        (library (image C (pin S 1 0 0)) (padstack S (shape (circle top 800)))
          (padstack V (shape (circle top 600)) (attach off)))
        (network (net X (pins A-1 B-1)) (net N (pins D-1 E-1))))
      """;

  private static RoutingBoard board() {
    BoardReadResult result =
        DsnReader.readBoard(
            new ByteArrayInputStream(DSN.getBytes(StandardCharsets.UTF_8)), null, null, "rw");
    assertInstanceOf(BoardReadResult.Success.class, result);
    return (RoutingBoard) ((BoardReadResult.Success) result).board();
  }

  private static int net(RoutingBoard board, String name) {
    return board.rules.nets.get(name).iterator().next().netNumber;
  }

  private static Pin pin(RoutingBoard board, String component) {
    return board.getPins().stream()
        .filter(p -> component.equals(board.components.get(p.getComponentId()).name))
        .findFirst()
        .orElseThrow();
  }

  private static RoutingBoard necked() {
    RoutingBoard board = board();
    int x = net(board, "X");
    board.insertTraceWithoutCleaning(
        new Polyline(new Point[] {pin(board, "A").getCenter(), pin(board, "B").getCenter()}),
        0,
        75,
        new int[] {x},
        1,
        FixedState.UNFIXED);
    assertEquals(0, incomplete(board, x));
    return board;
  }

  private static List<Trace> traces(RoutingBoard board, int net) {
    return board.getTraces().stream().filter(t -> t.containsNet(net)).toList();
  }

  @Test
  void classWidthEverywhereButTheGap() {
    RoutingBoard board = necked();
    int x = net(board, "X");
    NeckRewidener rw = new NeckRewidener(board, 1, true);
    assertEquals(1, rw.rewiden(x, 0, new int[] {200}));

    assertEquals(0, incomplete(board, x));
    assertTrue(new DesignRulesChecker(board, null).getAllClearanceViolations().isEmpty());
    double wide = 0;
    double narrow = 0;
    for (Trace t : traces(board, x)) {
      assertTrue(t.getHalfWidth() == 200 || t.getHalfWidth() == 75, "width " + t.getHalfWidth());
      if (t.getHalfWidth() == 200) {
        wide += t.getLength();
      } else {
        narrow += t.getLength();
        // every neck piece is at the gap between D and E, or at B (pins block wide copper)
        FloatPoint mid = t.firstCorner().toFloat().middlePoint(t.lastCorner().toFloat());
        assertTrue(mid.x > 14000, "neck at x=" + mid.x);
      }
    }
    assertTrue(wide > 11000, "wide " + wide);
    assertTrue(narrow < 3200, "narrow " + narrow);
    assertTrue(
        rw.blockers.keySet().stream()
            .anyMatch(k -> k.startsWith("pin D.1 N") || k.startsWith("pin E.1 N")),
        rw.blockers.toString());
  }

  @Test
  void widthStepsFillTheGapWithTheWidestThatClears() {
    RoutingBoard board = necked();
    int x = net(board, "X");
    assertEquals(1, new NeckRewidener(board, 3, false).rewiden(x, 0, new int[] {200}));

    assertEquals(0, incomplete(board, x));
    assertTrue(new DesignRulesChecker(board, null).getAllClearanceViolations().isEmpty());
    // 3 steps: 200, 158, 117; the gap takes 117 (<= 140)
    assertTrue(
        traces(board, x).stream().anyMatch(t -> t.getHalfWidth() == 117),
        () ->
            traces(board, x).stream()
                .map(t -> t.getHalfWidth() + "@" + t.firstCorner() + "-" + t.lastCorner())
                .toList()
                .toString());
    assertFalse(
        traces(board, x).stream()
            .anyMatch(
                t ->
                    t.getHalfWidth() == 158
                        && t.firstCorner().toFloat().x > 15000
                        && t.lastCorner().toFloat().x < 16000));
  }

  @Test
  void leavesOlderTracesAlone() {
    RoutingBoard board = necked();
    int x = net(board, "X");
    int maxId = board.communication.idGenerator.maxGeneratedId();
    assertEquals(0, new NeckRewidener(board, 1, false).rewiden(x, maxId, new int[] {200}));
    assertTrue(traces(board, x).stream().allMatch(t -> t.getHalfWidth() == 75));
  }

  /** Routes X once at the neck from the start (start_necked), with the given HaslamPCB options. */
  private static BatchAutorouter routeNecked(RoutingBoard board, int rewiden, double corridorUm) {
    int x = net(board, "X");
    RouterSettings settings = new SettingsMerger(new DefaultSettings()).merge();
    settings.neckWidthUm = 150.0;
    settings.setLayerCount(board.getLayerCount());
    settings.applyBoardSpecificOptimizations(board);
    settings.autorouter.neckRewiden = rewiden;
    settings.autorouter.neckCorridorUm = corridorUm;
    BatchAutorouter router =
        new BatchAutorouter(
            new StoppableThread() {
              @Override
              protected void threadAction() {}
            },
            board,
            settings,
            true,
            true,
            settings.getStartRipupCosts(),
            500);
    router.getNeckedRouteNets().add(x);
    AutorouteAttemptResult result =
        new AutorouteConnectionRouter(router)
            .route(pin(board, "A"), x, new TreeSet<Item>(), new HashMap<>(), 1);
    assertEquals(AutorouteAttemptState.ROUTED, result.state);
    assertEquals(0, incomplete(board, x));
    assertTrue(new DesignRulesChecker(board, null).getAllClearanceViolations().isEmpty());
    return router;
  }

  private static double wideShare(RoutingBoard board) {
    int x = net(board, "X");
    double wide =
        traces(board, x).stream()
            .filter(t -> t.getHalfWidth() == 200)
            .mapToDouble(Trace::getLength)
            .sum();
    return wide / traces(board, x).stream().mapToDouble(Trace::getLength).sum();
  }

  /** Whether a trace of X passes between D and E (crosses x = 15500 between their pads). */
  private static boolean throughGap(RoutingBoard board) {
    int x = net(board, "X");
    for (Trace t : traces(board, x)) {
      FloatPoint[] c = ((app.freerouting.board.trace.PolylineTrace) t).polyline().cornerApproxArr();
      for (int i = 0; i + 1 < c.length; i++) {
        if ((c[i].x - 15500) * (c[i + 1].x - 15500) <= 0 && c[i].x != c[i + 1].x) {
          double y = c[i].y + (c[i + 1].y - c[i].y) * (15500 - c[i].x) / (c[i + 1].x - c[i].x);
          if (y > 2660 && y < 3340) {
            return true;
          }
        }
      }
    }
    return false;
  }

  @Test
  void startNeckedConnectionIsRewidened() {
    RoutingBoard board = board();
    BatchAutorouter router = routeNecked(board, 1, 0);
    assertEquals(1, router.neckRewidenSeen);
    assertEquals(1, router.neckRewidenChanged);
    assertTrue(wideShare(board) > 0.5, "wide share " + wideShare(board));
  }

  @Test
  void corridorAvoidsTheGapBeyondItsRadius() {
    // the gap is 1.5 mm from B: a 1 mm corridor-free radius makes the route go around D or E
    RoutingBoard board = board();
    BatchAutorouter router = routeNecked(board, 1, 1000);
    assertEquals(1, router.neckCorridorRouted);
    assertFalse(throughGap(board));
    assertTrue(wideShare(board) > 0.5, "wide share " + wideShare(board));
  }

  @Test
  void corridorMayUseTheGapWithinItsRadius() {
    // a 2.5 mm radius covers the gap: the necked route may pass it as without the corridor
    RoutingBoard board = board();
    BatchAutorouter router = routeNecked(board, 0, 2500);
    assertEquals(1, router.neckCorridorRouted);
    assertTrue(throughGap(board));
  }

  @Test
  void endSweepKeepsTheNeckAroundOpenConnections() {
    // D-E (net N) is open: its airline crosses X at x = 15500; 1 mm around it X keeps the neck
    RoutingBoard board = necked();
    int x = net(board, "X");
    assertEquals(1, incomplete(board, net(board, "N")));
    RouterSettings settings = new SettingsMerger(new DefaultSettings()).merge();
    settings.neckWidthUm = 150.0;
    settings.setLayerCount(board.getLayerCount());
    settings.applyBoardSpecificOptimizations(board);
    settings.autorouter.neckRewiden = 1;
    settings.autorouter.neckRewidenEnd = true;
    settings.autorouter.neckRewidenKeepoutUm = 1000.0;
    BatchAutorouter router =
        new BatchAutorouter(
            new StoppableThread() {
              @Override
              protected void threadAction() {}
            },
            board,
            settings,
            true,
            true,
            settings.getStartRipupCosts(),
            500);
    String summary = NeckRewidener.sweep(board, router);
    assertTrue(summary.contains("1 open connection"), summary);

    assertEquals(0, incomplete(board, x));
    assertTrue(new DesignRulesChecker(board, null).getAllClearanceViolations().isEmpty());
    for (Trace t : traces(board, x)) {
      double x0 = Math.min(t.firstCorner().toFloat().x, t.lastCorner().toFloat().x);
      double x1 = Math.max(t.firstCorner().toFloat().x, t.lastCorner().toFloat().x);
      if (t.getHalfWidth() == 200) {
        assertTrue(x1 <= 14500 + 100 || x0 >= 16500 - 100, "wide at " + x0 + "-" + x1);
      } else {
        assertEquals(75, t.getHalfWidth());
      }
    }
    assertTrue(wideShare(board) > 0.6, "wide share " + wideShare(board));
  }

  private static int incomplete(RoutingBoard board, int net) {
    DesignRulesChecker drc = new DesignRulesChecker(board, null);
    drc.calculateAllIncompletes();
    return drc.getIncompleteCount(net);
  }
}
