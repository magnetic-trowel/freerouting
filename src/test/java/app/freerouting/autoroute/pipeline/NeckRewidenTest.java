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
import app.freerouting.core.StoppableThread;
import app.freerouting.drc.DesignRulesChecker;
import app.freerouting.io.BoardReadResult;
import app.freerouting.io.specctra.DsnReader;
import app.freerouting.settings.RouterSettings;
import app.freerouting.settings.SettingsMerger;
import app.freerouting.settings.sources.DefaultSettings;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.SortedSet;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * Tests of router.autorouter.neck_rewiden and neck_steps on one connection. Net X (class width 1000
 * um) runs from a 400 um pad A at the closed end of a 4.2 mm channel to a large pad B 14 mm away.
 * The channel is 1000 um wide between no-net copper, so with 200 um clearance a trace of at most
 * 600 um fits in it: the class-width connection cannot be inserted, and the necked retry routes the
 * whole connection at the 300 um neck.
 */
class NeckRewidenTest {

  private static final String DSN =
      """
      (pcb neckrewiden (resolution um 1)
        (structure (layer top (type signal))
          (boundary (rect pcb 0 0 20000 10000))
          (via V) (rule (width 1000) (clearance 200)))
        (placement
          (component SMALL (place A 3000 5000 front 0))
          (component BIG (place B 17000 5000 front 0))
          (component OBST (place W 0 0 front 0)))
        (library
          (image SMALL (pin PA 1 0 0))
          (image BIG (pin PB 1 0 0))
          (image OBST (pin PW 1 2300 5000) (pin PF 2 4900 5700) (pin PF 3 4900 4300))
          (padstack PA (shape (rect top -200 -200 200 200)) (attach off))
          (padstack PB (shape (circle top 1200)) (attach off))
          (padstack PW (shape (rect top -200 -900 200 900)) (attach off))
          (padstack PF (shape (rect top -2100 -200 2100 200)) (attach off))
          (padstack V (shape (circle top 600)) (attach off)))
        (network (net X (pins A-1 B-1))))
      """;

  private static final int CLASS_HALF_WIDTH = 500;
  private static final int NECK_HALF_WIDTH = 150;

  private record Setup(RoutingBoard board, BatchAutorouter router, Pin a, int x) {}

  /**
   * {@code strictDrc} runs the necked retry on the board from before the failed class-width
   * attempt. Without it, on this board the class-width maze search finds a way that cannot be
   * inserted, and the necked retry after it then fails to insert too (the board is left as it was
   * before, yet the same retry routes once that attempt is undone); a net that necked before
   * ({@code start_necked}) skips that attempt and routes without strict DRC.
   */
  private static Setup prepare(boolean rewiden, String steps) {
    return prepare(rewiden, steps, true);
  }

  private static Setup prepare(boolean rewiden, String steps, boolean strictDrc) {
    return prepare(DSN, rewiden, steps, strictDrc);
  }

  private static Setup prepare(String dsn, boolean rewiden, String steps, boolean strictDrc) {
    BoardReadResult result =
        DsnReader.readBoard(
            new ByteArrayInputStream(dsn.getBytes(StandardCharsets.UTF_8)),
            null,
            null,
            "neckrewiden");
    assertInstanceOf(BoardReadResult.Success.class, result);
    RoutingBoard board = (RoutingBoard) ((BoardReadResult.Success) result).board();
    int x = board.rules.nets.get("X").iterator().next().netNumber;
    assertEquals(CLASS_HALF_WIDTH, board.rules.getTraceHalfWidth(x, 0));

    RouterSettings settings = new SettingsMerger(new DefaultSettings()).merge();
    settings.neckWidthUm = 2.0 * NECK_HALF_WIDTH;
    settings.setLayerCount(board.getLayerCount());
    settings.applyBoardSpecificOptimizations(board);
    settings.autorouter.neckRewiden = rewiden;
    settings.autorouter.neckSteps = steps;
    settings.strictDrc = strictDrc;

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
    Pin pinA =
        board.getPins().stream()
            .filter(p -> "A".equals(board.components.get(p.getComponentId()).name))
            .findFirst()
            .orElseThrow();
    return new Setup(board, router, pinA, x);
  }

  private static void route(Setup s) {
    SortedSet<Item> ripped = new TreeSet<>();
    AutorouteAttemptResult result =
        new AutorouteConnectionRouter(s.router()).route(s.a(), s.x(), ripped, new HashMap<>(), 1);
    assertEquals(AutorouteAttemptState.ROUTED, result.state, result.details);
    assertEquals(0, incomplete(s.board(), s.x()));
    assertTrue(
        new DesignRulesChecker(s.board(), null).getAllClearanceViolations().isEmpty(),
        "no clearance violations");
    assertTrue(s.router().getNeckedRouteNets().contains(s.x()), "the net is recorded as necked");
  }

  private static List<Trace> xTraces(Setup s) {
    return s.board().getTraces().stream().filter(t -> t.containsNet(s.x())).toList();
  }

  private static double lengthAt(Setup s, int halfWidth) {
    return xTraces(s).stream()
        .filter(t -> t.getHalfWidth() == halfWidth)
        .mapToDouble(Trace::getLength)
        .sum();
  }

  private static double totalLength(Setup s) {
    return xTraces(s).stream().mapToDouble(Trace::getLength).sum();
  }

  @Test
  void withoutRewidenTheWholeConnectionStaysAtTheNeck() {
    Setup s = prepare(false, "");
    route(s);
    assertFalse(xTraces(s).isEmpty());
    for (Trace t : xTraces(s)) {
      assertEquals(NECK_HALF_WIDTH, t.getHalfWidth());
    }
    assertEquals(0, s.router().getNeckRewidenTraces());
  }

  @Test
  void rewidenSetsMostOfTheLengthBackToClassWidth() {
    Setup s = prepare(true, "");
    route(s);
    double total = totalLength(s);
    double wide = lengthAt(s, CLASS_HALF_WIDTH);
    assertTrue(
        wide / total > 0.6, "class-width share of the routed length: " + wide + " / " + total);
    // The channel admits at most a 600 um trace: the connection stays narrower than the class
    // there.
    assertTrue(
        xTraces(s).stream().anyMatch(t -> t.getHalfWidth() < CLASS_HALF_WIDTH),
        "the trace stays narrow in the channel");
    for (Trace t : xTraces(s)) {
      assertTrue(t.getHalfWidth() >= NECK_HALF_WIDTH && t.getHalfWidth() <= CLASS_HALF_WIDTH);
    }
    assertTrue(s.router().getNeckRewidenWidened() > 0);
    assertTrue(s.router().getNeckRewidenLengthUm() > 0.6 * total);
  }

  @Test
  void rewidenKeepsABentConnectionConnectedAndClean() {
    // B moved up and to the side: the connection leaves the channel and turns towards B.
    Setup s = prepare(DSN.replace("place B 17000 5000", "place B 15000 8500"), true, "", true);
    route(s);
    double share = lengthAt(s, CLASS_HALF_WIDTH) / totalLength(s);
    assertTrue(share > 0.5, "class-width share of the routed length: " + share);
  }

  @Test
  void rewidenAlsoWidensAPlannedNeckRoute() {
    Setup s = prepare(true, "", false);
    s.router().getNeckedRouteNets().add(s.x());
    route(s);
    assertEquals(1, s.router().getStartNeckedRouted());
    assertTrue(lengthAt(s, CLASS_HALF_WIDTH) / totalLength(s) > 0.6);
  }

  @Test
  void withoutRewidenAPlannedNeckRouteStaysAtTheNeck() {
    Setup s = prepare(false, "", false);
    s.router().getNeckedRouteNets().add(s.x());
    route(s);
    assertEquals(1, s.router().getStartNeckedRouted());
    for (Trace t : xTraces(s)) {
      assertEquals(NECK_HALF_WIDTH, t.getHalfWidth());
    }
  }

  @Test
  void neckStepsAlsoApplyToAPlannedNeckRoute() {
    Setup s = prepare(false, "0.5", false);
    s.router().getNeckedRouteNets().add(s.x());
    route(s);
    for (Trace t : xTraces(s)) {
      assertEquals(CLASS_HALF_WIDTH / 2, t.getHalfWidth());
    }
  }

  @Test
  void neckStepsAndRewidenTogether() {
    Setup s = prepare(true, "0.5");
    route(s);
    assertTrue(lengthAt(s, CLASS_HALF_WIDTH) / totalLength(s) > 0.6);
    for (Trace t : xTraces(s)) {
      assertTrue(t.getHalfWidth() >= CLASS_HALF_WIDTH / 2, "never below the step width");
    }
  }

  @Test
  void neckStepRoutesAtHalfTheClassWidthWhereTheNeckIsNotNeeded() {
    Setup s = prepare(false, "0.5");
    route(s);
    for (Trace t : xTraces(s)) {
      assertEquals(CLASS_HALF_WIDTH / 2, t.getHalfWidth());
    }
  }

  @Test
  void neckStepsAreTriedInOrder() {
    // 3/4 of the class width (750 um) does not fit the channel; 1/2 (500 um) does.
    Setup s = prepare(false, "0.75,0.5");
    route(s);
    for (Trace t : xTraces(s)) {
      assertEquals(CLASS_HALF_WIDTH / 2, t.getHalfWidth());
    }
  }

  @Test
  void neckStepNarrowerThanTheNeckFallsBackToTheNeck() {
    // 0.1 x 500 = 50 is below the neck half width 150: the step is the neck itself.
    Setup s = prepare(false, "0.1");
    route(s);
    for (Trace t : xTraces(s)) {
      assertEquals(NECK_HALF_WIDTH, t.getHalfWidth());
    }
  }

  private static int incomplete(RoutingBoard board, int net) {
    DesignRulesChecker drc = new DesignRulesChecker(board, null);
    drc.calculateAllIncompletes();
    return drc.getIncompleteCount(net);
  }
}
