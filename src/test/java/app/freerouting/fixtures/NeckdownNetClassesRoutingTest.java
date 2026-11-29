package app.freerouting.fixtures;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.freerouting.autoroute.maze.AutorouteControl;
import app.freerouting.board.facade.RoutingBoard;
import app.freerouting.board.model.items.Item;
import app.freerouting.board.model.items.Pin;
import app.freerouting.board.model.items.Trace;
import app.freerouting.core.RoutingJob;
import app.freerouting.rules.Net;
import app.freerouting.settings.sources.TestingSettings;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@code Neckdown-net-classes-fine-pitch.dsn}: two three-pin parts with 250 um wide pads at 650 um
 * pitch, the middle pin of each joined to a large pad 10 mm away. PWR (class POWER, 1000 um) leaves
 * U1, SIG (class SIGNAL, 300 um) leaves U2, 6 mm below; the outer pins have no net. A 1000 um trace
 * cannot reach U1-2 between its neighbours, so PWR routes only by necking down at its pin; a 300 um
 * trace reaches U2-2 without one.
 *
 * <p>With {@code router.autorouter.neckdown_net_classes=POWER}, PWR necks at its pin and SIG routes
 * exactly as with {@code automatic_neckdown} off.
 */
class NeckdownNetClassesRoutingTest extends RoutingFixtureTest {

  private static final String BOARD = "Neckdown-net-classes-fine-pitch.dsn";

  private RoutingJob route(boolean neckdown, String[] classes) {
    TestingSettings settings = new TestingSettings();
    settings.setOptimizerEnabled(false);
    settings.setFanoutEnabled(false);
    settings.setMaxPasses(10);
    settings.setJobTimeoutString("00:01:00");
    settings.setAutomaticNeckdown(neckdown);
    RoutingJob job = getRoutingJob(BOARD, settings);
    job.routerSettings.autorouter.neckdownNetClasses = classes;
    runRoutingJob(job);
    return job;
  }

  private static Net net(RoutingBoard board, String name) {
    return board.rules.nets.get(name, 1);
  }

  private static List<Trace> traces(RoutingBoard board, String netName) {
    int netNo = net(board, netName).netNumber;
    return board.getTraces().stream().filter(t -> t.containsNet(netNo)).toList();
  }

  /** The net's traces as layer, half width, end corners and length, sorted. */
  private static List<String> geometry(RoutingBoard board, String netName) {
    return traces(board, netName).stream()
        .map(
            t ->
                t.getLayer()
                    + " "
                    + t.getHalfWidth()
                    + " "
                    + t.firstCorner()
                    + " "
                    + t.lastCorner()
                    + " "
                    + Math.round(t.getLength()))
        .sorted()
        .toList();
  }

  private static boolean connected(RoutingBoard board, String netName) {
    int netNo = net(board, netName).netNumber;
    List<Item> pins =
        board.getConnectableItems(netNo).stream().filter(i -> i instanceof Pin).toList();
    return pins.getFirst().getConnectedSet(netNo).containsAll(pins);
  }

  @Test
  void onlyTheListedClassNecksAndTheSignalRoutesAsWithoutNeckdown() {
    RoutingJob off = route(false, null);
    assertTrue(connected(off.board, "SIG"), "SIG routes at its class width");
    assertFalse(connected(off.board, "PWR"), "PWR cannot reach its pin without a neck");

    RoutingJob job = route(true, new String[] {"POWER"});
    assertTrue(connected(job.board, "PWR"), "PWR necks into its pin");
    assertTrue(
        traces(job.board, "PWR").stream().anyMatch(t -> t.getHalfWidth() < 500),
        "PWR has a necked trace at U1-2");
    assertTrue(
        traces(job.board, "PWR").stream().anyMatch(t -> t.getHalfWidth() == 500),
        "PWR keeps its class width away from the pin");
    assertEquals(geometry(off.board, "SIG"), geometry(job.board, "SIG"));
    assertTrue(job.board.rules.netClasses.get("SIGNAL").isNeckdownExcluded);
    assertFalse(job.board.rules.netClasses.get("POWER").isNeckdownExcluded);
    assertFalse(
        AutorouteControl.neckdownAllowed(job.board, net(job.board, "SIG").netNumber),
        "SIG is left out of neck-down");
  }

  @Test
  void anEmptyListNecksEveryNet() {
    RoutingJob job = route(true, new String[0]);
    assertTrue(connected(job.board, "PWR"));
    assertFalse(job.board.rules.netClasses.get("SIGNAL").isNeckdownExcluded);
    assertFalse(job.board.rules.netClasses.get("POWER").isNeckdownExcluded);
  }

  @Test
  void anUnknownNameIsReportedAndNecksNothing() {
    RoutingJob job = route(true, new String[] {"NO_SUCH_CLASS"});
    job.routerSettings.validateAgainstBoard(job.board);
    assertFalse(connected(job.board, "PWR"), "no class is listed, so PWR does not neck");
    assertTrue(
        job.routerSettings.validationWarnings.stream()
            .anyMatch(w -> w.contains("NO_SUCH_CLASS") && w.contains("neckdownNetClasses")));
  }
}
