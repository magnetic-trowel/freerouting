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

  /**
   * As {@link #DSN}, with a short routable net A ahead of the blocked net Y: once A has routed,
   * something is measured, and Y's share is weighed against it.
   */
  private static final String DSN_MEASURED_FIRST =
      DSN.replace(
              "(place A2 3000 8000 front 0)",
              "(place A2 3000 8000 front 0) (place A3 3000 5500 front 0)"
                  + " (place B3 6000 5500 front 0)")
          .replace("(network (net Y", "(network (net A (pins A3-1 B3-1)) (net Y");

  static BatchAutorouter prepare(Long maxWork) {
    return prepare(DSN, maxWork);
  }

  static BatchAutorouter prepare(String dsn, Long maxWork) {
    BoardReadResult result =
        DsnReader.readBoard(
            new ByteArrayInputStream(dsn.getBytes(StandardCharsets.UTF_8)), null, null, "bound");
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

  /**
   * After net A has routed cheaply, the blocked net Y is weighed against it and gets a share of the
   * work left, so X still routes. Under the rule that let a connection run unbounded once the
   * routed connections' need fitted the work left (8898f96), Y searched 552 steps of a budget of
   * 200 and X was never routed: the routed connections alone made the pass look cheap.
   */
  @Test
  void blockedConnectionAfterCheapRoutedOnesStaysBounded() {
    BatchAutorouter r = prepare(DSN_MEASURED_FIRST, 200L);
    r.runBatchLoop();
    assertEquals(1, r.calculateIncompleteCount(r.board), "only the blocked net Y stays open");
    assertTrue(r.searchStepsUsed() <= 200, "the pass stays inside the budget");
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

  private static long bound(
      int passNo, java.util.function.LongSupplier workLeft, ConnectionNeed need, int toTry) {
    return AutoroutePassRunner.connectionStepBound(
        passNo, workLeft, need, 1, java.util.Map.of(1, toTry), n -> null, toTry);
  }

  /** Before any connection has routed nothing is measured: equal shares of the work left. */
  @Test
  void beforeAnythingRoutedTheBoundIsAnEqualShareInTheFirstPassOnly() {
    ConnectionNeed none = new ConnectionNeed();
    assertEquals(250, bound(1, () -> 1000L, none, 4));
    assertEquals(1, bound(1, () -> 0L, none, 4), "at least one step");
    assertEquals(1, bound(1, () -> -5L, none, 4));
    assertEquals(1000, bound(1, () -> 1000L, none, 0));
    assertEquals(0, bound(2, () -> 1000L, none, 4), "later passes");
    assertEquals(0, bound(1, null, none, 4), "no work budget");
  }

  /**
   * Once connections have been searched, every connection gets at least the equal share of the work
   * left, and a net expected above it gets extra out of the slack the cheaper ones leave. Here the
   * work left is 600 over 6 connections (equal share 100): signal nets 2 and 3 are expected at 40
   * each, so their 4 connections leave 4 x 60 = 240; the 2 power connections expected at 400 exceed
   * the equal share by 2 x 300 = 600, so each gets 240 / 600 of its excess: 100 + 120 = 220.
   */
  @Test
  void costlyNetsGetExtraOutOfTheSlackTheCheapOnesLeave() {
    final String power = "power";
    final String signal = "signal";
    java.util.function.IntFunction<Object> classOf = n -> n == 1 ? power : signal;
    ConnectionNeed need = new ConnectionNeed();
    need.tried(1, power, 400);
    need.tried(2, signal, 40);
    java.util.Map<Integer, Integer> toTry = java.util.Map.of(1, 2, 2, 2, 3, 2);
    assertEquals(220, need.bound(600, 1, toTry, classOf, 6), "power: 100 + 300 x 240 / 600");
    assertEquals(100, need.bound(600, 2, toTry, classOf, 6), "signal: the equal share");
    assertEquals(100, need.bound(600, 3, toTry, classOf, 6), "unmeasured net: its class, equal");
    // enough slack for the whole excess: the power connection gets its expected need
    java.util.Map<Integer, Integer> fewPower = java.util.Map.of(1, 1, 2, 10, 3, 10);
    assertEquals(400, need.bound(2100, 1, fewPower, classOf, 21), "100 + 300, covered by 1200");
    // no slack: nothing cheaper to take from, the equal share
    assertEquals(100, need.bound(200, 1, java.util.Map.of(1, 2), classOf, 2));
    assertEquals(400.0, need.expected(1, power));
    assertEquals(220.0, need.expected(9, "other"), "unmeasured class: the mean of all");
  }

  /**
   * No connection's share falls below the equal share of the work left, and the extra of the costly
   * connections never exceeds the slack the cheap ones are expected to leave, for any mix of needs.
   */
  @Test
  void noShareFallsBelowTheEqualShareAndTheExtraStaysWithinTheSlack() {
    java.util.Random random = new java.util.Random(7);
    for (int round = 0; round < 500; round++) {
      ConnectionNeed need = new ConnectionNeed();
      int nets = 1 + random.nextInt(6);
      java.util.Map<Integer, Integer> toTry = new java.util.HashMap<>();
      int n = 0;
      for (int net = 1; net <= nets; net++) {
        need.tried(net, null, random.nextInt(2000));
        int count = 1 + random.nextInt(20);
        toTry.put(net, count);
        n += count;
      }
      long workLeft = random.nextInt(50000);
      long equal = Math.max(1, workLeft / n);
      double extra = 0;
      double slack = 0;
      for (var e : toTry.entrySet()) {
        long share = need.bound(workLeft, e.getKey(), toTry, k -> null, n);
        assertTrue(share >= equal, "share " + share + " below the equal share " + equal);
        double equalShare = (double) workLeft / n;
        double netNeed = need.expected(e.getKey(), null);
        extra += e.getValue() * Math.max(0, share - equalShare);
        slack += e.getValue() * Math.max(0, equalShare - netNeed);
      }
      assertTrue(extra <= slack + n, "extra " + extra + " above the slack " + slack);
    }
  }

  /**
   * A ground net whose connections all reach their share and fail is censored without evidence: it
   * gets the equal share, claims no extra and lends no slack. Mid-size power nets that route above
   * the equal share get their need out of the slack of the cheap signals, and the 1000 ground
   * connections cannot take it from them. Work left 122000 over 1220 connections: equal share 100.
   */
  @Test
  void alwaysFailingGroundKeepsTheFloorAndMidSizePowerGetsTheSlack() {
    final String gnd = "gnd";
    final String power = "power";
    final String signal = "signal";
    ConnectionNeed need = new ConnectionNeed();
    for (int i = 0; i < 50; i++) {
      need.tried(1, gnd, 100, 100); // reached its share of 100 and failed
    }
    need.tried(2, power, 300);
    need.tried(3, power, 300);
    need.tried(4, signal, 20);
    java.util.function.IntFunction<Object> classOf =
        n -> n == 1 ? gnd : n == 2 || n == 3 ? power : signal;
    java.util.Map<Integer, Integer> toTry = java.util.Map.of(1, 1000, 2, 10, 3, 10, 4, 200);
    // slack 200 x 80 = 16000 covers the power excess 20 x 200 = 4000
    assertEquals(100, need.bound(122000, 1, toTry, classOf, 1220), "ground: the floor");
    assertEquals(300, need.bound(122000, 2, toTry, classOf, 1220), "power: its need");
    assertEquals(300, need.bound(122000, 3, toTry, classOf, 1220));
    assertEquals(100, need.bound(122000, 4, toTry, classOf, 1220), "signal: the floor");
  }

  /**
   * A power net whose connections reached their share is censored there: its need is at least the
   * share. With uncensored connections of its class above the share (300 and 500), it is valued at
   * their mean, 400, and gets extra; censored at the share alone it would look like it needs the
   * share and get none. Without uncensored work above the share there is no evidence and no extra.
   */
  @Test
  void boundHitPowerNetWithUncensoredClassSiblingsAboveTheShareGetsExtra() {
    final String power = "power";
    final String signal = "signal";
    ConnectionNeed need = new ConnectionNeed();
    for (int i = 0; i < 3; i++) {
      need.tried(5, power, 100, 100);
    }
    need.tried(2, power, 300);
    need.tried(2, power, 500);
    need.tried(4, signal, 20);
    assertEquals(400.0, need.expected(5, power), "censored at 100: the mean above 100");
    java.util.function.IntFunction<Object> classOf = n -> n == 4 ? signal : power;
    java.util.Map<Integer, Integer> toTry = java.util.Map.of(5, 4, 2, 2, 4, 100);
    long equal = 10600 / 106;
    assertTrue(need.bound(10600, 5, toTry, classOf, 106) > equal, "extra for the bound-hit net");

    ConnectionNeed noEvidence = new ConnectionNeed();
    for (int i = 0; i < 3; i++) {
      noEvidence.tried(5, power, 100, 100);
    }
    noEvidence.tried(2, power, 80);
    noEvidence.tried(4, signal, 20);
    assertEquals(100.0, noEvidence.expected(5, power), "nothing above 100: valued at its share");
    assertEquals(
        equal, noEvidence.bound(10600, 5, toTry, classOf, 106), "no evidence: the equal share");
  }

  /**
   * A connection that failed counts at the work it spent, so a net whose connections fail at their
   * share is not weighed as if only its cheap routed connections existed.
   */
  @Test
  void failedConnectionsCountAtTheWorkTheySpent() {
    ConnectionNeed need = new ConnectionNeed();
    need.tried(1, null, 100);
    need.tried(1, null, 900);
    assertEquals(500.0, need.expected(1, null));
    ConnectionNeed zero = new ConnectionNeed();
    zero.tried(1, null, 0);
    assertEquals(
        250, zero.bound(1000, 1, java.util.Map.of(1, 4), n -> null, 4), "nothing to weigh");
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
