package app.freerouting.fixtures;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.freerouting.board.facade.RoutingBoard;
import app.freerouting.board.model.items.Trace;
import app.freerouting.core.RoutingJob;
import app.freerouting.rules.Net;
import app.freerouting.settings.sources.TestingSettings;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@code Neck-rewiden-channel.dsn}: net PWR (class width 1000 um) joins two 1.2 mm pads 14 mm apart
 * through a wall of no-net copper across the board, with a 400 um long, 1000 um wide slot in the
 * middle. With 200 um clearance at most a 600 um trace fits the slot, and no pin is near it to neck
 * down to, so the connection routes only by the necked retry (at {@code neck_width_um} = 300 um).
 * Without {@code router.autorouter.neck_rewiden} it keeps 300 um over its whole length; with it, it
 * is widened back to 1000 um outside the slot.
 */
class NeckRewidenRoutingTest extends RoutingFixtureTest {

  private static final String BOARD = "Neck-rewiden-channel.dsn";

  /** Routes with the default (non-strict) DRC, so the necked retry runs as in a plain job. */
  private RoutingJob route(boolean rewiden, String steps) {
    TestingSettings settings = new TestingSettings();
    settings.setOptimizerEnabled(false);
    settings.setFanoutEnabled(false);
    settings.setNeckWidthUm(300);
    RoutingJob job = getRoutingJob(BOARD, settings);
    job.routerSettings.autorouter.neckRewiden = rewiden;
    job.routerSettings.autorouter.neckSteps = steps;
    runRoutingJob(job);
    return job;
  }

  private static List<Trace> pwrTraces(RoutingBoard board) {
    Net net = board.rules.nets.get("PWR", 1);
    return board.getTraces().stream().filter(t -> t.containsNet(net.netNumber)).toList();
  }

  private static double share(RoutingBoard board, double minWidthUm) {
    double total = 0;
    double wide = 0;
    for (Trace t : pwrTraces(board)) {
      total += t.getLength();
      if (2 * t.getHalfWidth() >= minWidthUm) {
        wide += t.getLength();
      }
    }
    return wide / total;
  }

  @Test
  void withoutRewidenTheConnectionKeepsTheNeck() {
    RoutingJob job = route(false, "");
    assertRoutingResult(job, BOARD).maxIncompleteConnections(0).exactClearanceViolations(0).check();
    for (Trace t : pwrTraces(job.board)) {
      assertEquals(150, t.getHalfWidth());
    }
  }

  @Test
  void rewidenPutsMostOfTheLengthAtClassWidth() {
    RoutingJob job = route(true, "");
    assertRoutingResult(job, BOARD).maxIncompleteConnections(0).exactClearanceViolations(0).check();
    // 12.6 of the 14 mm are at 1000 um; the 1.4 mm through the slot at 500 um (half the class).
    double share = share(job.board, 1000);
    assertTrue(share > 0.85, "class-width share of the PWR length: " + share);
    for (Trace t : pwrTraces(job.board)) {
      assertTrue(t.getHalfWidth() >= 250, "the slot takes half the class width, not the neck");
    }
  }

  @Test
  void neckStepKeepsTheChannelAtHalfTheClassWidth() {
    RoutingJob job = route(false, "0.5");
    assertRoutingResult(job, BOARD).maxIncompleteConnections(0).exactClearanceViolations(0).check();
    for (Trace t : pwrTraces(job.board)) {
      assertEquals(250, t.getHalfWidth());
    }
  }
}
