package app.freerouting.autoroute.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.freerouting.autoroute.AutorouteAttemptResult;
import app.freerouting.autoroute.AutorouteAttemptState;
import app.freerouting.autoroute.maze.AutorouteControl;
import app.freerouting.board.facade.RoutingBoard;
import app.freerouting.board.model.items.ConductionArea;
import app.freerouting.board.model.items.Item;
import app.freerouting.board.model.items.Pin;
import app.freerouting.board.model.items.Trace;
import app.freerouting.board.model.structure.FixedState;
import app.freerouting.core.StoppableThread;
import app.freerouting.drc.DesignRulesChecker;
import app.freerouting.geometry.planar.IntBox;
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
 * HaslamPCB: autorouter.current_net_widths_um. A connection whose class width does not fit through
 * a gap is retried at its net's listed width (the current's need) before the neck width; a listed
 * net never starts necked and necks down at pins.
 */
class RetryNeedWidthTest {

  // a 700 um gap between two keepouts: the 400 um class width (200 clearance each side) does not
  // pass, 250 um does, and so does the 150 um neck
  private static final String DSN =
      """
      (pcb retryneed (resolution um 1)
        (structure (layer top (type signal))
          (boundary (rect pcb 0 0 20000 10000))
          (keepout (rect top 9000 0 11000 4650))
          (keepout (rect top 9000 5350 11000 10000))
          (via V) (rule (width 400) (clearance 200)))
        (placement (component C (place A 3000 5000 front 0) (place B 17000 5000 front 0)))
        (library (image C (pin S 1 0 0)) (padstack S (shape (circle top 800)))
          (padstack V (shape (circle top 600)) (attach off)))
        (network (net X (pins A-1 B-1))))
      """;

  // the same with a 1300 um gap: the class width passes
  private static final String WIDE_DSN = DSN.replace("4650", "4350").replace("5350", "5650");

  // the keepouts meet: no gap at all, so a fill across them falls into two islands
  private static final String CUT_DSN = DSN.replace("4650", "5000").replace("5350", "5000");

  private record Setup(RoutingBoard board, BatchAutorouter router, Pin a, int x) {}

  private static Setup prepare(String retryWidths) {
    return prepare(retryWidths, DSN);
  }

  private static Setup prepare(String retryWidths, String dsn) {
    BoardReadResult result =
        DsnReader.readBoard(
            new ByteArrayInputStream(dsn.getBytes(StandardCharsets.UTF_8)),
            null,
            null,
            "retryneed");
    assertInstanceOf(BoardReadResult.Success.class, result);
    RoutingBoard board = (RoutingBoard) ((BoardReadResult.Success) result).board();
    RouterSettings settings = new SettingsMerger(new DefaultSettings()).merge();
    settings.neckWidthUm = 150.0;
    settings.autorouter.startNecked = false;
    settings.setLayerCount(board.getLayerCount());
    settings.applyBoardSpecificOptimizations(board);
    final int x = board.rules.nets.get("X").iterator().next().netNumber;
    if (retryWidths != null) {
      settings.autorouter.currentNetWidthsUm = retryWidths.replace("NET", "X");
    }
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
    Pin a =
        board.getPins().stream()
            .filter(p -> "A".equals(board.components.get(p.getComponentId()).name))
            .findFirst()
            .orElseThrow();
    return new Setup(board, router, a, x);
  }

  private static AutorouteAttemptResult route(Setup s) {
    SortedSet<Item> ripped = new TreeSet<>();
    return new AutorouteConnectionRouter(s.router())
        .route(s.a(), s.x(), ripped, new HashMap<>(), 1);
  }

  @Test
  void withoutRetryWidthsTheConnectionNecksToTheNeckWidth() {
    Setup s = prepare(null);
    assertEquals(AutorouteAttemptState.ROUTED, route(s).state);
    assertEquals(0, s.router().needRetryRouted + s.router().needRetryFailed);
    assertMaxHalfWidth(s, 75);
    assertTrue(s.router().getNeckedRouteNets().contains(s.x()));
  }

  @Test
  void listedClassRetriesAtItsNeedFirst() {
    Setup s = prepare("other:900,NET:250");
    assertEquals(AutorouteAttemptState.ROUTED, route(s).state);
    assertEquals(1, s.router().needRetryRouted);
    assertMaxHalfWidth(s, 125);
    // a need-width route does not make the net start necked
    assertFalse(s.router().getNeckedRouteNets().contains(s.x()));
    assertTrue(new DesignRulesChecker(s.board(), null).getAllClearanceViolations().isEmpty());
  }

  @Test
  void needThatDoesNotFitFallsToTheNeck() {
    Setup s = prepare("NET:350");
    assertEquals(AutorouteAttemptState.ROUTED, route(s).state);
    assertEquals(1, s.router().needRetryFailed);
    assertMaxHalfWidth(s, 75);
  }

  @Test
  void aCurrentNetStartsAtItsClassWidthWhereThatFits() {
    // a net with a planned current that routed narrower than its class before starts at its class
    // width, not at its need: the need is a floor, and wider copper loses less
    Setup s = prepare("NET:250", WIDE_DSN);
    s.router().setStartNecked(true);
    s.router().getNeckedRouteNets().add(s.x());
    assertEquals(AutorouteAttemptState.ROUTED, route(s).state);
    assertEquals(1, s.router().startCurrentAtClass);
    assertEquals(0, s.router().needRetryRouted + s.router().needRetryFailed);
    assertEquals(0, s.router().startNeckedRouted + s.router().startNeckedFailed);
    assertMaxHalfWidth(s, 200);
    assertTrue(new DesignRulesChecker(s.board(), null).getAllClearanceViolations().isEmpty());
  }

  @Test
  void aCurrentNetWhoseClassDoesNotFitRetriesAtItsNeed() {
    Setup s = prepare("NET:250");
    s.router().setStartNecked(true);
    s.router().getNeckedRouteNets().add(s.x());
    assertEquals(AutorouteAttemptState.ROUTED, route(s).state);
    assertEquals(1, s.router().startCurrentAtClass);
    assertEquals(1, s.router().needRetryRouted);
    assertEquals(0, s.router().startNeckedRouted + s.router().startNeckedFailed);
    assertMaxHalfWidth(s, 125);
    assertTrue(new DesignRulesChecker(s.board(), null).getAllClearanceViolations().isEmpty());
  }

  @Test
  void startNeckedNetWithoutAListedNeedStartsAtTheNeck() {
    Setup s = prepare(null);
    s.router().setStartNecked(true);
    s.router().getNeckedRouteNets().add(s.x());
    assertEquals(AutorouteAttemptState.ROUTED, route(s).state);
    assertEquals(1, s.router().startNeckedRouted);
    assertMaxHalfWidth(s, 75);
  }

  @Test
  void aCurrentNetWhoseNeedDoesNotFitIsNotStartedNecked() {
    // class width, then the need, then the necked retry
    Setup s = prepare("NET:350");
    s.router().setStartNecked(true);
    s.router().getNeckedRouteNets().add(s.x());
    assertEquals(AutorouteAttemptState.ROUTED, route(s).state);
    assertEquals(1, s.router().startCurrentAtClass);
    assertEquals(0, s.router().startNeckedRouted + s.router().startNeckedFailed);
    assertEquals(1, s.router().needRetryFailed);
    assertMaxHalfWidth(s, 75);
  }

  @Test
  void aCurrentNetWithANeedBelowTheNeckIsNotStartedNecked() {
    Setup s = prepare("NET:100");
    s.router().setStartNecked(true);
    s.router().getNeckedRouteNets().add(s.x());
    assertEquals(AutorouteAttemptState.ROUTED, route(s).state);
    assertEquals(1, s.router().startCurrentAtClass);
    assertEquals(0, s.router().startNeckedRouted + s.router().startNeckedFailed);
    assertMaxHalfWidth(s, 75);
  }

  @Test
  void aCurrentNetNecksDownAtPins() {
    Setup s = prepare("NET:100");
    s.router().settings.automaticNeckdown = false;
    assertTrue(new AutorouteControl(s.board(), s.x(), s.router().settings).withNeckdown);
    Setup t = prepare("Y:100");
    t.router().settings.automaticNeckdown = false;
    assertFalse(new AutorouteControl(t.board(), t.x(), t.router().settings).withNeckdown);
  }

  @Test
  void aFailedNeckedStartGoesOnToTheClassWidth() {
    // a net that needed the neck before starts necked; when that finds no route, the connection
    // is searched the normal way and routes at its class width
    Setup s = prepare(null, WIDE_DSN);
    s.router().setStartNecked(true);
    s.router().getNeckedRouteNets().add(s.x());
    s.router().neckedStartBlockedForTest = true;
    assertEquals(AutorouteAttemptState.ROUTED, route(s).state);
    assertEquals(1, s.router().startNeckedFailed);
    assertEquals(0, s.router().startNeckedRouted);
    assertMaxHalfWidth(s, 200);
    assertTrue(new DesignRulesChecker(s.board(), null).getAllClearanceViolations().isEmpty());
  }

  /** A fill of net X over a pad box (x0..x1): pad A at 3000, pad B at 17000. */
  private static ConductionArea fill(Setup s, int x0, int x1) {
    return s.board()
        .insertConductionArea(
            new IntBox(x0, 3000, x1, 7000), 0, new int[] {s.x()}, 1, true, FixedState.SYSTEM_FIXED);
  }

  @Test
  void anIslandToIslandJoinIsNeitherRetriedAtItsNeedNorNecked() {
    // a fill of the net at both ends: the pour shares the current, and a join the class width
    // does not make is left to the pour stitch instead of a narrow track
    Setup s = prepare("NET:250");
    fill(s, 1000, 5000);
    fill(s, 15000, 19000);
    s.router().setStartNecked(true);
    s.router().getNeckedRouteNets().add(s.x());
    assertTrue(route(s).state != AutorouteAttemptState.ROUTED);
    assertTrue(s.router().pourJoins > 0);
    assertEquals(0, s.router().needRetryRouted + s.router().needRetryFailed);
    assertEquals(0, s.router().startNeckedRouted + s.router().startNeckedFailed);
    assertTrue(s.board().getTraces().stream().noneMatch(t -> t.containsNet(s.x())));
  }

  @Test
  void anIslandToIslandJoinRoutesAtItsClassWidthWhereThatFits() {
    Setup s = prepare("NET:250", WIDE_DSN);
    fill(s, 1000, 5000);
    fill(s, 15000, 19000);
    assertEquals(AutorouteAttemptState.ROUTED, route(s).state);
    assertTrue(s.router().pourJoins > 0);
    assertMaxHalfWidth(s, 200);
    assertTrue(new DesignRulesChecker(s.board(), null).getAllClearanceViolations().isEmpty());
  }

  @Test
  void twoIslandsOfOneFracturedFillAreAPourJoin() {
    // one fill of the net across the cut, with pad A on one island and pad B on the other: the
    // fill is a single (connected) item, and the join of its islands is a pour join all the same
    Setup s = prepare("NET:250", CUT_DSN);
    ConductionArea pour = fill(s, 1000, 19000);
    assertTrue(pour.isFractured());
    assertTrue(
        AutorouteConnectionRouter.joinsIslandsOfOneFill(
            s.a().getConnectedSet(s.x()), s.a().getUnconnectedSet(s.x()), s.x()));
    s.router().setStartNecked(true);
    s.router().getNeckedRouteNets().add(s.x());
    route(s);
    assertTrue(s.router().pourJoins > 0);
    assertEquals(0, s.router().needRetryRouted + s.router().needRetryFailed);
    assertEquals(0, s.router().startNeckedRouted + s.router().startNeckedFailed);
  }

  @Test
  void aPadJoiningItsPourKeepsTheNeedRetry() {
    // pad A to the fill around pad B: the track carries A's current, so it is retried at its need
    Setup s = prepare("NET:250");
    fill(s, 15000, 19000);
    assertEquals(AutorouteAttemptState.ROUTED, route(s).state);
    assertEquals(0, s.router().pourJoins);
    assertEquals(1, s.router().needRetryRouted);
    assertMaxHalfWidth(s, 125);
  }

  @Test
  void parsesTheList() {
    assertEquals(250.0, AutorouteControl.retryWidthUm("a:1,GND:250", "GND"));
    assertEquals(0.0, AutorouteControl.retryWidthUm("a:1", "GND"));
    assertEquals(0.0, AutorouteControl.retryWidthUm("GND:x", "GND"));
    assertEquals(0.0, AutorouteControl.retryWidthUm("GND:-5", "GND"));
    // net names percent-encoded: ',' ':' '%'
    assertEquals(300.0, AutorouteControl.retryWidthUm("V%2C1%3AA%25:300", "V,1:A%"));
  }

  @Test
  void theWidthIsPerNetNotPerClass() {
    // another net of the same class has an entry, this one not: it necks as without the setting
    Setup s = prepare("Y:250");
    assertEquals(AutorouteAttemptState.ROUTED, route(s).state);
    assertEquals(0, s.router().needRetryRouted + s.router().needRetryFailed);
    assertMaxHalfWidth(s, 75);
  }

  private static void assertMaxHalfWidth(Setup s, int halfWidth) {
    List<Trace> traces = s.board().getTraces().stream().filter(t -> t.containsNet(s.x())).toList();
    assertFalse(traces.isEmpty());
    assertTrue(traces.stream().allMatch(t -> t.getHalfWidth() <= halfWidth));
    assertTrue(traces.stream().anyMatch(t -> t.getHalfWidth() == halfWidth));
  }
}
