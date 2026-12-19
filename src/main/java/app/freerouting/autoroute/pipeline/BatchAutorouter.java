package app.freerouting.autoroute.pipeline;

import app.freerouting.autoroute.AutorouteAttemptResult;
import app.freerouting.autoroute.AutorouteAttemptState;
import app.freerouting.autoroute.maze.AutorouteControl;
import app.freerouting.board.facade.RoutingBoard;
import app.freerouting.board.model.items.ConductionArea;
import app.freerouting.board.model.items.Connectable;
import app.freerouting.board.model.items.DrillItem;
import app.freerouting.board.model.items.Item;
import app.freerouting.board.model.items.Pin;
import app.freerouting.board.model.items.Trace;
import app.freerouting.board.model.items.Via;
import app.freerouting.core.RoutingJob;
import app.freerouting.core.StoppableThread;
import app.freerouting.core.results.RoutingResultManifest;
import app.freerouting.core.scoring.BoardStatistics;
import app.freerouting.datastructures.UndoableObjects;
import app.freerouting.drc.PlaneFillConnectivity;
import app.freerouting.geometry.planar.FloatLine;
import app.freerouting.geometry.planar.Point;
import app.freerouting.logger.FRLogger;
import app.freerouting.rules.Net;
import app.freerouting.settings.RouterSettings;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;

/** Handles the sequencing of the auto-router passes. */
public final class BatchAutorouter extends NamedAlgorithm {

  // How often the pass loop goes back to one history board at most: the budget it always had,
  // when the limit was 3 and compared with <=.
  static final int MAX_RESTORES_OF_A_BOARD = 4;
  static final int TIME_LIMIT_TO_PREVENT_ENDLESS_LOOP = 1000;
  // The minimum number of passes to complete the board, unless all items are
  // routed
  static final int STOP_AT_PASS_MINIMUM = 8;
  // The modulo of the pass number to check if the improvements were so small that
  // process should stop despite not all items are routed
  static final int STOP_AT_PASS_MODULO = 4;
  // Number of consecutive passes with no meaningful score improvement before
  // aborting (prevents endless looping when items cannot be routed)
  static final int STAGNATION_PASS_LIMIT = 10;
  // Number of no-improvement passes before attempting a one-time fanout-tail cleanup.
  static final int FANOUT_RECOVERY_STAGNATION_PASSES = 3;
  // Last-mile rip-up: when only a few connections remain, remove foreign traces and vias
  // that cross those airlines so the next passes can escape a local blockage.
  static final int LAST_MILE_INCOMPLETE_LIMIT = 8;
  static final int LAST_MILE_STAGNATION_PASSES = 3;
  static final int LAST_MILE_MAX_ATTEMPTS = 2;
  // Progress statistics are informational only; avoid rebuilding the expensive snapshot for
  // every item while keeping the GUI reasonably current on large boards.
  static final int PROGRESS_STATISTICS_ITEM_INTERVAL = 10;
  // Minimum score gain (on the 0–1000 normalized scale) that counts as a
  // meaningful improvement; gains smaller than this are treated as stagnation.
  static final float STAGNATION_SCORE_THRESHOLD = 0.5F;
  private static final boolean BENCHMARK_PROFILE_ENABLED =
      Boolean.getBoolean("freerouting.benchmark.profile");
  private static final boolean BENCHMARK_RETAIN_AUTOROUTE_DATABASE =
      Boolean.getBoolean("freerouting.benchmark.retain_autoroute_database");

  final boolean removeUnconnectedVias;
  final boolean preferredDirections;
  final AutorouteControl.ExpansionCostFactor[] traceCosts;
  final boolean retainAutorouteDatabase;
  final int startRipupCosts;
  final int tracePullTightAccuracy;
  // Reusable collections to reduce memory churn (thread-safe as each thread has
  // its own BatchAutorouter instance)
  private final List<Item> reusableAutorouteItemList = new ArrayList<>();
  private final List<Item> reusablePlaneItemList = new ArrayList<>();
  private final List<Item> reusableSignalItemList = new ArrayList<>();
  private final Set<Item> reusableHandledItems = new TreeSet<>();
  private final AutorouteConnectionRouter connectionRouter;
  private final AutoroutePassRunner passRunner;
  private final AutorouteBatchLoop batchLoop;

  /** Which net ripped which during this stage, so a moved net does not take its space back. */
  final RipupMemory ripupMemory = new RipupMemory();

  /** Nets of the priority net classes, in net order; null until first asked. */
  private SortedSet<Integer> routedFirstNets;

  /**
   * Nets whose traces and vias {@code netNo} may not rip: those the rip-up memory keeps it away
   * from, and, for a net outside the priority net classes, every net of those classes.
   */
  Set<Integer> netsNotToRipFor(int netNo) {
    if (routedFirstNets == null) {
      routedFirstNets = new TreeSet<>();
      for (int i = 1; i <= board.rules.nets.maxNetNumber(); i++) {
        Net net = board.rules.nets.get(i);
        if (net != null && net.isRoutedFirst()) {
          routedFirstNets.add(i);
        }
      }
    }
    Set<Integer> remembered = ripupMemory.netsNotToRip(netNo);
    if (routedFirstNets.isEmpty()) {
      return remembered;
    }
    SortedSet<Integer> result = new TreeSet<>(remembered);
    result.addAll(routedFirstNets);
    return result;
  }

  protected RoutingJob job;
  int totalItemsRouted;
  boolean fanoutTimedOut;

  /** Time when the routing session started. */
  Random random;

  /** Used to draw the airline of the current routed incomplete. */
  FloatLine airLine;

  /** Initial number of unrouted nets at the start of the routing session. */
  int initialUnroutedCount;

  /** Time when the routing session started. */
  Instant sessionStartTime;

  long lastBoardUpdateTimestamp;
  boolean isOptimizerAutorouter;

  /** Nets whose open connections this router does not try to route. */
  Set<Integer> netsLeftUnrouted = Set.of();

  long profileItemSelectionNanos;
  long profileIntermediateStatisticsNanos;
  long profileBoardStatisticsNanos;
  long profileIncompleteDrcNanos;
  long profileAutorouteItemNanos;
  long profileMazeSearchNanos;
  long profileOptChangedAreaNanos;
  long profileTailRemovalNanos;
  int profileRouteItemCount;
  int profilePlaneItemCount;
  BoardStatistics progressStatistics;
  int progressItemsSinceStatistics;

  /**
   * Erik Gavriluk (freerouting.net): nets that routed at neck width earlier in the pass loop (or
   * had necked traces when the loop started).
   */
  final Set<Integer> neckedRouteNets = new TreeSet<>();

  /**
   * Erik Gavriluk (freerouting.net): whether nets in neckedRouteNets route at neck width directly.
   */
  boolean startNecked;

  public int startNeckedRouted;
  public int startNeckedFailed;

  /** Connections a retry at their net's current need (current_net_widths_um) routed, and failed. */
  public int needRetryRouted;

  public int needRetryFailed;

  /**
   * Start-necked connections of a net with a planned current (current_net_widths_um) that went to
   * the class-width search instead of the neck.
   */
  public int startCurrentAtClass;

  /** Connection attempts that were pour joins: class-width search only, no neck or need retry. */
  public int pourJoins;

  /** Test only: the necked start of a connection finds no route (its fall-through is tested). */
  boolean neckedStartBlockedForTest;

  /**
   * Per net, for diagnosis: need-width retries [routed, failed, failed where the neck then routed,
   * failed with the connection's search time already spent].
   */
  public final java.util.Map<Integer, int[]> needRetryByNet = new java.util.TreeMap<>();

  void countNeedRetry(int netNo, int kind) {
    int[] c = needRetryByNet.computeIfAbsent(netNo, k -> new int[4]);
    c[kind]++;
    if (kind == 3) {
      c[1]++;
    }
  }

  private BallEscapeOrder ballEscapeOrder;
  private boolean ballEscapeOrderFound;

  public BallEscapeOrder getBallEscapeOrder() {
    if (!this.ballEscapeOrderFound) {
      this.ballEscapeOrder =
          BallEscapeOrder.of(
              this.board,
              this.settings.autorouter != null ? this.settings.autorouter.ballEscapeOrder : null);
      this.ballEscapeOrderFound = true;
    }
    return this.ballEscapeOrder;
  }

  /** Why the last pass loop stopped. Null until the loop records a reason. */
  public StopReason lastStopReason;

  /**
   * Fanout and autorouter stage metrics of this router's pass loop. The pipeline reports those of
   * the router whose board it keeps, which after a routing fallback need not be the last one run.
   */
  final RoutingResultManifest.PhaseMetrics phaseMetrics = new RoutingResultManifest.PhaseMetrics();

  /** The exception that aborted the last pass, or null if it ran to its end. */
  public Exception lastPassFailure;

  /** Board hash after fanout, where the pass loop started. */
  public String passLoopStartHash;

  private java.util.function.Predicate<String> repeatsPassLoop;

  /** Why {@link #runBatchLoop()} stopped. */
  public enum StopReason {
    COMPLETED,
    MAX_PASSES,
    /**
     * The job's work budget (autorouter.max_work) was spent: the job ends, no fallback attempt
     * starts.
     */
    WORK_BUDGET,
    /** The pass loop used up its search step budget ({@link #setSearchStepLimit}). */
    SEARCH_BUDGET,
    STAGNATION,
    NO_IMPROVEMENT,
    TIMED_OUT,
    CANCELLED,
    REPEATED,
    /** A pass threw; the loop ended on the board from the start of that pass. */
    ERROR
  }

  /**
   * Builds an attempt on a private board and settings. {@code removeUnconnectedVias} stays false
   * for a continuation that must keep the incumbent's fanout vias.
   */
  public static BatchAutorouter createAttempt(
      RoutingJob job, RoutingBoard board, RouterSettings settings, boolean removeUnconnectedVias) {
    int accuracy = settings.tracePullTightAccuracy != null ? settings.tracePullTightAccuracy : 500;
    BatchAutorouter router =
        new BatchAutorouter(
            job.thread,
            board,
            settings,
            removeUnconnectedVias,
            true,
            settings.getStartRipupCosts(),
            accuracy);
    router.job = job;
    return router;
  }

  /**
   * Maze search steps of this router's connection searches: a deterministic measure of its routing
   * work, independent of machine speed and load.
   */
  final app.freerouting.datastructures.TimeLimit.Meter searchSteps =
      new app.freerouting.datastructures.TimeLimit.Meter();

  /** No new pass starts once {@link #searchSteps} reaches this; 0 means no limit. */
  long searchStepLimit;

  /**
   * The score a pass must beat by more than the stagnation threshold to count as progress. A
   * continuation starts here from its incumbent's score, so passes that only win back what the
   * incumbent already had do not keep it running.
   */
  float stagnationBaselineScore = Float.NEGATIVE_INFINITY;

  /**
   * The job's work budget (autorouter.max_work) inside a pass: the pass loop sets it before each
   * pass to tell whether the budget is spent counting the pass's work so far, and the pass checks
   * it before each item. Null: no budget, and a pass runs to its end.
   */
  java.util.function.BooleanSupplier workBudgetSpent;

  /** Whether the last pass stopped part way because {@link #workBudgetSpent} said so. */
  boolean passStoppedByWork;

  /**
   * The work units of the job's budget (autorouter.max_work) left, counting the pass's work so far:
   * set by the pass loop with {@link #workBudgetSpent}. Null: no budget.
   */
  java.util.function.LongSupplier workLeft;

  /**
   * The search steps the connection being routed may use, 0 for no bound. The first pass gives each
   * connection its share of the work left: the work left over the connections the pass has still to
   * try ({@link AutoroutePassRunner}). A connection that reaches it fails for this pass, and the
   * next pass tries it again, instead of one hard connection spending the budget of all the others.
   */
  long connectionStepBound;

  /** {@link #searchSteps} when the connection being routed started. */
  long connectionStepsStart;

  /**
   * The work units of the pass loop's work besides its search steps, so far (pour fill and tree
   * work at their weights; set by the pass loop with {@link #workLeft}). Null: none counted.
   */
  java.util.function.LongSupplier meteredWork;

  /** {@link #meteredWork} when the connection being routed started. */
  long connectionMeteredStart;

  /** The search limits {@link #connectionLimit} made for the connection being routed. */
  final java.util.List<app.freerouting.datastructures.TimeLimit> connectionLimits =
      new java.util.ArrayList<>();

  /**
   * A search limit for the connection being routed: {@code milliSeconds} nominal milliseconds, and
   * under {@link #connectionStepBound} what the connection's searches so far left of it (at least
   * one step), so all its searches and retries share one bound.
   */
  app.freerouting.datastructures.TimeLimit connectionLimit(int milliSeconds) {
    final java.util.function.LongSupplier metered = this.meteredWork;
    final long meteredNow = metered != null ? metered.getAsLong() : 0;
    long left =
        this.connectionStepBound > 0
            ? Math.max(
                1,
                this.connectionStepBound
                    - (this.searchSteps.steps() - this.connectionStepsStart)
                    - (meteredNow - this.connectionMeteredStart))
            : 0;
    // the connection's other work (room completion while it searches: tree work) counts against
    // the bound with its steps
    app.freerouting.datastructures.TimeLimit limit =
        app.freerouting.datastructures.TimeLimit.bounded(
            milliSeconds,
            left,
            this.searchSteps,
            metered != null ? () -> metered.getAsLong() - meteredNow : null);
    if (this.connectionStepBound > 0) {
      this.connectionLimits.add(limit);
    }
    return limit;
  }

  /** Whether a search of the connection being routed stopped at {@link #connectionStepBound}. */
  boolean connectionHitBound() {
    return this.connectionLimits.stream()
        .anyMatch(app.freerouting.datastructures.TimeLimit::boundExceeded);
  }

  /** Sets {@link #searchStepLimit}; 0 or less means no limit. */
  public void setSearchStepLimit(long limit) {
    this.searchStepLimit = Math.max(0, limit);
  }

  /** The maze search steps this router has used so far. */
  public long searchStepsUsed() {
    return this.searchSteps.steps();
  }

  /** Sets {@link #stagnationBaselineScore}. */
  public void setStagnationBaselineScore(float score) {
    this.stagnationBaselineScore = score;
  }

  /** Fanout-only attempts stop when this returns true for the post-fanout board hash. */
  public void setRepeatsPassLoop(java.util.function.Predicate<String> repeatsPassLoop) {
    this.repeatsPassLoop = repeatsPassLoop;
  }

  boolean repeatsEarlierPassLoop(String hash) {
    return hash != null && this.repeatsPassLoop != null && this.repeatsPassLoop.test(hash);
  }

  /** Creates a BatchAutorouter for the given routing job. */
  public BatchAutorouter(RoutingJob job) {
    this(
        job.thread,
        job.board,
        job.routerSettings,
        !job.routerSettings.isFanoutEnabled(),
        true,
        job.routerSettings.getStartRipupCosts(),
        job.routerSettings.tracePullTightAccuracy != null
            ? job.routerSettings.tracePullTightAccuracy
            : 500);
    this.job = job;
  }

  /** Creates a new BatchAutorouter instance. */
  public BatchAutorouter(
      StoppableThread thread,
      RoutingBoard board,
      RouterSettings settings,
      boolean removeUnconnectedVias,
      boolean withPreferredDirections,
      int startRipupCosts,
      int pullTightAccuracy) {
    super(thread, board, settings);

    this.random = new Random(0);

    this.removeUnconnectedVias = removeUnconnectedVias;
    this.preferredDirections = withPreferredDirections;
    if (withPreferredDirections) {
      this.traceCosts = this.settings.getTraceCosts();
    } else {
      // remove preferred direction
      this.traceCosts = new AutorouteControl.ExpansionCostFactor[this.board.getLayerCount()];
      for (int i = 0; i < this.traceCosts.length; i++) {
        double currentMinCost = this.settings.getPreferredDirectionTraceCosts(i);
        this.traceCosts[i] =
            new AutorouteControl.ExpansionCostFactor(currentMinCost, currentMinCost);
      }
    }

    this.startRipupCosts = startRipupCosts;
    this.tracePullTightAccuracy = pullTightAccuracy;
    this.retainAutorouteDatabase = BENCHMARK_RETAIN_AUTOROUTE_DATABASE;
    this.startNecked =
        settings.autorouter == null
            || settings.autorouter.startNecked == null
            || settings.autorouter.startNecked;
    if (this.startNecked && board != null) {
      for (Trace trace : board.getTraces()) {
        if (trace.netCount() == 1
            && board.rules.nets.get(trace.getNetNumber(0)) != null
            && trace.getHalfWidth()
                < board.rules.getTraceHalfWidth(trace.getNetNumber(0), trace.getLayer())) {
          neckedRouteNets.add(trace.getNetNumber(0));
        }
      }
    }
    this.connectionRouter = new AutorouteConnectionRouter(this);
    this.passRunner = new AutoroutePassRunner(this);
    this.batchLoop = new AutorouteBatchLoop(this);
    BallEscapeOrder.checkMode(
        this.settings.autorouter != null ? this.settings.autorouter.ballEscapeOrder : null);
  }

  static boolean isBenchmarkProfileEnabled() {
    return BENCHMARK_PROFILE_ENABLED;
  }

  boolean isRemoveUnconnectedVias() {
    return this.removeUnconnectedVias;
  }

  AutorouteControl.ExpansionCostFactor[] getTraceCosts() {
    return this.traceCosts;
  }

  boolean isRetainAutorouteDatabase() {
    return this.retainAutorouteDatabase;
  }

  int getStartRipupCosts() {
    return this.startRipupCosts;
  }

  int getTracePullTightAccuracy() {
    return this.tracePullTightAccuracy;
  }

  void addProfileMazeSearchNanos(long elapsedNanos) {
    this.profileMazeSearchNanos += elapsedNanos;
  }

  void addProfileOptChangedAreaNanos(long elapsedNanos) {
    this.profileOptChangedAreaNanos += elapsedNanos;
  }

  void setAirLine(FloatLine airLine) {
    this.airLine = airLine;
  }

  void resetPassProfile() {
    this.profileItemSelectionNanos = 0;
    this.profileIntermediateStatisticsNanos = 0;
    this.profileBoardStatisticsNanos = 0;
    this.profileIncompleteDrcNanos = 0;
    this.profileAutorouteItemNanos = 0;
    this.profileMazeSearchNanos = 0;
    this.profileOptChangedAreaNanos = 0;
    this.profileTailRemovalNanos = 0;
    this.profileRouteItemCount = 0;
    this.profilePlaneItemCount = 0;
  }

  void logBenchmarkProfile(int passNo) {
    if (!BENCHMARK_PROFILE_ENABLED) {
      return;
    }
    FRLogger.info(
        "BENCHMARK_PROFILE pass="
            + passNo
            + ", items="
            + this.profileRouteItemCount
            + ", plane_items="
            + this.profilePlaneItemCount
            + ", selection_ms="
            + AutorouteRuntimeMetrics.nanosToMillis(this.profileItemSelectionNanos)
            + ", autoroute_item_ms="
            + AutorouteRuntimeMetrics.nanosToMillis(this.profileAutorouteItemNanos)
            + ", maze_search_ms="
            + AutorouteRuntimeMetrics.nanosToMillis(this.profileMazeSearchNanos)
            + ", opt_changed_area_ms="
            + AutorouteRuntimeMetrics.nanosToMillis(this.profileOptChangedAreaNanos)
            + ", tail_removal_ms="
            + AutorouteRuntimeMetrics.nanosToMillis(this.profileTailRemovalNanos)
            + ", statistics_ms="
            + AutorouteRuntimeMetrics.nanosToMillis(this.profileIntermediateStatisticsNanos)
            + ", retain_database="
            + this.retainAutorouteDatabase
            + ", board_statistics_ms="
            + AutorouteRuntimeMetrics.nanosToMillis(this.profileBoardStatisticsNanos)
            + ", incomplete_drc_ms="
            + AutorouteRuntimeMetrics.nanosToMillis(this.profileIncompleteDrcNanos));
  }

  /**
   * Auto-routes ripup passes until the board is completed or the auto-router is stopped by the
   * user, or if maxPassCount is exceeded. Is currently used in the optimize via batch pass. The
   * open connections of netsLeftUnrouted are not routed. Returns the number of passes to complete
   * the board or maxPassCount + 1, if the board is not completed.
   */
  public static int autoroutePassesForOptimizingItem(
      RoutingJob job,
      int maxPassCount,
      int ripupCosts,
      int tracePullTightAccuracy,
      boolean withPreferredDirections,
      RoutingBoard updatedRoutingBoard,
      RouterSettings routerSettings,
      Set<Integer> netsLeftUnrouted) {
    return autoroutePassesForOptimizingItem(
        job,
        maxPassCount,
        ripupCosts,
        tracePullTightAccuracy,
        withPreferredDirections,
        updatedRoutingBoard,
        routerSettings,
        netsLeftUnrouted,
        -1);
  }

  /**
   * Like {@link #autoroutePassesForOptimizingItem(RoutingJob, int, int, int, boolean, RoutingBoard,
   * RouterSettings, Set)}, but also stops after the first pass that leaves at most {@code
   * doneAtIncompleteCount} incomplete connections on the board (ignored if negative). The optimizer
   * passes the count from before its rip when the candidate's own net already had an open
   * connection: once the ripped connections are back, the passes left would only retry that open
   * connection, which the routing stage could not route, at rising ripup costs.
   */
  public static int autoroutePassesForOptimizingItem(
      RoutingJob job,
      int maxPassCount,
      int ripupCosts,
      int tracePullTightAccuracy,
      boolean withPreferredDirections,
      RoutingBoard updatedRoutingBoard,
      RouterSettings routerSettings,
      Set<Integer> netsLeftUnrouted,
      int doneAtIncompleteCount) {
    BatchAutorouter routerInstance =
        new BatchAutorouter(
            job.thread,
            updatedRoutingBoard,
            routerSettings,
            true,
            withPreferredDirections,
            ripupCosts,
            tracePullTightAccuracy);
    routerInstance.job = job;
    routerInstance.isOptimizerAutorouter = true;
    routerInstance.startNecked = false;
    routerInstance.netsLeftUnrouted = netsLeftUnrouted;

    boolean stillUnroutedItems = true;
    int currentPassNo = 1;
    while (stillUnroutedItems
        && !job.thread.isStopAutoRouterRequested()
        && currentPassNo <= maxPassCount) {
      stillUnroutedItems = routerInstance.autoroutePass(currentPassNo);
      if (stillUnroutedItems
          && doneAtIncompleteCount >= 0
          && routerInstance.calculateIncompleteCount(updatedRoutingBoard)
              <= doneAtIncompleteCount) {
        // Count this pass as the last one, as if the board had nothing left to route.
        stillUnroutedItems = false;
        ++currentPassNo;
        break;
      }
      ++currentPassNo;
    }
    routerInstance.removeTails(Item.StopConnectionOption.NONE);
    // The job's work (autorouter.max_work) counts the item's search steps; the optimizer charges a
    // candidate's to the routing job when it uses the candidate's result.
    long steps = routerInstance.searchStepsUsed();
    job.optimizerSearchSteps += steps;
    job.workSpent += BatchOptimizer.stepWork(job, steps);
    if (!stillUnroutedItems) {
      --currentPassNo;
    }
    return currentPassNo;
  }

  static Point[] getImpactedPoints(Item item) {
    if (item instanceof Trace trace) {
      return new Point[] {trace.firstCorner(), trace.lastCorner()};
    }
    if (item instanceof Via via) {
      return new Point[] {via.getCenter()};
    }
    if (item instanceof Pin pin) {
      return new Point[] {pin.getCenter()};
    }
    if (item instanceof DrillItem drillItem) {
      return new Point[] {drillItem.getCenter()};
    }
    return new Point[0];
  }

  /**
   * Strict-DRC enforcement: if any trace/via inserted by the connection that just routed (item id
   * above {@code maxItemIdBefore}) carries a clearance violation, rip the whole set of new items
   * and report the connection FAILED, so the pass counts it as not routed and later passes (higher
   * ripup costs) retry it. Returns null when the connection is clean and may be kept.
   */
  public static AutorouteAttemptResult enforceStrictDrc(
      app.freerouting.board.facade.RoutingBoard board, int routeNetNo, int maxItemIdBefore) {
    List<Item> newItems = newTracesAndVias(board, routeNetNo, maxItemIdBefore);
    AutorouteAttemptResult rejection = strictDrcRejection(newItems);
    if (rejection != null) {
      board.removeItems(newItems);
    }
    return rejection;
  }

  /**
   * Like {@link #enforceStrictDrc} but leaves the board unchanged: returns the rejection if a new
   * trace or via of the net violates clearance, or null if the connection is clean. Callers that
   * hold an undo snapshot roll the whole attempt back instead, which also restores the connections
   * the attempt ripped.
   */
  static AutorouteAttemptResult strictDrcRejection(
      app.freerouting.board.facade.RoutingBoard board, int routeNetNo, int maxItemIdBefore) {
    return strictDrcRejection(newTracesAndVias(board, routeNetNo, maxItemIdBefore));
  }

  private static AutorouteAttemptResult strictDrcRejection(List<Item> newItems) {
    for (Item currentItem : newItems) {
      if (!currentItem.clearanceViolations().isEmpty()) {
        return new AutorouteAttemptResult(
            AutorouteAttemptState.FAILED,
            "strict_drc: connection ripped because "
                + newItems.size()
                + " new item(s) included clearance violations");
      }
    }
    return null;
  }

  private static List<Item> newTracesAndVias(
      app.freerouting.board.facade.RoutingBoard board, int routeNetNo, int maxItemIdBefore) {
    List<Item> newItems = new ArrayList<>();
    for (Item currentItem : board.getConnectableItems(routeNetNo)) {
      if (currentItem.getId() > maxItemIdBefore
          && (currentItem instanceof Trace
              || currentItem instanceof app.freerouting.board.model.items.Via)) {
        newItems.add(currentItem);
      }
    }
    return newItems;
  }

  public boolean isFanoutTimedOut() {
    return this.fanoutTimedOut;
  }

  boolean shouldFireBoardUpdate() {
    long currentTime = System.currentTimeMillis();
    if (currentTime - lastBoardUpdateTimestamp
        > 250) { // Limit updates to 4 times per second (250ms)
      lastBoardUpdateTimestamp = currentTime;
      return true;
    }
    return false;
  }

  List<Item> getAutorouteItems(RoutingBoard board) {
    // Reuse instance collections to reduce memory allocation
    reusableAutorouteItemList.clear();
    reusablePlaneItemList.clear();
    reusableSignalItemList.clear();
    reusableHandledItems.clear();
    List<Item> autorouteItemList = reusableAutorouteItemList;
    Set<Item> handledItems = reusableHandledItems;
    Iterator<UndoableObjects.UndoableObjectNode> it = board.itemList.startReadObject();
    for (; ; ) {
      UndoableObjects.Storable currentObject = board.itemList.readObject(it);
      if (currentObject == null) {
        break;
      }
      if (currentObject instanceof Connectable && currentObject instanceof Item currentItem) {
        // This is a connectable item, like PolylineTrace or Pin
        if (!currentItem.isRoutable()) {
          if (!handledItems.contains(currentItem)) {

            boolean needsRouting = false;
            boolean hasPlaneNet = false;
            String queuedNetName = null;
            int queuedConnected = 0;
            int queuedTotal = 0;

            // Let's go through all nets of this item
            for (int i = 0; i < currentItem.netCount(); i++) {
              int currentNetNumber = currentItem.getNetNumber(i);
              if (netsLeftUnrouted.contains(currentNetNumber)) {
                continue;
              }
              Set<Item> connectedSet = currentItem.getConnectedSet(currentNetNumber);
              for (Item currentConnectedItem : connectedSet) {
                if (currentConnectedItem.netCount() <= 1) {
                  handledItems.add(currentConnectedItem);
                }
              }
              int netItemCount = board.connectableItemCount(currentNetNumber);

              // If the item is not connected to all other items of the net, we add it to the
              // auto-router's to-do list
              if ((connectedSet.size() < netItemCount) && (!currentItem.hasIgnoredNets())) {
                Net net = board.rules.nets.get(currentNetNumber);
                boolean isPlane = net != null && net.containsPlane();
                if (isPlane) {
                  boolean alreadyConnectedToPlane =
                      connectedSet.stream()
                          .anyMatch(item -> item instanceof ConductionArea ca && !ca.isFractured());
                  if (alreadyConnectedToPlane) {
                    continue;
                  }
                  hasPlaneNet = true;
                }
                needsRouting = true;
                if (queuedNetName == null) {
                  queuedNetName = net != null ? net.name : "net#" + currentNetNumber;
                  queuedConnected = connectedSet.size();
                  queuedTotal = netItemCount;
                }
              }
            }

            if (needsRouting) {
              if (hasPlaneNet) {
                reusablePlaneItemList.add(currentItem);
              } else {
                reusableSignalItemList.add(currentItem);
              }
              FRLogger.debug(
                  "Queuing item for routing: "
                      + currentItem.getClass().getSimpleName()
                      + " on net '"
                      + queuedNetName
                      + "' (connected: "
                      + queuedConnected
                      + "/"
                      + queuedTotal
                      + ", plane: "
                      + hasPlaneNet
                      + ")");
            }
          }
        }
      }
    }
    // Route power plane-nets first: placing short stubs and vias early leaves escape
    // corridors open around pads and prevents signal traces from blocking via placement.
    autorouteItemList.addAll(reusablePlaneItemList);
    autorouteItemList.addAll(reusableSignalItemList);
    return autorouteItemList;
  }

  /** Returns true if the given item belongs to at least one net with containsPlane = true. */
  boolean isPlaneItem(Item item, RoutingBoard board) {
    if (item == null || board == null) {
      return false;
    }
    for (int i = 0; i < item.netCount(); i++) {
      Net net = board.rules.nets.get(item.getNetNumber(i));
      if (net != null && net.containsPlane()) {
        return true;
      }
    }
    return false;
  }

  /**
   * Auto-routes one ripup pass of all items of the board. Returns false, if the board is already
   * completely routed.
   */
  boolean autoroutePass(int passNo) {
    return passRunner.runSingleThread(passNo);
  }

  void resetAntiOscillationState() {
    if (this.passRunner != null) {
      this.passRunner.resetAntiOscillationState();
    }
  }

  void startPassLoop() {
    this.passRunner.startPassLoop();
  }

  @Override
  public String getId() {
    return "freerouting-router";
  }

  @Override
  public String getName() {
    return "Freerouting Auto-router";
  }

  @Override
  public String getVersion() {
    return "1.0";
  }

  @Override
  public String getDescription() {
    return "Freerouting Auto-router v1.0";
  }

  /**
   * Builds a human-readable summary of all unrouted connections on the current board, grouped by
   * net. For each unrouted connection the component and pin names of both endpoints are listed so
   * that the user can identify exactly which connections are missing and address them in their
   * design.
   *
   * <p>Example output:
   *
   * <pre>
   *   Net 'GND' (1 unrouted connection):
   *     - J2-A1  ->  U1-1
   *   Net '/MIPI_CSI_D0_N' (1 unrouted connection):
   *     - J2-A2  ->  U1-2
   * </pre>
   *
   * @return a formatted, multi-line string describing every unrouted airline
   */
  @Override
  public NamedAlgorithmType getType() {
    return NamedAlgorithmType.ROUTER;
  }

  /** Returns the initial number of unrouted nets at the start of the routing session. */
  public int getInitialUnroutedCount() {
    return this.initialUnroutedCount;
  }

  /** Returns the time when the routing session started. */
  public Instant getSessionStartTime() {
    return this.sessionStartTime;
  }

  /**
   * Autoroutes ripup passes until the board is completed, the loop stops on one of its own criteria
   * or the autorouter is stopped by the user. {@link #lastStopReason} tells which.
   */
  public void runBatchLoop() {
    this.board.awaitPostLoad();
    batchLoop.run();
  }

  String buildUnroutedConnectionsReport() {
    return AutorouteUnroutedReport.build(this.board);
  }

  void removeTails(Item.StopConnectionOption stopConnectionOption) {
    final long tailRemovalStart = BENCHMARK_PROFILE_ENABLED ? System.nanoTime() : 0;
    board.startMarkingChangedArea();
    board.removeTraceTails(-1, stopConnectionOption);
    long pullTightStart = BENCHMARK_PROFILE_ENABLED ? System.nanoTime() : 0;
    board.optChangedArea(
        new int[0], null, this.tracePullTightAccuracy, this.traceCosts, this.thread);
    if (BENCHMARK_PROFILE_ENABLED) {
      this.profileTailRemovalNanos += System.nanoTime() - tailRemovalStart;
      this.profileOptChangedAreaNanos += System.nanoTime() - pullTightStart;
    }
  }

  // Tries to route an item on a specific net. Returns true, if the item is
  // routed.
  AutorouteAttemptResult autorouteItem(
      Item item,
      int routeNetNo,
      SortedSet<Item> rippedItemList,
      Map<Item, Integer> ripupCosts,
      int ripupPassNo) {
    return connectionRouter.route(item, routeNetNo, rippedItemList, ripupCosts, ripupPassNo);
  }

  /**
   * Routes the copper that foreign tracks cut off from the fill of its pour to the rest of its net
   * ({@link PlaneFillConnectivity}) where the board's connectivity still joins it through the pour
   * (its plane fracture analysis missed the cut), so the passes route nothing to it. Each
   * connection runs from a cut-off group to the net's main group without ripping other connections,
   * and is kept only if its new copper violates no clearance and the board has fewer cut-off groups
   * afterwards; a connection that cut off copper of another net elsewhere is undone. Returns the
   * number of connections kept.
   */
  int connectPourCutOffs() {
    int kept = 0;
    Set<Integer> pourNets = PlaneFillConnectivity.pourNets(this.board);
    int cutOffCount = PlaneFillConnectivity.cutOffGroupCount(this.board);
    int budget = pourRepairBudget(cutOffCount);
    int attempts = 0;
    this.pourRepair = new PourRepair(cutOffCount, budget);
    Set<Integer> failedGroups = new TreeSet<>(); // by the lowest item id of the group
    boolean progress = cutOffCount > 0;
    while (progress && !this.thread.isStopRequested()) {
      progress = false;
      sweep:
      for (int netNumber : pourNets) {
        PlaneFillConnectivity.Result connectivity =
            PlaneFillConnectivity.analyze(this.board, netNumber);
        for (Set<Item> group : connectivity.cutOffGroups) {
          if (this.thread.isStopRequested()) {
            break sweep;
          }
          int groupId = group.iterator().next().getId();
          if (failedGroups.contains(groupId)) {
            continue;
          }
          if (attempts >= budget) {
            // the work budget is spent: the board keeps every connection made so far
            this.pourRepair.stoppedByBudget = true;
            progress = false;
            break sweep;
          }
          attempts++;
          this.pourRepair.attempts = attempts;
          long contentVersion = this.board.itemList.getContentVersion();
          this.board.generateSnapshot();
          AutorouteAttemptResult result =
              connectionRouter.routeWithoutRipup(netNumber, group, connectivity.mainGroup);
          int newCutOffCount =
              result.state == AutorouteAttemptState.ROUTED
                  ? PlaneFillConnectivity.cutOffGroupCount(this.board)
                  : cutOffCount;
          boolean keep = newCutOffCount < cutOffCount;
          if (keep || this.board.itemList.getContentVersion() == contentVersion) {
            this.board.popSnapshot();
          } else {
            this.board.undo(null);
          }
          if (keep) {
            cutOffCount = newCutOffCount;
            kept++;
            this.pourRepair.kept = kept;
            this.pourRepair.left = cutOffCount;
            progress = true;
            break sweep; // the groups of the analysis are out of date
          }
          failedGroups.add(groupId);
        }
      }
    }
    return kept;
  }

  /**
   * The connection attempts {@link #connectPourCutOffs} may make: the setting {@code
   * autorouter.pour_repair_attempts}, or when it is negative or unset, twice the cut-off groups at
   * the start plus 10.
   */
  int pourRepairBudget(int cutOffGroups) {
    Integer setting =
        this.settings.autorouter != null ? this.settings.autorouter.pourRepairAttempts : null;
    if (setting != null && setting >= 0) {
      return setting;
    }
    return 2 * cutOffGroups + 10;
  }

  /** What the last {@link #connectPourCutOffs} did: groups at its start, budget, attempts, kept. */
  static final class PourRepair {
    final int groups;
    final int budget;
    int attempts;
    int kept;
    int left;
    boolean stoppedByBudget;

    PourRepair(int groups, int budget) {
      this.groups = groups;
      this.budget = budget;
      this.left = groups;
    }

    @Override
    public String toString() {
      return "Pour cut-off repair: "
          + kept
          + " of "
          + groups
          + " cut-off group(s) connected, "
          + left
          + " left, in "
          + attempts
          + " of "
          + budget
          + " attempt(s)"
          + (stoppedByBudget ? "; stopped at its work budget." : ".");
    }
  }

  PourRepair pourRepair;

  /**
   * Returns the airline of the current autorouted connection, or null if no such airline exists.
   */
  public FloatLine getAirLine() {
    if (this.airLine == null) {
      return null;
    }
    if (this.airLine.a == null || this.airLine.b == null) {
      return null;
    }
    return this.airLine;
  }

  int calculateIncompleteCount(RoutingBoard board) {
    return calculateIncompleteCount(board, null);
  }

  /**
   * Counts incomplete connections once. When {@code incompleteNets} is non-null, also records every
   * net that still has an incomplete connection from that same scan.
   */
  int calculateIncompleteCount(RoutingBoard board, Set<Integer> incompleteNets) {
    long drcStart = BENCHMARK_PROFILE_ENABLED ? System.nanoTime() : 0;
    int incompleteCount = board.routingLedger().incompleteCount();
    if (BENCHMARK_PROFILE_ENABLED) {
      this.profileIncompleteDrcNanos += System.nanoTime() - drcStart;
    }
    if (incompleteNets != null) {
      incompleteNets.addAll(board.routingLedger().incompleteNetNumbers());
    }
    return incompleteCount;
  }

  public boolean isStartNecked() {
    return startNecked;
  }

  public void setStartNecked(boolean startNecked) {
    this.startNecked = startNecked;
  }

  public Set<Integer> getNeckedRouteNets() {
    return neckedRouteNets;
  }

  public int getStartNeckedRouted() {
    return startNeckedRouted;
  }

  public int getStartNeckedFailed() {
    return startNeckedFailed;
  }
}
