package app.freerouting.autoroute.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.freerouting.board.facade.RoutingBoard;
import app.freerouting.core.RoutingJob;
import app.freerouting.core.StoppableThread;
import app.freerouting.datastructures.TimeLimit;
import app.freerouting.io.BoardReadResult;
import app.freerouting.io.specctra.DsnReader;
import app.freerouting.settings.RouterSettings;
import app.freerouting.settings.SettingsMerger;
import app.freerouting.settings.sources.DefaultSettings;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * The first pass bounds each connection's search by its share of the job's work budget left: the
 * work left over the connections the pass has still to try. A connection that reaches it fails for
 * the pass and later passes try it again, so one hard connection cannot spend the budget of all.
 */
class FirstPassConnectionBoundTest {

  /** Net Y's pin B2 sits inside keepouts on both layers, so Y never routes; net X can be routed. */
  private static final String DSN =
      """
      (pcb bound (resolution um 1)
        (structure (layer top (type signal)) (layer bottom (type signal))
          (boundary (rect pcb 0 0 20000 10000))
          (keepout (rect top 15000 6000 19000 9500)) (keepout (rect bottom 15000 6000 19000 9500))
          (via V) (rule (width 200) (clearance 200)))
        (placement (component C (place A 3000 3000 front 0) (place B 17000 3000 front 0)
          (place A2 3000 8000 front 0) (place B2 17000 8000 front 0)))
        (library (image C (pin S 1 0 0)) (padstack S (shape (circle top 800)))
          (padstack V (shape (circle top 600)) (shape (circle bottom 600)) (attach off)))
        (network (net Y (pins A2-1 B2-1)) (net X (pins A-1 B-1))))
      """;

  static BatchAutorouter prepare(Long maxWork) {
    BoardReadResult result =
        DsnReader.readBoard(
            new ByteArrayInputStream(DSN.getBytes(StandardCharsets.UTF_8)), null, null, "bound");
    assertInstanceOf(BoardReadResult.Success.class, result);
    RoutingBoard board = (RoutingBoard) ((BoardReadResult.Success) result).board();
    RouterSettings settings = new SettingsMerger(new DefaultSettings()).merge();
    settings.setLayerCount(board.getLayerCount());
    settings.applyBoardSpecificOptimizations(board);
    settings.setFanoutEnabled(false);
    settings.autorouter.maxPasses = 1;
    settings.autorouter.maxWork = maxWork;
    RoutingJob job = new RoutingJob();
    job.thread =
        new StoppableThread() {
          @Override
          protected void threadAction() {}
        };
    job.board = board;
    job.routerSettings = settings;
    return BatchAutorouter.createAttempt(job, board, settings, false);
  }

  /**
   * A job with a work budget: the blocked connection (net Y, first in the pass) stops at its share
   * of the budget and fails for this pass, so the routable one (net X) still routes in it. Without
   * the bound Y's search alone spent the budget and the pass ended with X never tried.
   */
  @Test
  void aBlockedConnectionStopsAtItsShareAndTheOthersStillRoute() {
    BatchAutorouter r = prepare(100L);
    r.runBatchLoop();
    assertEquals(1, r.calculateIncompleteCount(r.board), "only the blocked net Y stays open");
    assertEquals(1, r.phaseMetrics.autorouter.passesCompleted);
    assertTrue(r.searchStepsUsed() <= 100, "the pass stays inside the budget");
  }

  /** Without a work budget nothing is bounded: the pass searches as before. */
  @Test
  void withoutAWorkBudgetNoConnectionIsBounded() {
    BatchAutorouter unbounded = prepare(null);
    unbounded.runBatchLoop();
    assertEquals(1, unbounded.calculateIncompleteCount(unbounded.board));
    BatchAutorouter again = prepare(null);
    again.runBatchLoop();
    assertEquals(unbounded.searchStepsUsed(), again.searchStepsUsed(), "deterministic");
    assertTrue(unbounded.searchStepsUsed() > 100, "the blocked search alone is costlier than 100");
  }

  @Test
  void theBoundIsTheWorkLeftOverTheConnectionsToTryInTheFirstPassOnly() {
    assertEquals(250, AutoroutePassRunner.connectionStepBound(1, () -> 1000L, 4));
    assertEquals(1, AutoroutePassRunner.connectionStepBound(1, () -> 0L, 4), "at least one step");
    assertEquals(1, AutoroutePassRunner.connectionStepBound(1, () -> -5L, 4));
    assertEquals(1000, AutoroutePassRunner.connectionStepBound(1, () -> 1000L, 0));
    assertEquals(0, AutoroutePassRunner.connectionStepBound(2, () -> 1000L, 4), "later passes");
    assertEquals(0, AutoroutePassRunner.connectionStepBound(1, null, 4), "no work budget");
  }

  @Test
  void aStepBoundLowersTheNominalLimitAndSaysWhenItWasReached() {
    TimeLimit.Meter meter = new TimeLimit.Meter();
    TimeLimit bounded = TimeLimit.bounded(1, 3, meter);
    assertFalse(bounded.limitExceeded());
    assertFalse(bounded.limitExceeded());
    assertFalse(bounded.limitExceeded());
    assertFalse(bounded.boundExceeded());
    assertTrue(bounded.limitExceeded());
    assertTrue(bounded.boundExceeded());
    assertEquals(4, meter.steps());
    // no bound, or one above the nominal budget: the nominal budget, never reported as the bound's
    TimeLimit nominal = TimeLimit.bounded(1, 0, null);
    TimeLimit above = TimeLimit.bounded(1, Long.MAX_VALUE, null);
    for (int i = 0; i < 10; i++) {
      assertFalse(nominal.limitExceeded());
      assertFalse(above.limitExceeded());
    }
    assertFalse(nominal.boundExceeded());
    assertFalse(above.boundExceeded());
  }
}
