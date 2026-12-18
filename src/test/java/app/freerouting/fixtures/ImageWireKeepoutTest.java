package app.freerouting.fixtures;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.freerouting.board.facade.RoutingBoard;
import app.freerouting.board.model.items.WireObstacleArea;
import app.freerouting.board.model.structure.FixedState;
import app.freerouting.drc.DesignRulesChecker;
import app.freerouting.geometry.planar.IntPoint;
import app.freerouting.geometry.planar.Polyline;
import app.freerouting.io.BoardReadResult;
import app.freerouting.io.specctra.DsnReader;
import app.freerouting.io.specctra.DsnTestFixtures;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A wire_keepout in a component image (library scope) is read like one in the structure: a trace
 * obstacle that lets vias through. Before, Package.read_scope and Component.read_place_scope knew
 * keepout, via_keepout and place_keepout only and skipped a wire_keepout scope without a word, so
 * the router laid traces straight through such areas (HaslamPCB writes its obstacles as keepouts of
 * one placed image).
 */
class ImageWireKeepoutTest extends RoutingFixtureTest {

  private static final String STRUCTURE_KEEPOUT =
      "(wire_keepout \"\" (polygon B.Cu 0  9000 2000  11000 2000  11000 18000  9000 18000  9000"
          + " 2000))";

  private static String fixture() throws IOException {
    try (InputStream in =
        DsnTestFixtures.openResource("Issue1018-synthetic-via-in-wire-keepout.dsn")) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  /** The fixture with its structure wire_keepout moved into an image placed at the origin. */
  private static String inImage(String side) throws IOException {
    String dsn = fixture();
    assertTrue(dsn.contains(STRUCTURE_KEEPOUT), "fixture changed");
    dsn = dsn.replace(STRUCTURE_KEEPOUT, "");
    dsn =
        dsn.replace(
            "  (placement\n",
            "  (placement\n    (component KO_IMAGE\n      (place KO 0 0 "
                + side
                + " 0 (wire_keepout ko0 (clearance_class default)))\n    )\n");
    String layer = side.equals("front") ? "B.Cu" : "F.Cu"; // a back-side image is mirrored
    dsn =
        dsn.replace(
            "  (library\n",
            "  (library\n    (image KO_IMAGE\n      (wire_keepout ko0 (polygon "
                + layer
                + " 0  9000 2000  11000 2000  11000 18000  9000 18000  9000 2000))\n    )\n");
    return dsn;
  }

  private static RoutingBoard read(String dsn) {
    BoardReadResult result =
        DsnReader.readBoard(
            new ByteArrayInputStream(dsn.getBytes(StandardCharsets.UTF_8)), null, null);
    assertTrue(result instanceof BoardReadResult.Success, "DSN must parse: " + result);
    return (RoutingBoard) ((BoardReadResult.Success) result).board();
  }

  private static List<WireObstacleArea> wireKeepouts(RoutingBoard board) {
    return board.getItems().stream()
        .filter(WireObstacleArea.class::isInstance)
        .map(WireObstacleArea.class::cast)
        .toList();
  }

  @Test
  @DisplayName("an image wire_keepout becomes a trace obstacle on its layer, vias pass")
  void imageWireKeepoutIsATraceObstacle() throws IOException {
    {
      String side = "front";
      RoutingBoard board = read(inImage(side));
      List<WireObstacleArea> areas = wireKeepouts(board);
      assertEquals(1, areas.size(), side + ": one wire keepout from the image");
      WireObstacleArea area = areas.getFirst();
      assertEquals(1, area.firstLayer(), side + ": on B.Cu");
      assertTrue(area.getComponentId() > 0, side + ": it belongs to the placed image");

      // the fixed via of net A inside the area: allowed
      assertEquals(
          0,
          new DesignRulesChecker(board, null).getAllClearanceViolations().size(),
          side + ": a via inside a wire keepout is no violation");

      // a trace across it on B.Cu: a violation
      app.freerouting.rules.Net netA = board.rules.nets.get("A", 1);
      int clClass =
          netA.getNetClass()
              .defaultItemClearanceClasses
              .get(app.freerouting.rules.DefaultItemClearanceClasses.ItemClass.TRACE);
      board.insertTrace(
          new Polyline(new IntPoint[] {new IntPoint(80000, 100000), new IntPoint(120000, 100000)}),
          1,
          750,
          new int[] {netA.netNumber},
          clClass,
          FixedState.USER_FIXED);
      assertFalse(
          new DesignRulesChecker(board, null).getAllClearanceViolations().isEmpty(),
          side + ": a trace through the image's wire keepout is a violation");
    }
  }

  @Test
  @DisplayName("a back-side image's wire_keepout lands on the mirrored layer")
  void backSideImageIsMirrored() throws IOException {
    List<WireObstacleArea> areas = wireKeepouts(read(inImage("back")));
    assertEquals(1, areas.size(), "one wire keepout from the back-side image");
    assertEquals(1, areas.getFirst().firstLayer(), "its F.Cu shape lands on B.Cu");
  }

  @Test
  @DisplayName("the image wire_keepout is the same area as the structure one")
  void imageAndStructureAgree() throws IOException {
    WireObstacleArea fromStructure = wireKeepouts(read(fixture())).getFirst();
    WireObstacleArea fromImage = wireKeepouts(read(inImage("front"))).getFirst();
    assertEquals(
        fromStructure.getArea().boundingBox().toString(),
        fromImage.getArea().boundingBox().toString(),
        "same outline wherever it is declared");
  }
}
