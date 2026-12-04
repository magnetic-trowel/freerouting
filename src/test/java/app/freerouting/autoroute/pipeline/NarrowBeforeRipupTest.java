package app.freerouting.autoroute.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.freerouting.autoroute.AutorouteAttemptResult;
import app.freerouting.autoroute.AutorouteAttemptState;
import app.freerouting.autoroute.maze.RipupNarrower;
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
 * HaslamPCB router.autorouter.narrow_before_ripup. A 2.6 mm channel between no-net walls is the
 * only way from the left half of the board to the right. Power net P is already routed through it at
 * 2 mm. Signal net S (0.2 mm, 0.2 mm clearance) must cross too: beside a 2 mm trace it does not fit
 * (2 + 0.2 + 3 x 0.2 = 2.8 mm), beside P at the 0.3 mm neck it does. Without narrowing the new
 * connection rips P up; with it, P is narrowed in the channel and stays connected and wide elsewhere.
 */
class NarrowBeforeRipupTest {

  private static final String DSN =
      """
      (pcb narrow (resolution um 1)
        (structure (layer top (type signal))
          (boundary (rect pcb 0 0 20000 10000))
          (via V) (rule (width 200) (clearance 200)))
        (placement
          (component PWRPAD (place A 2500 5000 front 0) (place B 17500 5000 front 0))
          (component SIGPAD (place C 2500 8500 front 0) (place D 17500 1500 front 0))
          (component WALL (place W 0 0 front 0)))
        (library
          (image PWRPAD (pin PP 1 0 0))
          (image SIGPAD (pin PS 1 0 0))
          (image WALL (pin WU 1 10000 8150) (pin WL 2 10000 1850))
          (padstack PP (shape (circle top 2400)) (attach off))
          (padstack PS (shape (circle top 600)) (attach off))
          (padstack WU (shape (rect top -4000 -1850 4000 1850)) (attach off))
          (padstack WL (shape (rect top -4000 -1850 4000 1850)) (attach off))
          (padstack V (shape (circle top 600)) (attach off)))
        (network
          (net P (pins A-1 B-1))
          (net S (pins C-1 D-1))
          (class PWR P (rule (width 2000)))
          (class SIG S (rule (width 200))))
        (wiring (wire (path top 2000 2500 5000 17500 5000) (net P) (type normal))))
      """;

  private static final int NECK_HALF_WIDTH = 150;

  private record Setup(RoutingBoard board, BatchAutorouter router, Pin c, int p, int s) {}

  private static Setup prepare(boolean narrow) {
    BoardReadResult result =
        DsnReader.readBoard(
            new ByteArrayInputStream(DSN.getBytes(StandardCharsets.UTF_8)), null, null, "narrow");
    assertInstanceOf(BoardReadResult.Success.class, result);
    RoutingBoard board = (RoutingBoard) ((BoardReadResult.Success) result).board();
    int p = board.rules.nets.get("P").iterator().next().netNumber;
    int s = board.rules.nets.get("S").iterator().next().netNumber;
    RouterSettings settings = new SettingsMerger(new DefaultSettings()).merge();
    settings.neckWidthUm = 2.0 * NECK_HALF_WIDTH;
    settings.setLayerCount(board.getLayerCount());
    settings.applyBoardSpecificOptimizations(board);
    settings.autorouter.narrowBeforeRipup = narrow;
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
    Pin c =
        board.getPins().stream()
            .filter(pin -> "C".equals(board.components.get(pin.getComponentId()).name))
            .findFirst()
            .orElseThrow();
    return new Setup(board, router, c, p, s);
  }

  private static AutorouteAttemptResult routeS(Setup st) {
    SortedSet<Item> ripped = new TreeSet<>();
    return new AutorouteConnectionRouter(st.router()).route(st.c(), st.s(), ripped, new HashMap<>(), 1);
  }

  private static int incomplete(RoutingBoard board, int net) {
    DesignRulesChecker drc = new DesignRulesChecker(board, null);
    drc.calculateAllIncompletes();
    return drc.getIncompleteCount(net);
  }

  private static List<Trace> traces(Setup st, int net) {
    return st.board().getTraces().stream().filter(t -> t.containsNet(net)).toList();
  }

  @Test
  void narrowingLetsTheSignalPassAndKeepsThePowerTraceConnected() {
    RipupNarrower.reset();
    Setup st = prepare(true);
    AutorouteAttemptResult r = routeS(st);
    assertEquals(AutorouteAttemptState.ROUTED, r.state, r.details);
    assertEquals(0, incomplete(st.board(), st.s()), "S routed");
    assertEquals(0, incomplete(st.board(), st.p()), "P still connected: narrowed, not ripped");
    assertTrue(RipupNarrower.NARROWED.get() > 0, RipupNarrower.summary());
    // P gave up only the width S needed: never below the neck, and most of its length far wider. In the
    // channel 2.6 - 0.2 (S) - 3 x 0.2 (clearances) = 1.8 mm is left for it.
    String widths =
        traces(st, st.p()).stream()
            .map(t -> t.getHalfWidth() + "x" + Math.round(t.getLength()))
            .toList()
            + " "
            + RipupNarrower.summary();
    double total = traces(st, st.p()).stream().mapToDouble(Trace::getLength).sum();
    double mean =
        traces(st, st.p()).stream().mapToDouble(t -> t.getHalfWidth() * t.getLength()).sum() / total;
    assertTrue(traces(st, st.p()).stream().allMatch(t -> t.getHalfWidth() >= NECK_HALF_WIDTH), widths);
    assertTrue(mean >= 500, "P keeps most of its 2 mm (mean half width >= 500 um): " + widths);
    assertTrue(
        new DesignRulesChecker(st.board(), null).getAllClearanceViolations().isEmpty(),
        "no clearance violations");
  }

  @Test
  void withoutNarrowingTheSignalRipsThePowerTrace() {
    Setup st = prepare(false);
    AutorouteAttemptResult r = routeS(st);
    assertEquals(AutorouteAttemptState.ROUTED, r.state, r.details);
    assertTrue(incomplete(st.board(), st.p()) > 0, "P ripped up");
  }
}
