package app.freerouting.settings;

import com.google.gson.annotations.SerializedName;
import io.swagger.v3.oas.annotations.media.Schema;
import java.io.Serializable;

/**
 * Execution knobs for the batch autorouter stage (fanout and optimizer stay in their own objects).
 * All fields are nullable so {@code SettingsMerger} can tell "this source sets the field" from
 * "this source has no opinion".
 */
@Schema(name = "AutorouterSettings", description = "Execution settings for the autorouter stage")
public class AutorouterSettings implements Serializable, Cloneable {

  /** Whether the autorouter stage runs after fanout. */
  @SerializedName("enabled")
  @Schema(description = "Whether the autorouter stage runs after fanout")
  public Boolean enabled;

  /** Algorithm identifier (for example {@link RouterSettings#ALGORITHM_CURRENT}). */
  @SerializedName("algorithm")
  @Schema(description = "Algorithm identifier (e.g. 'freerouting-router')")
  public String algorithm;

  /** Maximum autorouter passes. {@code 0} means no limit. */
  @SerializedName("max_passes")
  @Schema(description = "Maximum autorouter passes (0 means unlimited)")
  public Integer maxPasses;

  /**
   * Work budget of the whole routing job: a pass loop stops before a pass once the job's pass loops
   * (the default configuration's and every routing fallback attempt's) have used it together
   * ({@code StopReason.WORK_BUDGET}, a clean stop like the pass limit), and no further fallback or
   * exploration attempt starts. The optimizer draws on the same budget: it starts a pass only while
   * some is left, and a pass takes no further candidate once it is spent. Work is counted, not
   * timed, so the stop is the same on any machine and under any load: the maze search steps of the
   * pass loops (the router's search step meter, the steps fallback_search_budget_percent also
   * counts) plus, per pass started, {@link #workPassWeight} x the board's pins and {@link
   * #workUnroutedWeight} x its incomplete connections x its pins (the per-pass work no search step
   * counts: board statistics, item insertion); and the optimizer's search steps (of the candidates
   * a pass uses and of its commits) plus {@link #workPassWeight} x the board's pins per optimizer
   * pass. The fallback search budget still limits the fallback attempts' share within it. Unset or
   * {@code 0}: no budget.
   */
  @SerializedName("max_work")
  @Schema(description = "Work budget of the routing job in work units (0 or unset: none)")
  public Long maxWork;

  /** Work units per pass started, per board pin (see {@link #maxWork}). */
  @SerializedName("work_pass_weight")
  @Schema(description = "Work units per pass started and board pin")
  public Double workPassWeight;

  /**
   * Work units per pass started, per incomplete connection and board pin (see {@link #maxWork}).
   */
  @SerializedName("work_unrouted_weight")
  @Schema(description = "Work units per pass started, incomplete connection and board pin")
  public Double workUnroutedWeight;

  /**
   * Work units per search step of the optimizer (see {@link #maxWork}); unset: 1, as a step of a
   * routing pass. An optimizer candidate routes on a fresh copy of the board, so its steps cost
   * more time than a pass loop's.
   */
  @SerializedName("work_optimizer_step_weight")
  @Schema(description = "Work units per optimizer search step (unset: 1)")
  public Double workOptimizerStepWeight;

  /**
   * Work units per unit of pour fill work (see {@link #maxWork}): per fill computed and per
   * clearance shape cut out of it ({@code FillWorkMeter}), by the pass loops and the optimizer.
   */
  @SerializedName("work_fill_weight")
  @Schema(description = "Work units per pour fill computed and per clearance shape cut out of it")
  public Double workFillWeight;

  /**
   * Number of consecutive passes without score improvement before the autorouter stops. {@code 0}
   * or negative disables stagnation detection and allows routing to proceed up to {@code
   * max_passes}.
   */
  @SerializedName("stagnation_pass_limit")
  @Schema(
      description =
          "Consecutive passes without score improvement before stopping"
              + " (0 disables stagnation stop)")
  public Integer stagnationPassLimit;

  /** Maximum items attempted in the autorouter stage. */
  @SerializedName("max_items")
  @Schema(description = "Maximum items attempted in the autorouter stage")
  public Integer maxItems;

  /**
   * Kept for the canonical CLI {@code --router.autorouter.max_threads}. The autorouter pass does
   * not read it. The optimizer pool uses {@code router.optimizer.max_threads}.
   */
  @SerializedName("max_threads")
  @Schema(description = "Maximum worker threads for the autorouter stage")
  public Integer maxThreads;

  /** Net class names the autorouter should skip. */
  @SerializedName("ignore_net_classes")
  @Schema(
      description = "Array of exact net class names to skip/ignore during autorouting",
      example = "[\"kicad_default\"]")
  public String[] ignoreNetClasses;

  /**
   * Net classes routed first: in every pass their connections are routed right after the plane pads
   * and before the other signal nets, which may not rip them up. Names resolve as for {@code
   * ignore_net_classes}.
   */
  @SerializedName("priority_net_classes")
  @Schema(
      description = "Net classes routed first in every pass; other signal nets may not rip them up",
      example = "[\"ETH_DIFF\", \"ANALOG\"]")
  public String[] priorityNetClasses;

  /** Via costs of the nets of priority_net_classes; unset: the via costs of every other net. */
  @SerializedName("priority_via_costs")
  @Schema(description = "Via costs of the nets of priority_net_classes (unset: via_costs)")
  public Integer priorityViaCosts;

  /**
   * HaslamPCB: per net (comma-separated {@code net:width_um}, the net name percent-encoded: %25 for
   * '%', %2C for ',', %3A for ':'), the trace width its current needs where that is less than its
   * class width. A connection of such a net that fails at class width is retried at this width along
   * its whole length before the neck width, and a start-necked one starts there.
   */
  @SerializedName("retry_net_widths_um")
  @Schema(
      description =
          "HaslamPCB: comma-separated net:width_um pairs (net names percent-encoded: %25 %2C %3A); a"
              + " connection of such a net that fails at class width is retried at that width (its"
              + " current's need) before the neck width",
      example = "GND:300,%2B3V3:290")
  public String retryNetWidthsUm;

  /**
   * Erik Gavriluk (freerouting.net): whether nets that required necking on earlier connections
   * route at the neck width directly on later connections (skipping redundant class-width
   * searches).
   */
  @SerializedName("start_necked")
  @Schema(description = "Whether nets requiring necking route at neck width directly")
  public Boolean startNecked;

  /**
   * HaslamPCB: after a connection routed at the neck width, re-widen its traces where they clear
   * (NeckRewidener): 0 off, 1 class width only, n &gt; 1 also n - 1 widths between neck and class.
   */
  @SerializedName("neck_rewiden")
  @Schema(description = "Re-widen necked connections where they clear: 0 off, n width steps")
  public Integer neckRewiden;

  /**
   * HaslamPCB: a necked retry first searches a route with room for the class width everywhere
   * farther than this many micrometres from the connection's pins (the trace is still laid at the
   * neck width; neck_rewiden widens it), then, if that fails, the plain necked route. 0 or null:
   * off.
   */
  /**
   * HaslamPCB: with neck_rewiden, re-widen once when routing ends (after the fallbacks) instead of
   * after each necked connection, keeping the neck within neck_rewiden_keepout_um of the airline of
   * every connection still open, so the widened copper takes no room a later connection needs.
   */
  @SerializedName("neck_rewiden_end")
  @Schema(description = "Re-widen necked traces once when routing ends instead of per connection")
  public Boolean neckRewidenEnd;

  /** HaslamPCB: with neck_rewiden_end, the keep-narrow radius around open connections (um). */
  @SerializedName("neck_rewiden_keepout_um")
  @Schema(description = "Keep-narrow radius around open connections for neck_rewiden_end (um)")
  public Double neckRewidenKeepoutUm;

  @SerializedName("neck_corridor_um")
  @Schema(
      description =
          "Necked retry: first search a class-width corridor beyond this radius of the pins (um)")
  public Double neckCorridorUm;

  /**
   * Erik Gavriluk (freerouting.net): comma-separated routing fallback strategies, tried in order
   * when the pass loop gives up with unrouted connections or new clearance violations.
   */
  @SerializedName("fallback_strategies")
  @Schema(description = "Comma-separated routing fallback strategies")
  public String fallbackStrategies;

  /**
   * Maze search steps all routing fallback attempts of a job may use together, as a percentage of
   * the steps the default configuration used (at least 8 million). An attempt starts no new pass,
   * and no further attempt starts, once they are used up. Steps are counted, not timed, so the
   * attempts that run and their results do not depend on the machine's speed or load. {@code 0}
   * means no limit.
   */
  @SerializedName("fallback_search_budget_percent")
  @Schema(
      description =
          "Maze search steps all routing fallback attempts may use together, in percent of the"
              + " default configuration's (0 means unlimited)")
  public Integer fallbackSearchBudgetPercent;

  /** Erik Gavriluk (freerouting.net): fallback alternatives an exploration round runs. */
  @SerializedName("explore_fallback_strategies")
  @Schema(description = "Fallback alternatives an exploration round runs")
  public String exploreFallbackStrategies;

  /**
   * Erik Gavriluk (freerouting.net): factor applied to the via cost of nets whose pins are all SMD.
   */
  @SerializedName("smd_net_via_cost_factor")
  @Schema(description = "Via cost factor for pure SMD nets")
  public Double smdNetViaCostFactor;

  /**
   * Connection attempts at most in the repair after routing that joins copper cut off from the fill
   * of its pour (BatchAutorouter.connectPourCutOffs). A count of work, not of time, so the repair
   * stops at the same point on every machine. Negative: automatic, twice the cut-off groups at its
   * start plus 10. {@code 0} disables the repair.
   */
  @SerializedName("pour_repair_attempts")
  @Schema(
      description = "Connection attempts at most in the pour cut-off repair (negative: automatic)")
  public Integer pourRepairAttempts;

  /**
   * Erik Gavriluk (freerouting.net): a board with at most this many open connections is continued
   * from its best routing before the other fallback attempts. {@code 0} disables that continuation.
   */
  @SerializedName("residual_repair_max_open")
  @Schema(description = "Open connections at which the best board is continued before alternatives")
  public Integer residualRepairMaxOpen;

  /**
   * Erik Gavriluk (freerouting.net): exploration attempts after the opening fallback. {@code 0}
   * disables them. Later tries of a kind raise via costs and widen the ripped neighbourhood.
   * Attempts are not cut short by elapsed time.
   */
  @SerializedName("explore_patience")
  @Schema(description = "Exploration attempts in a row without improvement before stopping")
  public Integer explorePatience;

  /**
   * Erik Gavriluk (freerouting.net): extra seed mixed into the autorouter item order. Null keeps
   * the pass loop's own order.
   */
  @SerializedName("item_order_seed")
  @Schema(description = "Extra seed for the autorouter item order")
  public Integer itemOrderSeed;

  /**
   * Every SMD pad of a net with a plane on a power layer is left out of the fanout and dropped into
   * its plane by the autorouter, which routes it to the plane first: each pad gets a via of its own
   * next to it instead of being joined to the nearest pad or via of the net.
   */
  @SerializedName("plane_as_priority")
  @Schema(description = "Plane pads skip the fanout; each drops into its plane through its own via")
  public Boolean planeAsPriority;

  /**
   * With plane_as_priority, a plane pad may share the via of a pad of its net already in the plane
   * when the two pads are at most this far apart edge to edge (no via fits between them). Unset:
   * 500 µm.
   */
  @SerializedName("plane_share_gap_um")
  @Schema(description = "Plane pads closer than this (edge to edge, µm) may share one via")
  public Double planeShareGapUm;

  /** Erik Gavriluk (freerouting.net): allows vias directly in SMD component pads of their net. */
  @SerializedName("via_in_pad")
  @Schema(description = "Allows vias directly in SMD component pads of their own net")
  public Boolean viaInPad;

  /**
   * Erik Gavriluk (freerouting.net): allows vias touching SMD pads of their net with the drill hole
   * outside.
   */
  @SerializedName("via_touching_pad")
  @Schema(description = "Allows vias touching SMD pads of their own net with drill hole outside")
  public Boolean viaTouchingPad;

  /**
   * Erik Gavriluk (freerouting.net): enables centre-of-gravity candidate for pieces with SMD pads.
   */
  @SerializedName("via_centre_of_gravity")
  @Schema(
      description = "Enables centre-of-gravity via candidate for free pieces containing SMD pads")
  public Boolean viaCentreOfGravity;

  /** Erik Gavriluk (freerouting.net): extra cost for fanout vias inside own-net pad clearance. */
  @SerializedName("fanout_via_pad_gap")
  @Schema(description = "Extra cost for fanout vias placed inside same-net pad clearance")
  public Double fanoutViaPadGap;

  /**
   * Erik Gavriluk (freerouting.net): the order the first pass routes the balls of a ball grid part
   * in: "auto", "off", "outer_first", or "inner_first".
   */
  @SerializedName("ball_escape_order")
  @Schema(
      description =
          "Order for routing balls of BGA parts in pass 1"
              + " ('auto', 'off', 'inner_first', 'outer_first')")
  public String ballEscapeOrder;

  /**
   * Erik Gavriluk (freerouting.net): straight exit stubs for fine-pitch IC pins whose clearance
   * exactly meets design rules.
   */
  @SerializedName("exit_stubs")
  @Schema(description = "Pre-place straight exit stubs for fine-pitch pins with exact clearance")
  public Boolean exitStubs;

  @Override
  public AutorouterSettings clone() {
    try {
      AutorouterSettings copy = (AutorouterSettings) super.clone();
      if (this.ignoreNetClasses != null) {
        copy.ignoreNetClasses = this.ignoreNetClasses.clone();
      }
      if (this.priorityNetClasses != null) {
        copy.priorityNetClasses = this.priorityNetClasses.clone();
      }
      return copy;
    } catch (CloneNotSupportedException e) {
      throw new AssertionError("Clone not supported", e);
    }
  }
}
