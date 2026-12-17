package app.freerouting.autoroute.maze;

import app.freerouting.board.facade.RoutingBoard;
import app.freerouting.board.model.items.ConductionArea;
import app.freerouting.board.model.items.Item;
import app.freerouting.board.model.items.Pin;
import app.freerouting.board.model.structure.Unit;
import app.freerouting.core.library.Padstack;
import app.freerouting.geometry.planar.ConvexShape;
import app.freerouting.geometry.planar.Point;
import app.freerouting.logger.FRLogger;
import app.freerouting.rules.Net;
import app.freerouting.rules.NetClass;
import app.freerouting.rules.ViaInfo;
import app.freerouting.rules.ViaRule;
import app.freerouting.settings.RouterSettings;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/** Structure for controlling the autoroute algorithm. */
public class AutorouteControl {

  public final RouterSettings settings;

  /** The horizontal and vertical trace costs on each layer. */
  public final ExpansionCostFactor[] traceCosts;

  public final double[] bendCosts;
  public final boolean withNeckdown;

  /**
   * The narrowest trace half width any neckdown may use, including necks derived from pad widths:
   * {@link #neckHalfWidth} (0: no limit).
   */
  public final int minNeckdownHalfWidth;

  /** Defines for each layer, if it may be used for routing. */
  public final boolean[] layerActive;

  public final int layerCount;

  /** The currently used trace half widths in the autoroute algorithm on each layer. */
  public final int[] traceHalfWidth;

  /**
   * The currently used compensated trace half widths in the autoroute algorithm on each layer.
   * Equal to traceHalfWidth if no clearance compensation is used.
   */
  public final int[] compensatedTraceHalfWidth;

  /**
   * HaslamPCB neck corridor: when set, the maze search expands only through doors and rooms wide
   * enough for these (compensated) half widths, except within {@link #corridorFreeRadius} of
   * {@link #corridorFreeCenters}, while the path is laid out at {@link #traceHalfWidth}. A necked
   * retry then follows a route the class width fits beyond the pins (null: off).
   */
  public int[] corridorHalfWidth;

  public app.freerouting.geometry.planar.FloatPoint[] corridorFreeCenters;
  public double corridorFreeRadius;

  /** Whether the corridor width applies at point p (outside every corridor-free circle). */
  public boolean corridorAppliesAt(app.freerouting.geometry.planar.FloatPoint p) {
    if (corridorHalfWidth == null) {
      return false;
    }
    if (corridorFreeCenters != null) {
      for (app.freerouting.geometry.planar.FloatPoint c : corridorFreeCenters) {
        if (c.distance(p) < corridorFreeRadius) {
          return false;
        }
      }
    }
    return true;
  }

  /**
   * The clearance offset for traces in free-space expansion rooms on each layer. This accounts for
   * compensated trace half-width, search tolerance, and the insertion clearance safety margin so
   * that planned corners stay outside insertion's forbidden envelope.
   */
  public final int[] traceClearanceOffset;

  public final double[] viaRadii;

  /** The additional costs to min_normal via_cost for inserting a via between 2 layers. */
  public final ViaCost[] addViaCosts;

  /** The currently used clearance class for traces in the autoroute algorithm. */
  public int traceClearanceClassIndex;

  /** True, if layer change by inserting of vias is allowed. */
  public boolean viasAllowed;

  /** True, if vias may drill to the pad of SMD pins. */
  public boolean attachSmdAllowed;

  /** True, if vias may sit directly in SMD pads of their own net. */
  public final boolean viaInPad;

  /** True, if vias may touch SMD pads of their own net with drill hole outside. */
  public final boolean viaTouchingPad;

  /**
   * True, if free pieces containing SMD pads also offer their centre of gravity as via candidate.
   */
  public final boolean centreOfGravityViaCandidate;

  /** Extra cost for fanout vias inside own-net pad clearance. */
  public final double fanoutViaPadGap;

  /** The minimum cost value of all normal vias. */
  public double minNormalViaCost;

  public boolean ripupAllowed;
  public int ripupCosts;
  public int ripupPassNo;

  /**
   * Nets whose traces and vias this search may not rip: the routed net was moved aside for them in
   * an earlier pass (see the batch autorouter's rip-up memory). Empty by default.
   */
  public Set<Integer> netsNotToRip = Collections.emptySet();

  /** If true, the autoroute algorithm completes after the first drill. */
  public boolean isFanout;

  /**
   * If false, the pours of the net (conduction areas without a component) are no target of the
   * search: the connection has to reach the copper of the destination set, because the fill of the
   * pour does not join the start set to it. Every other item of the net is a target.
   */
  public boolean poursAreTargets = true;

  /** Source pin name for targeted fanout diagnostics. */
  public String fanoutStartPinName;

  /** Source pin center for targeted fanout diagnostics. */
  public Point fanoutStartPinCenter;

  /** Source pin layer for targeted fanout diagnostics and limits. */
  public int fanoutStartPinLayer = -1;

  /** Erik Gavriluk (freerouting.net): retry a failed fanout escape without the distance window. */
  public boolean ignoreEscapeWindow;

  /** Normally true, if the autorouter contains no fanout pass. */
  public boolean removeUnconnectedVias;

  /** The possible (partial) vias, which can be used by the autorouter. */
  public ViaRule viaRule;

  /** The currently used net number in the autoroute algorithm. */
  public int netNumber;

  /** The currently used clearance class for vias in the autoroute algorithm. */
  public int viaClearanceClass;

  /** The array of possible via ranges used by the autorouter. */
  public ViaMask[] viaInfos;

  /** The lower bound for the first layer of vias. */
  public int viaLowerBound;

  /** The upper bound for the last layer of vias. */
  public int viaUpperBound;

  public double maxViaRadius;

  /** The width of the region around changed traces, where traces are pulled tight. */
  public int tidyRegionWidth;

  /** The pull tight accuracy of traces. */
  public int pullTightAccuracy;

  /** The maximum recursion depth for shoving traces. */
  public int maxShoveTraceRecursionDepth;

  /** The maximum recursion depth for shoving obstacles. */
  public int maxShoveViaRecursionDepth;

  /** The maximum recursion depth for traces springing over obstacles. */
  public int maxSpringOverRecursionDepth;

  /** The minimal cost value of all cheap vias. */
  public double minCheapViaCost;

  /** Creates a new instance of AutorouteControl for the input net. */
  public AutorouteControl(RoutingBoard board, int netNumber, RouterSettings settings) {
    this(board, settings, settings.getTraceCosts());
    initNet(netNumber, board, settings.getViaCosts());
  }

  /** Creates a new instance of AutorouteControl for the input net. */
  public AutorouteControl(
      RoutingBoard board,
      int netNumber,
      RouterSettings settings,
      int viaCosts,
      ExpansionCostFactor[] traceCosts) {
    this(board, settings, traceCosts);
    initNet(netNumber, board, viaCosts);
  }

  /** Creates a new instance of AutorouteControl. */
  private AutorouteControl(
      RoutingBoard board, RouterSettings settings, ExpansionCostFactor[] traceCosts) {
    this.settings = settings;
    this.viaInPad =
        settings != null
            && settings.autorouter != null
            && Boolean.TRUE.equals(settings.autorouter.viaInPad);
    this.viaTouchingPad =
        settings != null
            && settings.autorouter != null
            && Boolean.TRUE.equals(settings.autorouter.viaTouchingPad);
    this.fanoutViaPadGap =
        (settings != null
                && settings.autorouter != null
                && settings.autorouter.fanoutViaPadGap != null)
            ? Math.max(0, settings.autorouter.fanoutViaPadGap)
            : 0;
    this.centreOfGravityViaCandidate =
        (settings != null
                && settings.autorouter != null
                && settings.autorouter.viaCentreOfGravity != null)
            ? settings.autorouter.viaCentreOfGravity
            : !viaInPad;
    layerCount = board.getLayerCount();
    traceHalfWidth = new int[layerCount];
    compensatedTraceHalfWidth = new int[layerCount];
    traceClearanceOffset = new int[layerCount];
    layerActive = new boolean[layerCount];
    viasAllowed = settings.getViasAllowed();
    viaRadii = new double[layerCount];
    addViaCosts = new ViaCost[layerCount];
    this.bendCosts = new double[layerCount];
    for (int i = 0; i < layerCount; i++) {
      this.bendCosts[i] = settings.getBendCost(i);
    }

    for (int i = 0; i < layerCount; i++) {
      addViaCosts[i] = new ViaCost(layerCount);
      boolean activeSetting = settings.getLayerActive(i);
      if (!board.layerStructure.layers[i].isSignal && activeSetting) {
        FRLogger.warn(
            "Layer '"
                + board.layerStructure.layers[i].name
                + "' is a dedicated power plane and cannot be routed. "
                + "Forcing active state to false.");
        layerActive[i] = false;
      } else {
        layerActive[i] = activeSetting;
      }
    }
    isFanout = false;
    fanoutStartPinName = null;
    fanoutStartPinCenter = null;
    fanoutStartPinLayer = -1;
    removeUnconnectedVias = true;
    withNeckdown = settings.getAutomaticNeckdown();
    minNeckdownHalfWidth = neckHalfWidth(board, settings);
    tidyRegionWidth = Integer.MAX_VALUE;
    pullTightAccuracy = 500;
    maxShoveTraceRecursionDepth = 20;
    maxShoveViaRecursionDepth = 8;
    maxSpringOverRecursionDepth = 8;
    for (int i = 0; i < layerCount; i++) {
      for (int j = 0; j < layerCount; j++) {
        addViaCosts[i].toLayer[j] = 0;
      }
    }
    this.traceCosts = traceCosts;
    attachSmdAllowed = false;
    viaLowerBound = 0;
    viaUpperBound = layerCount;

    ripupAllowed = false;
    ripupCosts = 1000;
    ripupPassNo = 1;
  }

  /**
   * Whether a via of {@code viaInfo} may share copper with SMD pads of its own net: the via rule's
   * flag, or with {@code viaInPad} / {@code viaTouchingPad} the forced {@code attachSmdAllowed} as
   * well.
   */
  public boolean viaAttachAllowed(ViaInfo viaInfo) {
    return viaInfo.attachSmdAllowed() || ((viaInPad || viaTouchingPad) && this.attachSmdAllowed);
  }

  /**
   * Whether a via of {@code viaInfo} may have its drill hole at {@code location}: always, except
   * under {@code viaTouchingPad} alone, where the hole must stay outside the own-net SMD pads it
   * overlaps.
   */
  public boolean viaHoleAllowed(
      RoutingBoard board, ViaInfo viaInfo, Point location, int[] netNumbers) {
    return !viaTouchingPad
        || viaInPad
        || viaInfo.attachSmdAllowed()
        || !app.freerouting.board.actions.ForcedViaInserter.holeInSmdPad(
            board, viaInfo.getPadstack(), location, netNumbers);
  }

  private static boolean isPureSmdNet(RoutingBoard board, int netNumber) {
    Collection<Item> netItems = board.getConnectableItems(netNumber);
    if (netItems.isEmpty()) {
      return false;
    }

    for (Item item : netItems) {
      if (!(item instanceof Pin pin) || pin.firstLayer() != pin.lastLayer()) {
        return false;
      }
    }

    return true;
  }

  private static boolean hasSmdPin(RoutingBoard board, int netNumber) {
    Collection<Item> netItems = board.getConnectableItems(netNumber);
    for (Item item : netItems) {
      if (item instanceof Pin pin && pin.firstLayer() == pin.lastLayer()) {
        return true;
      }
    }
    return false;
  }

  private void initNet(int netNumber, RoutingBoard board, int viaCosts) {
    this.netNumber = netNumber;
    Net currentNet = board.rules.nets.get(netNumber);
    NetClass currentNetClass;
    if (currentNet != null) {
      currentNetClass = currentNet.getNetClass();
      traceClearanceClassIndex = currentNetClass.getTraceClearanceClass();
      viaRule = currentNetClass.getViaRule();
    } else {
      traceClearanceClassIndex = 1;
      viaRule = board.rules.viaRules.firstElement();
      currentNetClass = null;
    }
    for (int i = 0; i < layerCount; i++) {
      if (netNumber > 0) {
        traceHalfWidth[i] = board.rules.getTraceHalfWidth(netNumber, i);
      } else {
        traceHalfWidth[i] = board.rules.getTraceHalfWidth(1, i);
      }
      compensatedTraceHalfWidth[i] =
          traceHalfWidth[i]
              + board.rules.clearanceMatrix.clearanceCompensationValue(traceClearanceClassIndex, i);
      int safetyMargin =
          board.rules.clearanceMatrix.getValue(
                  traceClearanceClassIndex, traceClearanceClassIndex, i, true)
              - board.rules.clearanceMatrix.getValue(
                  traceClearanceClassIndex, traceClearanceClassIndex, i, false);
      traceClearanceOffset[i] =
          compensatedTraceHalfWidth[i] + AutorouteEngine.TRACE_WIDTH_TOLERANCE + safetyMargin;
      if (currentNetClass != null && !currentNetClass.isActiveRoutingLayer(i)) {
        layerActive[i] = false;
      }
    }
    rebuildViaInfo(board, viaCosts, netNumber);
  }

  /**
   * Returns the width-safe clearance offset for traces on the specified layer in free-space
   * expansion rooms.
   */
  public int getTraceClearanceOffset(int layer) {
    if (layer < 0 || layer >= layerCount) {
      return 0;
    }
    return traceClearanceOffset[layer];
  }

  /** Recomputes the trace clearance offset for the specified layer against the given board. */
  public void updateTraceClearanceOffset(int layer, RoutingBoard board) {
    if (layer >= 0 && layer < layerCount && board != null && board.rules != null) {
      int safetyMargin =
          board.rules.clearanceMatrix.getValue(
                  traceClearanceClassIndex, traceClearanceClassIndex, layer, true)
              - board.rules.clearanceMatrix.getValue(
                  traceClearanceClassIndex, traceClearanceClassIndex, layer, false);
      traceClearanceOffset[layer] =
          compensatedTraceHalfWidth[layer] + AutorouteEngine.TRACE_WIDTH_TOLERANCE + safetyMargin;
    }
  }

  /** Rebuilds via info masks and costs for the specified board, via costs, and net. */
  public void rebuildViaInfo(RoutingBoard board, int viaCosts, int netNumber) {
    if (viaRule.viaCount() > 0) {
      this.viaClearanceClass = viaRule.getVia(0).getClearanceClassIndex();
    } else {
      this.viaClearanceClass = 1;
    }
    this.viaInfos = new ViaMask[viaRule.viaCount()];
    this.attachSmdAllowed = false;
    for (int i = 0; i < viaRule.viaCount(); i++) {
      ViaInfo currentVia = viaRule.getVia(i);
      if (currentVia.attachSmdAllowed()) {
        this.attachSmdAllowed = true;
      }
      Padstack currentViaPadstack = currentVia.getPadstack();
      int fromLayer = currentViaPadstack.fromLayer();
      int toLayer = currentViaPadstack.toLayer();
      for (int j = fromLayer; j <= toLayer; j++) {
        ConvexShape currentShape = currentViaPadstack.getShape(j);
        double currentRadius;
        if (currentShape != null) {
          currentRadius = 0.5 * currentShape.maxWidth();
        } else {
          currentRadius = 0;
        }
        this.viaRadii[j] = Math.max(this.viaRadii[j], currentRadius);
      }
      viaInfos[i] = new ViaMask(fromLayer, toLayer, currentVia.attachSmdAllowed());
    }

    boolean pureSmdNet = isPureSmdNet(board, netNumber);
    boolean hasSmd = hasSmdPin(board, netNumber);
    if (!this.attachSmdAllowed && layerCount > 1 && hasSmd) {
      // Nets containing SMD pins on multi-layer boards must be able to escape congested
      // component pads via layer transitions, even if the DSN marks padstacks as attach-off
      // or the net also connects to through-hole pins. This only relaxes the routing gate
      // for same-net fanout/escape; cross-net DRC remains governed by the padstack's attach flag.
      this.attachSmdAllowed = true;
      for (int i = 0; i < this.viaInfos.length; i++) {
        this.viaInfos[i] = new ViaMask(this.viaInfos[i].fromLayer, this.viaInfos[i].toLayer, true);
      }
    }

    for (int j = 0; j < this.layerCount; j++) {
      this.viaRadii[j] = Math.max(this.viaRadii[j], traceHalfWidth[j]);
      this.maxViaRadius = Math.max(this.maxViaRadius, this.viaRadii[j]);
    }
    double viaCostFactor = this.maxViaRadius;
    viaCostFactor = Math.max(viaCostFactor, 1);
    if (pureSmdNet) {
      // Pure SMD boards need a much cheaper via escape to avoid exhausting the local pad channel
      // before the search commits to a layer change.
      double factor =
          this.settings != null
                  && this.settings.autorouter != null
                  && this.settings.autorouter.smdNetViaCostFactor != null
              ? this.settings.autorouter.smdNetViaCostFactor
              : 0.1;
      viaCostFactor *= factor;
    }
    minNormalViaCost = viaCosts * viaCostFactor;
    minCheapViaCost = 0.8 * minNormalViaCost;
    applySignalLayerViaSurcharge(board, viaCosts, netNumber, viaCostFactor);
  }

  /**
   * Distinguishes the two kinds of vias of a plane net. A via that drops from a signal layer into a
   * plane of the net costs {@code settings.getPlaneViaCosts()}, while a via between two signal
   * layers costs {@code settings.getViaCosts()}. The base via cost is set to the cheaper of the two
   * so that the destination distance stays an admissible lower bound, and the difference is charged
   * through {@link #addViaCosts} on the more expensive layer pairs.
   */
  private void applySignalLayerViaSurcharge(
      RoutingBoard board, int viaCosts, int netNumber, double viaCostFactor) {
    for (int i = 0; i < layerCount; i++) {
      Arrays.fill(addViaCosts[i].toLayer, 0);
    }
    if (settings == null || netNumber <= 0) {
      return;
    }
    boolean[] planeLayer = new boolean[layerCount];
    boolean anyPlane = false;
    for (ConductionArea area : board.getConductionAreas()) {
      int layer = area.getLayer();
      if (layer >= 0
          && layer < layerCount
          && !board.layerStructure.layers[layer].isSignal
          && area.containsNet(netNumber)) {
        planeLayer[layer] = true;
        anyPlane = true;
      }
    }
    if (!anyPlane) {
      return;
    }
    Net net =
        board.rules != null && board.rules.nets != null ? board.rules.nets.get(netNumber) : null;
    boolean routedFirst = net != null && net.isRoutedFirst();
    int signalCost = routedFirst ? settings.getPriorityViaCosts() : settings.getViaCosts();
    int planeCost = settings.getPlaneViaCosts();
    int baseCost = Math.min(signalCost, planeCost);
    minNormalViaCost = baseCost * viaCostFactor;
    minCheapViaCost = 0.8 * minNormalViaCost;

    int signalSurcharge = (int) Math.round((signalCost - baseCost) * viaCostFactor);
    int planeSurcharge = (int) Math.round((planeCost - baseCost) * viaCostFactor);

    for (int i = 0; i < layerCount; i++) {
      for (int j = 0; j < layerCount; j++) {
        if (i != j) {
          boolean touchesPlane = planeLayer[i] || planeLayer[j];
          addViaCosts[i].toLayer[j] = touchesPlane ? planeSurcharge : signalSurcharge;
        }
      }
    }
  }

  /** Horizontal and vertical costs for traces on a board layer. */
  public record ExpansionCostFactor(double horizontal, double vertical) {}

  /** Array of via costs from one layer to the other layers. */
  static final class ViaCost {

    public int[] toLayer;

    private ViaCost(int layerCount) {
      toLayer = new int[layerCount];
    }
  }

  static class ViaMask {

    final int fromLayer;
    final int toLayer;
    final boolean attachSmdAllowed;

    ViaMask(int fromLayer, int toLayer, boolean attachSmdAllowed) {
      this.fromLayer = fromLayer;
      this.toLayer = toLayer;
      this.attachSmdAllowed = attachSmdAllowed;
    }
  }

  /**
   * Returns the user's {@code neck_width_um} as a trace half width in board units (clamped to at
   * least {@link app.freerouting.rules.BoardRules#getMinAllowedTraceHalfWidth()}), or the minimum
   * allowed trace half width ({@code min_trace_width_um}, 0 when unset) when {@code neck_width_um}
   * is not set. No automatic narrowing may go below this width.
   */
  public static int neckHalfWidth(RoutingBoard board, RouterSettings settings) {
    double neckWidthUm = settings.getNeckWidthUm();
    if (neckWidthUm <= 0) {
      return board.rules.getMinAllowedTraceHalfWidth();
    }
    int neckWidth = (int) Math.round(board.communication.physicalToBoard(neckWidthUm, Unit.UM));
    return Math.max(Math.max(1, neckWidth / 2), board.rules.getMinAllowedTraceHalfWidth());
  }

  /**
   * HaslamPCB: the trace half width, in board units, at which a connection of net {@code netNo}
   * that failed at its class width is retried before the neck width: the net's entry in {@code
   * autorouter.retry_net_widths_um} (the width its current needs), at least the minimum allowed
   * trace half width; 0 when the net has no entry.
   */
  public static int retryNeedHalfWidth(RoutingBoard board, RouterSettings settings, int netNo) {
    if (board == null
        || settings == null
        || settings.autorouter == null
        || settings.autorouter.retryNetWidthsUm == null
        || settings.autorouter.retryNetWidthsUm.isBlank()) {
      return 0;
    }
    Net net = board.rules.nets.get(netNo);
    if (net == null) {
      return 0;
    }
    Double um = retryWidths(settings.autorouter.retryNetWidthsUm).get(net.name);
    if (um == null || um <= 0) {
      return 0;
    }
    int width = (int) Math.round(board.communication.physicalToBoard(um, Unit.UM));
    return Math.max(Math.max(1, width / 2), board.rules.getMinAllowedTraceHalfWidth());
  }

  /** The width (um) listed for net {@code netName} in a {@code net:um,net:um} list, else 0. */
  public static double retryWidthUm(String list, String netName) {
    Double um = retryWidths(list).get(netName);
    return um != null ? um : 0;
  }

  private record ParsedWidths(String list, Map<String, Double> widths) {}

  private static volatile ParsedWidths parsed = new ParsedWidths("", Map.of());

  /** {net name: um} of a {@code net:um,...} list (names percent-decoded; bad entries left out), cached. */
  static Map<String, Double> retryWidths(String list) {
    if (list == null) {
      return Map.of();
    }
    ParsedWidths p = parsed;
    if (list.equals(p.list())) {
      return p.widths();
    }
    Map<String, Double> out = new java.util.HashMap<>();
    for (String entry : list.split(",")) {
      int colon = entry.lastIndexOf(':');
      if (colon <= 0) {
        continue;
      }
      try {
        double um = Double.parseDouble(entry.substring(colon + 1).trim());
        if (um > 0) {
          out.put(decode(entry.substring(0, colon).trim()), um);
        }
      } catch (NumberFormatException e) {
        // left out
      }
    }
    Map<String, Double> frozen = Map.copyOf(out);
    parsed = new ParsedWidths(list, frozen);
    return frozen;
  }

  private static String decode(String s) {
    return s.replace("%2C", ",").replace("%3A", ":").replace("%25", "%");
  }

  /** The automatic neck half width per board, computed once: pins and net classes do not change. */
  private static final Map<RoutingBoard, Integer> AUTOMATIC_NECK_HALF_WIDTH =
      Collections.synchronizedMap(new WeakHashMap<>());

  /**
   * Returns the trace half width, in board units, at which a connection that failed at its class
   * width is retried, or 0 when necked retries are off. That is the user's {@code neck_width_um}
   * when set; otherwise, with {@code automatic_neckdown} on and {@code neck_width_um} not negative,
   * the {@linkplain #automaticNeckHalfWidth automatic neck width} of the board.
   */
  public static int retryNeckHalfWidth(RoutingBoard board, RouterSettings settings) {
    if (settings.getNeckWidthUm() > 0) {
      return neckHalfWidth(board, settings);
    }
    if (!settings.isAutomaticNeckWidth() || board == null) {
      return 0;
    }
    return AUTOMATIC_NECK_HALF_WIDTH.computeIfAbsent(
        board, AutorouteControl::automaticNeckHalfWidth);
  }

  /**
   * The neck for boards whose net classes are wider than the SMD pads they have to leave: a trace
   * at class width cannot get out between the neighbouring pads of a fine-pitch part. Returns two
   * thirds of the narrowest such pad (so the necked trace leaves the pad with room on both sides),
   * at least the minimum allowed trace half width, or 0 when no SMD pad is narrower than its class
   * width; such boards route exactly as without the automatic neck.
   */
  static int automaticNeckHalfWidth(RoutingBoard board) {
    int narrowest = Integer.MAX_VALUE;
    for (Pin pin : board.getPins()) {
      if (pin.firstLayer() != pin.lastLayer()) {
        continue;
      }
      int layer = pin.firstLayer();
      double padWidth = pin.getMinWidth(layer);
      if (padWidth <= 0) {
        continue;
      }
      int padHalfWidth = (int) (0.5 * padWidth);
      for (int i = 0; i < pin.netCount(); i++) {
        int netNo = pin.getNetNumber(i);
        if (netNo <= 0 || board.rules.nets.get(netNo) == null) {
          continue;
        }
        if (board.rules.getTraceHalfWidth(netNo, layer) > padHalfWidth) {
          narrowest = Math.min(narrowest, padHalfWidth);
        }
      }
    }
    if (narrowest == Integer.MAX_VALUE) {
      return 0;
    }
    return Math.max(Math.max(1, narrowest * 2 / 3), board.rules.getMinAllowedTraceHalfWidth());
  }
}
