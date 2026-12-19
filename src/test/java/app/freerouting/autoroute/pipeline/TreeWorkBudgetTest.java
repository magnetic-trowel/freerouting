package app.freerouting.autoroute.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.freerouting.board.facade.RoutingBoard;
import app.freerouting.core.RoutingJob;
import app.freerouting.core.StoppableThread;
import app.freerouting.datastructures.TimeLimit;
import app.freerouting.datastructures.TreeWorkMeter;
import app.freerouting.io.BoardReadResult;
import app.freerouting.io.specctra.DsnReader;
import app.freerouting.settings.RouterSettings;
import app.freerouting.settings.SettingsMerger;
import app.freerouting.settings.sources.DefaultSettings;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * The work budget counts the shape search tree work of the pass loop (autorouter.work_tree_weight):
 * room completion and overlap queries, what routing a connection costs beyond its maze steps. With
 * the first-pass bound a pass can try many connections for few steps each; then the tree work is
 * most of the pass's time, and a budget of steps alone let such a pass run on far past it (a
 * 1,314-pin board's first pass ran past its job timeout, over twice the time of the unbounded
 * pass).
 */
class TreeWorkBudgetTest {

  /** 30 two-pin nets side by side, each blocked at one end by keepouts on both layers. */
  private static String dsn() {
    StringBuilder keepouts = new StringBuilder();
    StringBuilder places = new StringBuilder();
    StringBuilder nets = new StringBuilder();
    for (int i = 0; i < 30; i++) {
      int y = 2000 + 1500 * i;
      places.append(
          String.format(" (place A%d 3000 %d front 0) (place B%d 37000 %d front 0)", i, y, i, y));
      for (String layer : new String[] {"top", "bottom"}) {
        keepouts.append(
            String.format(" (keepout (rect %s 35500 %d 38500 %d))", layer, y - 600, y + 600));
      }
      nets.append(String.format(" (net N%d (pins A%d-1 B%d-1))", i, i, i));
    }
    return "(pcb tree (resolution um 1)\n"
        + "  (structure (layer top (type signal)) (layer bottom (type signal))\n"
        + "    (boundary (rect pcb 0 0 40000 48000))"
        + keepouts
        + "\n    (via V) (rule (width 200) (clearance 200)))\n"
        + "  (placement (component C"
        + places
        + "))\n"
        + "  (library (image C (pin S 1 0 0)) (padstack S (shape (circle top 800)))\n"
        + "    (padstack V (shape (circle top 600)) (shape (circle bottom 600)) (attach off)))\n"
        + "  (network"
        + nets
        + "))\n";
  }

  private static BatchAutorouter prepare(Long maxWork, Double treeWeight) {
    BoardReadResult result =
        DsnReader.readBoard(
            new ByteArrayInputStream(dsn().getBytes(StandardCharsets.UTF_8)), null, null, "tree");
    assertInstanceOf(BoardReadResult.Success.class, result);
    RoutingBoard board = (RoutingBoard) ((BoardReadResult.Success) result).board();
    RouterSettings settings = new SettingsMerger(new DefaultSettings()).merge();
    settings.setLayerCount(board.getLayerCount());
    settings.applyBoardSpecificOptimizations(board);
    settings.setFanoutEnabled(false);
    settings.autorouter.maxPasses = 1;
    settings.autorouter.maxWork = maxWork;
    settings.autorouter.workTreeWeight = treeWeight;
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

  /** The tree nodes {@code r}'s batch loop visits, and r's job work after it. */
  private static long[] run(BatchAutorouter r) {
    long start = TreeWorkMeter.count();
    r.runBatchLoop();
    return new long[] {TreeWorkMeter.count() - start, r.job.workSpent};
  }

  /**
   * Steps alone: each connection's share is counted in steps, so a connection that opens many rooms
   * for few steps spends far more than its share, and the pass's tree work is many times the
   * budget. Priced: each share counts the tree work too, so the pass's work, tree work included,
   * stays within the budget, and its tree work falls with it.
   */
  @Test
  void aPassOfManyShortSearchesKeepsItsTreeWorkWithinTheBudget() {
    long[] stepsOnly = run(prepare(4000L, null));
    assertTrue(stepsOnly[0] > 0, "the routing visits tree nodes");
    long budget = stepsOnly[0] / 20;
    assertTrue(stepsOnly[1] < budget, "steps alone stay far inside the budget: " + stepsOnly[1]);
    long[] priced = run(prepare(budget, 1.0));
    assertTrue(priced[1] <= budget, "the job's work " + priced[1] + " within " + budget);
    assertTrue(priced[1] > 1000, "the job's work counts its tree work");
    assertTrue(
        priced[0] < stepsOnly[0] / 4,
        "tree work " + priced[0] + " held near the budget " + budget + ", not " + stepsOnly[0]);
  }

  /** Unset weight: tree work is not charged, the job's work is as before. */
  @Test
  void withoutATreeWeightTheWorkIsTheSameAsBefore() {
    long[] a = run(prepare(4000L, null));
    long[] b = run(prepare(4000L, 0.0));
    assertEquals(a[1], b[1]);
    assertEquals(a[0], b[0], "deterministic tree work");
  }

  /** Work counted besides the steps (tree work) reaches a step bound with them. */
  @Test
  void otherWorkCountsAgainstAStepBound() {
    long[] other = {0};
    TimeLimit limit = TimeLimit.bounded(1, 10, null, () -> other[0]);
    assertTrue(!limit.limitExceeded());
    other[0] = 9;
    assertTrue(limit.limitExceeded(), "2 steps + 9 other > 10");
    assertTrue(limit.boundExceeded());
  }
}
