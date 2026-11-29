package app.freerouting.autoroute.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.freerouting.autoroute.AutorouteAttemptResult;
import app.freerouting.autoroute.AutorouteAttemptState;
import app.freerouting.board.facade.RoutingBoard;
import app.freerouting.board.model.items.Pin;
import app.freerouting.board.model.items.Trace;
import app.freerouting.board.model.structure.FixedState;
import app.freerouting.core.StoppableThread;
import app.freerouting.geometry.planar.IntPoint;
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
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * router.autorouter.start_necked_exempt_classes. Net X (class POWER, 400 um) joins A, B and C. A
 * wall with a 600 um gap separates A from B: a 400 um trace with 200 um clearance cannot pass it,
 * the 150 um neck can, so A's connection needs the necked retry. B to C is open. Net Y (class
 * SIGNAL) has two pads in the far corner.
 */
class StartNeckedExemptClassesTest {

  private static final String DSN =
      """
      (pcb startneckexempt (resolution um 1)
        (structure (layer top (type signal))
          (boundary (rect pcb 0 0 20000 10000))
          (keepout (rect top 5800 0 6200 4700))
          (keepout (rect top 5800 5300 6200 10000))
          (via V) (rule (width 400) (clearance 200)))
        (placement (component P (place A 2000 5000 front 0) (place B 10000 5000 front 0)
          (place C 10000 9000 front 0) (place D 15000 1000 front 0) (place E 18000 1000 front 0)))
        (library (image P (pin S 1 0 0)) (padstack S (shape (circle top 800)))
          (padstack V (shape (circle top 600)) (attach off)))
        (network (net X (pins A-1 B-1 C-1)) (net Y (pins D-1 E-1))
          (class POWER X (rule (width 400)))
          (class SIGNAL Y (rule (width 400)))))
      """;

  private record Setup(RoutingBoard board, BatchAutorouter router, int x, int y) {}

  private static Setup prepare(String[] exempt, boolean necktieOnY) {
    BoardReadResult result =
        DsnReader.readBoard(
            new ByteArrayInputStream(DSN.getBytes(StandardCharsets.UTF_8)),
            null,
            null,
            "startneckexempt");
    assertInstanceOf(BoardReadResult.Success.class, result);
    RoutingBoard board = (RoutingBoard) ((BoardReadResult.Success) result).board();
    int x = board.rules.nets.get("X").iterator().next().netNumber;
    int y = board.rules.nets.get("Y").iterator().next().netNumber;
    assertEquals(200, board.rules.getTraceHalfWidth(x, 0));

    if (necktieOnY) {
      // A trace narrower than its class, as a pin tie of an earlier run leaves it.
      assertNotNull(
          board.insertTraceWithoutCleaning(
              new Polyline(
                  new Point[] {(IntPoint) center(board, "D"), (IntPoint) center(board, "E")}),
              0,
              25,
              new int[] {y},
              1,
              FixedState.UNFIXED));
    }

    RouterSettings settings = new SettingsMerger(new DefaultSettings()).merge();
    settings.neckWidthUm = 150.0;
    settings.setLayerCount(board.getLayerCount());
    settings.applyBoardSpecificOptimizations(board);
    settings.autorouter.startNeckedExemptClasses = exempt;
    settings.applyNetClassExclusions(board);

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
    return new Setup(board, router, x, y);
  }

  /** Routes A (needs the neck), then C; returns the half widths of the traces C's search added. */
  private static List<Integer> routeAThenC(Setup s) {
    AutorouteConnectionRouter connection = new AutorouteConnectionRouter(s.router());
    AutorouteAttemptResult first =
        connection.route(pin(s.board(), "A"), s.x(), new TreeSet<>(), new HashMap<>(), 1);
    assertEquals(AutorouteAttemptState.ROUTED, first.state);
    assertTrue(
        xTraces(s).stream().anyMatch(t -> t.getHalfWidth() == 75), "A routes through the neck");
    assertEquals(0, s.router().getStartNeckedRouted() + s.router().getStartNeckedFailed());

    Set<Integer> before = xTraces(s).stream().map(Trace::getId).collect(Collectors.toSet());
    AutorouteAttemptResult second =
        connection.route(pin(s.board(), "C"), s.x(), new TreeSet<>(), new HashMap<>(), 1);
    assertEquals(AutorouteAttemptState.ROUTED, second.state);
    return xTraces(s).stream()
        .filter(t -> !before.contains(t.getId()))
        .map(Trace::getHalfWidth)
        .toList();
  }

  @Test
  void listedNetTriesItsClassWidthAfterANeckedRetry() {
    Setup s = prepare(new String[] {"POWER"}, false);
    assertTrue(s.board().rules.netClasses.get("POWER").isStartNeckedExempt);
    List<Integer> added = routeAThenC(s);

    assertFalse(s.router().getNeckedRouteNets().contains(s.x()));
    assertEquals(0, s.router().getStartNeckedRouted() + s.router().getStartNeckedFailed());
    assertTrue(added.contains(200), "C routes at the class width: " + added);
  }

  @Test
  void unlistedNetStillStartsNecked() {
    Setup s = prepare(new String[] {"SIGNAL"}, false);
    assertFalse(s.board().rules.netClasses.get("POWER").isStartNeckedExempt);
    List<Integer> added = routeAThenC(s);

    assertTrue(s.router().getNeckedRouteNets().contains(s.x()));
    assertEquals(1, s.router().getStartNeckedRouted());
    assertFalse(added.isEmpty());
    assertFalse(added.contains(200), "C starts necked: " + added);
  }

  @Test
  void loopStartSeedsOnlyUnlistedNets() {
    Setup none = prepare(new String[0], true);
    assertTrue(none.router().getNeckedRouteNets().contains(none.y()));
    Setup unlisted = prepare(new String[] {"POWER"}, true);
    assertTrue(unlisted.router().getNeckedRouteNets().contains(unlisted.y()));
    Setup listed = prepare(new String[] {"SIGNAL"}, true);
    assertFalse(listed.router().getNeckedRouteNets().contains(listed.y()));
  }

  private static List<Trace> xTraces(Setup s) {
    return s.board().getTraces().stream().filter(t -> t.containsNet(s.x())).toList();
  }

  private static Pin pin(RoutingBoard board, String component) {
    return board.getPins().stream()
        .filter(p -> component.equals(board.components.get(p.getComponentId()).name))
        .findFirst()
        .orElseThrow();
  }

  private static Point center(RoutingBoard board, String component) {
    return pin(board, component).getCenter();
  }
}
