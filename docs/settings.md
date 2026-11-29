## Freerouting Settings Documentation

Freerouting uses a flexible settings system that allows users to customize various aspects of the application's behavior. These settings can be managed through a JSON configuration file, command-line arguments, or environment variables.

### Settings File (JSON)

The primary way to configure Freerouting is through a JSON settings file. This file contains key-value pairs for different settings and is usually located in the `%temp%\freerouting` directory (`%temp%` refers to your system's temporary folder). The file is created during Freerouting's first run if it doesn't already exist. The `"version"` field is set automatically to match your installed build.

```json
{
  "version": "<installed-version>",
  "profile": {
    "id": "09730e5f-4886-49f0-afba-76f459408907",
    "email": "info@freerouting.app"
  },
  "logging": {
    "console": {
      "enabled": true,
      "level": "INFO"
    },
    "file": {
      "enabled": true,
      "level": "INFO",
      "location": ""
    }
  },
  "gui": {
    "enabled": true,
    "input_directory": "",
    "dialog_confirmation_timeout": 5
  },
  "router": {
    "autorouter": {
      "enabled": true,
      "max_passes": 100
    },
    "optimizer": {
      "improvement_threshold": 2.5
    },
    "scoring": {
      "default_preferred_direction_trace_cost": 1.0,
      "default_undesired_direction_trace_cost": 2.5,
      "via_costs": 50,
      "plane_via_costs": 5,
      "start_ripup_costs": 100
    },
    "max_threads": 11,
    "trace_pull_tight_accuracy": 500,
    "allowed_via_types": true,
    "plane_nets": ["GND", "VCC"],
    "plane_as_obstacle": false,
    "automatic_neckdown": true,
    "meander_min_amplitude_mm": 0.2,
    "meander_max_amplitude_mm": 1.0,
    "meander_spacing_mm": 0.6,
    "meander_corner_style": "FILLET",
    "meander_radius_percentage": 80.0,
    "meander_single_sided": false
  },
  "usage_and_diagnostic_data": {
    "disable_analytics": false,
    "analytics_modulo": 16
  },
  "feature_flags": {
    "multi_threading": false,
    "select_mode": false,
    "macros": false,
    "other_menu": false,
    "snapshots": false,
    "file_load_dialog_at_startup": false,
    "save_jobs": false
  },
  "api_server": {
    "enabled": false,
    "http_allowed": true,
    "endpoints": [
      "http://0.0.0.0:37864"
    ],
    "cors_origins": "",
    "rate_limit": {
      "enabled": false,
      "requests_per_window": 120,
      "window_seconds": 60
    },
    "max_parallel_jobs": 5,
    "max_finished_jobs": 200,
    "max_finished_job_boards": 4
  },
  "mcp_server": {
    "enabled": false,
    "http_allowed": true,
    "endpoints": [
      "http://127.0.0.1:37964"
    ],
    "authentication": {
      "enabled": true,
      "providers": ""
    },
    "cors_origins": "",
    "rate_limit": {
      "enabled": false,
      "requests_per_window": 120,
      "window_seconds": 60
    },
    "target_api_base_url": "http://127.0.0.1:37864"
  }
}
```

#### **`version` Section**

- **`version`**: Specifies the version of the settings file.

#### **`profile` Section**

- **`id`**: A unique identifier for the user's profile. This is typically a UUID (Universally Unique Identifier).
- **`email`**: The user's email address (optional).

#### **`logging` Section**

Like every other section, these values come from `freerouting.json`, `FREEROUTING__LOGGING__*` environment variables and `--logging.*` command-line arguments, in that order of precedence. Messages logged while the settings load go to the console only. Versions before 2.5.1 wrote this section without reading it, so the values in a file written by them are ignored.

- **`console`**:
    - **`enabled`**: Enables or disables console logging. Default is `true`.
    - **`level`**: Sets the console log level (OFF, FATAL, ERROR, WARN, INFO, DEBUG, TRACE, ALL). Default is `INFO`.
- **`file`**:
    - **`enabled`**: Enables or disables file logging. Default is `true`.
    - **`level`**: Sets the file log level. Default is `DEBUG`.
    - **`location`**: The directory of `freerouting.log`, or the log file itself when it ends in `.log`. If empty, the log is written to the user data path when one is set, otherwise to the platform log directory.
    - **`pattern`**: The Log4j pattern of the log lines. Default is `%d{yyyy-MM-dd HH:mm:ss.SSS} %-6level %msg%n`.

#### **`gui` Section**

- **`enabled`**: Enables or disables the graphical user interface (GUI). If set to `false`, Freerouting will run in
  headless mode.
- **`input_directory`**: Specifies the default directory for opening design files.
- **`dialog_confirmation_timeout`**: Sets the timeout in seconds for dialog confirmations.

#### **`router` Section**

- **`default_preferred_direction_trace_cost`**: Cost factor for routing traces in the preferred direction.
- **`default_undesired_direction_trace_cost`**: Cost factor for routing traces in undesired directions.
- **`autorouter`**: Batch autorouter stage knobs. Canonical CLI is
  `--router.autorouter.max_passes`. Flat keys (`--router.max_passes`, `-mp`,
  `FREEROUTING__ROUTER__MAX_PASSES`) still apply and warn until they are removed.
    - **`enabled`**: Whether the autorouter stage runs after fanout.
    - **`algorithm`**: Algorithm identifier (`freerouting-router` by default; legacy identifiers such as `freerouting-router-v19` safely normalize to `freerouting-router`).
    - **`max_passes`**: Maximum autorouter passes. `0` means no limit; values above `9999` are capped at `9999`.
    - **`stagnation_pass_limit`**: Consecutive passes without score improvement before the autorouter stops. Default is `10`. `0` (or negative) disables stagnation detection and allows routing to proceed up to `max_passes`. Equivalent CLI flag: `--router.autorouter.stagnation_pass_limit=<int>` (or `-spl <int>`).
    - **`max_work`**: Work budget of the whole routing job, in counted work units; unset or `0` means none. A pass loop stops before a pass once the job's pass loops (the default configuration's and every routing fallback attempt's) have used it together (stop reason `work_budget`), and no further fallback or exploration attempt starts. The optimizer draws on the same budget: it starts a pass only while some is left, and a pass stops taking candidates once it is spent, committing what its candidates so far found (optimizer stop reason `work_budget`). Work is the pass loops' maze search steps plus, per pass started, `work_pass_weight` x the board's pins and `work_unrouted_weight` x its incomplete connections x its pins, plus `work_fill_weight` per unit of pour fill work; and the optimizer's: the search steps of the candidates a pass uses and of its commits (`work_optimizer_step_weight` each), plus `work_pass_weight` x the board's pins per optimizer pass. It is counted, not timed, so the stop is the same on any machine and under any load. Each completed pass logs `Auto-routing pass #N: S search steps and W work units so far in the job.` (S counts the current pass loop, W the job), and each optimizer pass `Optimizer work after pass #N: W work units so far in the job; ...` with the candidates it used and their search steps and pour fill work. The fallback search budget still limits the fallback attempts' share within it.
    - **`work_pass_weight`**, **`work_unrouted_weight`**: The per-pass terms of `max_work` (see above). Unset means `0`.
    - **`work_optimizer_step_weight`**: Work units of `max_work` per search step of the optimizer; unset means `1`, as for a routing pass's step. An optimizer candidate routes on a fresh copy of the board, so its steps take longer than a pass loop's.
    - **`work_fill_weight`**: Work units of `max_work` per unit of pour fill work: per pour fill computed and per clearance shape cut out of it, in the pass loops and in the optimizer. On boards with large pours most of a job's time goes into these fills, which no search step counts. Unset means `0`.
    - **`max_items`**: Maximum items attempted in the autorouter stage.
    - **`item_order_seed`**: Optional extra seed for signal-item permutations after the first
      autorouter pass, for example `--router.autorouter.item_order_seed=42`. The first pass
      retains its existing ordering policy.
    - **`ignore_net_classes`**: Net class names the autorouter should skip. KiCad's default class may be given as `kicad_default` or `Default`; a composite KiCad name such as `PWR,Default` may be written as is on the command line.
    - **`priority_net_classes`**: Net classes routed first: in every pass their connections are
      routed right after the plane pads and before the other signal nets, which may not rip them up
      (in the maze search or when last-mile blockers are removed); priority nets may still rip each
      other. Use it for nets that must stay short or direct, such as differential pairs or analog
      inputs. Names resolve as for `ignore_net_classes`. CLI:
      `--router.autorouter.priority_net_classes=ETH_DIFF,ANALOG`.
    - **`priority_via_costs`**: Via costs of the nets of `priority_net_classes`. Unset: `via_costs`.
    - **`neckdown_net_classes`**: Net classes that `automatic_neckdown` applies to. Empty or unset
      (the default): every net, as before. Otherwise, with `automatic_neckdown` on, only the nets of
      these classes neck down at their pins (the maze search's start and destination pins, the
      neckdown and micro-neckdown at insertion) and take the necked retry at the automatic neck
      width, which is then derived from their pads only; every other net routes as with
      `automatic_neckdown` off. Use it to let current-sized power classes enter small pads without
      changing how signal nets route near fine-pitch pins. A set `neck_width_um` does not depend on
      `automatic_neckdown` and still applies to every net. Names resolve as for
      `ignore_net_classes`; unknown names are reported, and a list naming no class of the board
      turns neck-down off for every net. CLI: `--router.autorouter.neckdown_net_classes=POWER,HV`.
    - **`start_necked_exempt_classes`**: Net classes left out of `start_necked`. Empty or unset
      (the default): none, as before. With `start_necked` on, a net that needed the necked retry on
      one connection (or had a trace narrower than its class when the pass loop started) routes
      every later connection at the neck width; the nets of these classes do not: every connection
      tries their class width first and necks only where that fails. Every other net behaves as
      before. Use it with current-sized power classes, so that one necked connection does not
      narrow the rest of the net, without changing how signal nets route. Names resolve as for
      `ignore_net_classes`; unknown names are reported. CLI:
      `--router.autorouter.start_necked_exempt_classes=POWER,HV`.
    - **`plane_as_priority`**: For nets with a plane on a power layer, leave each SMD pad out of
      the fanout and route it to its plane first, so that it drops into the plane through a via of
      its own instead of being joined to the nearest pad of the net. While it searches, copper of the
      same net belonging to other packages is an obstacle; pins of its own package are not. Default
      is `false`. CLI: `--router.autorouter.plane_as_priority=true`.
    - **`plane_share_gap_um`**: With `plane_as_priority`, two plane pads at most this far apart
      edge to edge (no room for a via between them) may share one via. Default is `500`.
    - **`max_threads`**: Stage-specific autorouter worker-thread limit. Canonical CLI is
      `--router.autorouter.max_threads`. Bounded by the global `--router.max_threads` ceiling.
      The autorouter stage currently runs single-threaded; this setting is reserved for future multi-threaded passes.
- **`result_json`**: Optional path for a machine-readable routing result manifest written at the
  end of a headless `-de`/`-do` run. Used by the benchmark and autopilot harnesses. Equivalent CLI
  flag: `--router.result_json=<path>`.
- **`max_threads`**: Global worker-thread ceiling across all stages (fanout, autorouter, and
  optimizer). From any source (GUI, JSON, environment, `--router.max_threads`), setting this caps
  the maximum number of threads any stage may use. Defaults to `cores - 1`. `0` means all
  processors. Nested stage settings (`--router.autorouter.max_threads`,
  `--router.optimizer.max_threads`) allow stage-specific fine-tuning within this ceiling.
  Legacy `-mt` maps here; `-mt 0` disables the optimizer like `--router.optimizer.enabled=false`.
- **`optimizer.improvement_threshold`**: Minimum relative improvement, in percent, an optimizer
  pass must reach for the optimizer to continue (`--router.optimizer.improvement_threshold`).
- **`trace_pull_tight_accuracy`**: Accuracy for pulling traces tight.
- **`allowed_via_types`**: Enables or disables the use of different via types.
- **`scoring.via_costs`**: Cost factor for using vias (`--router.scoring.via_costs`).
- **`scoring.plane_via_costs`**: Cost factor for using vias on plane nets: a via that drops into a
  plane is priced with this factor, separately from a signal layer change (`scoring.via_costs`)
  (`--router.scoring.plane_via_costs`).
- **`plane_nets`**: Explicit array of net names to treat as power-plane nets, enabling plane-routing mode and discounted plane via costs for these nets.
- **`plane_as_obstacle`**: Boolean controlling whether conduction areas (copper pours) act as obstacles blocking foreign traces from passing through. Default is `false` (foreign traces may route through fills).
- **`scoring.start_ripup_costs`**: Cost factor for ripping up existing traces
  (`--router.scoring.start_ripup_costs`).
- **`automatic_neckdown`**: Enables or disables automatic neckdown of traces (`autorouter.neckdown_net_classes` limits it to some net classes). When enabled, a trace may narrow to enter a pad that is narrower than the trace, and a segment that does not fit at its class width may be retried at 3/4, 3/5 or 1/2 of that width, never below `min_trace_width_um` or `neck_width_um` when they are set. When disabled, neither happens, also during fanout.
- **`min_trace_width_um`**: The narrowest trace width, in micrometres, that automatic narrowing may produce: neckdown into pads, the narrower retry of a segment, and the `neck_width_um` retries. Set it to the board's minimum track width (in KiCad, the board setup's minimum track width), because a Specctra DSN does not carry one. Default `0` (no minimum), which leaves routing unchanged. Example: `--router.min_trace_width_um=200`.
- **`neck_width_um`**: The trace width, in micrometres, at which a connection that failed at its net-class width is retried once (and that `start_necked` uses for nets that needed it before). Default `0`: automatic. When a net class is wider than an SMD pad it has to leave, so a class-width trace cannot get out between the neighbouring pads of a fine-pitch part, the retry uses two thirds of the narrowest such pad; boards without such a pad route as if necking were off. Never below `min_trace_width_um`. A negative value, or `automatic_neckdown` off, turns necked retries off. Example: `--router.neck_width_um=200`.
- **`fallback_via_diameter_um`** and **`fallback_via_drill_um`**: The copper and drill diameter, in micrometres, of a through via that net classes get when the design gives them no usable via. KiCad writes the via of a net class whose via size is not set in the project as a padstack of size -0.001, which Freerouting does not read; a class left without any via cannot change layers. Set both (the diameter larger than the drill) to give such classes one through via; the via is named as KiCad names it (`Via[0-<last layer>]_<diameter>:<drill>_um`), so KiCad reads the drill back when it imports the session. Unset by default (no fallback via): Freerouting then logs one warning naming the dropped via padstacks and the affected net classes. Better still, set the via sizes in KiCad (Board Setup > Net Classes) and export again. Example: `--router.fallback_via_diameter_um=600 --router.fallback_via_drill_um=300`.
- **`meander_min_amplitude_mm`**: Minimum excursion amplitude for trace length tuning meanders in millimeters. Default is `0.2`.
- **`meander_max_amplitude_mm`**: Maximum excursion amplitude for trace length tuning meanders in millimeters. Default is `1.0`.
- **`meander_spacing_mm`**: Spacing between parallel meander traces in millimeters. Default is `0.6` (for single track and diff-pair skew; diff-pair preset spacing is `1.0`).
- **`meander_corner_style`**: Corner style for meander turns (`FILLET` or `CHAMFER`). Default is `FILLET`.
- **`meander_radius_percentage`**: Corner rounding / chamfer radius percentage (0.0 to 100.0). Default is `80.0`.
- **`meander_single_sided`**: Boolean restricting meanders to one side of the baseline track (`true`) or allowing two-sided excursions (`false`). Default is `false`.
- **`layers`**: An array of layer-specific settings (transient, typically set via CLI or loaded from board files). Each element contains:
    - **`routable`**: Boolean indicating if the layer is active/routable by the autorouter.
    - **`preferred_direction_horizontal`**: Boolean indicating if the preferred direction on this layer is horizontal.
- **`router_scoring`**: Autorouter board score (`V2_CONTINUOUS` by default; `V1_LEGACY`
  remains available). Used by the autorouter, board history, and API `normalized_score`.
  Incomplete connections are split at `unrouted_free_fraction` (0.5): the first half
  uses `unrouted_first_half_weight` (1000/3) and the last half uses
  `unrouted_second_half_weight` (2000/3), so a fully open board scores 0, a half-done
  board scores about 333, and a finished board scores 1000 before DRC. DRC adds
  `clearance_violation_count_weight` (25) times violation count / D plus
  `clearance_violation_depth_weight` (300) times stacked shortfall µm /
  `clearance_violation_depth_scale` (1000 µm) / D. D is max(1, pins × signal layers).
  `unrouted_connection_weight` is unused by V2.
  Equations and a glossary for every symbol are in [docs/scoring.md](scoring.md).
- **`optimizer_scoring`**: Optimizer board score (`V3_EQUIVALENT_LENGTH` by default;
  `V2_LOWER_BOUND` and `V1_LEGACY` remain available). Completeness and DRC count are keep/undo
  gates, not score terms. V3: 1000 minus `excess_wire_length_weight` (1000) times the excess
  equivalent length divided by Lmin, where excess vias and bends are converted to trace length:
  one via is worth the via pad plus clearance on every layer it spans divided by one trace width
  plus clearance (`via_equivalent_length_mm` overrides it), one bend is worth one trace width
  plus clearance (`bend_equivalent_length_mm`). V2: 1000 minus excess wire length, vias, and
  bends versus placement lower bounds, with `excess_via_weight` (2000) and `excess_bend_weight`
  (500) divided by D; `length_floor` (1) and `difficulty_scale_floor` (1) apply to both.
  Equations and a glossary for every symbol are in [docs/scoring.md](scoring.md).

The router and optimizer versions are independent. CLI aliases are
`--router.scoring.version=v1|v2` (or `--router-scoring-version`),
`--optimizer.scoring.version=v1|v2` (or `--optimizer-scoring-version`), and
`--scoring-version=v1|v2` to select both. The environment accepts the same names, for example
`FREEROUTING__ROUTER__SCORING__VERSION=v1`.

##### Reproducible placement import

All DSN imports (headless jobs, composite/API inputs, GUI sessions, and default reader overloads)
allocate component placements in exact reference-name order by default before routing.
For unique references, changing the order or grouping of placement records alone (e.g. from
KiCad re-saving and regenerating footprint UUIDs) preserves component, pad, and package-keepout
identities. Package association, geometry, side, fixed state, and pin-net membership remain
unchanged. Duplicate references retain their relative source order and are excluded from the
placement-order guarantee.

Any configured `router.autorouter.item_order_seed` is applied only after these identities exist,
providing an explicit, reproducible shuffle without relying on file order as an implicit seed.
Embedding callers can explicitly supply `DsnReadOptions.INPUT_ORDER` if legacy source order is
specifically required.

Use the same seed, settings, worker count, and deterministic work limits when comparing routing
runs. This guarantee does not canonicalize other DSN scopes or electrically equivalent copper
representations. In particular, KiCad can join fixed track segments differently on separate
exports; matching the seed alone does not make those different router inputs identical.

##### **`optimizer` Sub-section**

Configures the optional route-optimization stage that runs after autorouting.

- **`enabled`**: Whether to run the optimizer. Default is `true`.
- **`max_passes`**: Maximum number of optimizer passes.
- **`max_items`**: Maximum number of item optimization attempts.
- **`max_threads`**: Optimizer worker-thread cap. Canonical CLI is
  `--router.optimizer.max_threads`. The default is the JVM-visible processor count minus one
  (`Runtime.getRuntime().availableProcessors() - 1`), with a minimum of one worker. Headless,
  API, and GUI all use this pool (`BatchOptimizer`). Independent of
  `feature_flags.multi_threading` (that GUI flag does **not** disable optimizer workers) and of
  `--router.autorouter.max_threads`. Each in-flight worker `deepCopy()`s the board, so peak heap
  scales with this value.
- **`improvement_threshold`**: Minimum **relative** optimizer-score percentage gain required to
  continue after a pass (default `2.5`, representing 2.5%). `BatchOptimizer` compares
  `((scoreAfter - scoreBefore) / scoreBefore) * 100`. Benchmark calibration across golden fixtures
  demonstrates that `2.5` saves ~25% optimizer runtime while retaining >80% of via reductions.
  - *Practical Ranges:*
    - `0.5 – 1.0` (0.5% – 1.0%): Precision mode. Runs full multi-pass tail to eliminate every possible via on complex designs.
    - `2.0 – 2.5` (2.0% – 2.5%): Balanced default. Retains >80% via reductions while pruning low-yield late passes.
    - `3.5 – 5.0` (3.5% – 5.0%): Fast mode. Cuts optimizer time by ~45%, retaining ~65% via cuts.
    - `> 5.5` (> 5.5%): Rapid prototyping. Stops after 1–2 passes; not recommended for production boards.
- **`keep_increased_ripup_costs`**: Whether the optimizer keeps the increased ripup costs of its
  first passes after a pass that does not improve the board. By default (`false`) it drops them for
  the rest of the run, and each later pass rips and reroutes far more items (several times the CPU
  time of a pass with the increased costs). With `true`, a pass without gain still restarts from the
  best board, and the next pass keeps the increased costs; after two passes in a row without gain,
  the optimizer stops. CLI:
  `--router.optimizer.keep_increased_ripup_costs=true`.
- **`enable_preflight_guards`**: Whether pre-flight optimization guards are evaluated before starting the
  optimizer loop. If enabled, bypasses the optimizer stage when the board has an initial score at or near
  theoretical maximum, has no vias above the via lower bound and a trace length or score already near optimal,
  or has no unfixed via or trace to reroute. Default is `true`. A board with unrouted connections is optimized
  as well; the optimizer leaves those connections unrouted.
- **`max_consecutive_failures`**: Maximum consecutive candidate failures allowed before concluding the
  current pass. Default is `50`.
- **`max_consecutive_failures_pass1`**: Maximum consecutive candidate failures allowed in pass 1 before
  early-terminating the pass (canary probe). Default is `12`.
- **`max_commits_per_pass`**: Maximum number of improvements committed per optimizer pass. Every
  candidate of a pass is evaluated against the same board. The improved ones are committed best
  first, and each one after the best is routed again on the updated board and kept only if it still
  improves it. If the pass as a whole does not beat the previous board, the most recently committed
  (lowest-ranked) candidates are reverted one at a time until it does; the best candidate alone is
  the last board tried. `1` commits only the best candidate; a value below `1` means no limit. The
  result does not depend on `max_threads`. Default is `0` (no limit).
- **`commit_selection`**: How a pass chooses the improvements it commits. `score_ranked` (default)
  ranks candidates by how much they raise the optimizer score and keeps a runner-up only if it
  still raises the score on the updated board. `score_gated` ranks by vias, then trace length, and
  keeps a runner-up only if it also raises the optimizer score. `best_prefix` commits in that order
  and then reverts the commits after the highest-scoring point. `all` keeps every runner-up that
  still reduces vias or trace length.
- **`rework_imported_routing`**: Whether the routing of a session (`.ses`) file loaded with the
  design (`-de board.dsn+board.ses`, or a session sent to the API) may be rerouted. `false`
  (default): every imported wire and via is protected, so the router and the optimizer keep it
  as it is. `true`: each wire and via keeps the fixed state its session states, as the wiring of a
  DSN file does: routing without a `(type ...)` (what Freerouting writes for its own routing) is
  ordinary routing that the optimizer may improve and the router may rip up, while
  `(type protect)` stays fixed. Example: `--router.optimizer.rework_imported_routing=true`.

##### **`fanout` Sub-section**

Configures the SMD-pin fanout pre-pass stage.

- **`enabled`**: Whether to run the fanout pre-pass at all. Default is `true`.
- **`max_passes`**: Maximum number of fanout passes. Default is `20`.
- **`timeout`**: Optional wall-clock budget for the fanout stage (`HH:MM:SS`). When unset, fanout has no stage timeout of its own. `router.job_timeout` still covers fanout, autorouting, and optimization together.
- **`ripup_allowed`**: Whether fanout can rip up existing traces. Default is `true`.
- **`min_escape_length_mm`**: The minimum physical escape trace length in millimeters. Default is `2.5`. Landing vias and escape stubs are not placed closer than this distance from the pin center.
- **`max_escape_length_mm`**: The maximum physical escape trace length in millimeters. Default is `4.5`. Enforced directly during maze expansion.
- **`start_via_diameter_mm`**: The diameter of starting/escape vias used inside the pins during the fanout/escape stage (in millimeters). Default is `0.25`.
- **`end_via_diameter_mm`**: The diameter of landing/end vias used at the end of escaping wires during the fanout/escape stage (in millimeters). Default is `0.25`.
- **`pin_sorting_order`**: Specifies the sorting order for pins within a component during fanout. Available strategies:
    - `"outer_first"` (Default): Pins further from the component center are processed first. This helps escape periphery pins early.
    - `"inner_first"`: Pins closer to the component center are processed first.
    - `"distance_to_closest_on_net"`: Pins are sorted by their distance to the closest item on the same net. Pins with closer targets are processed first.
    - `"surroundings_density"`: Measured by the count of SMD pins within a 20 mm proximity radius. Denser areas are processed first, allowing congested pins to escape before space is occupied.
    - `"unsorted"`: Pins are processed by pin number sequence.

  Case, `_` and `-` are ignored, so the older `distanceToClosestOnNet` and `surroundingsDensity` spellings still work. An unknown value logs a warning and uses pin number sequence.

#### **`usage_and_diagnostic_data` Section**

- **`disable_analytics`**: Disables sending anonymous usage and diagnostic data.
- **`analytics_modulo`**: Sends usage data after every Nth run, where N is the value of `analytics_modulo`.

#### **`feature_flags` Section**

- **`multi_threading`**: GUI opt-in for experimental multi-thread **autorouter** UI. It does
  **not** gate the optimizer worker pool (`optimizer.max_threads`) and does not change the
  production maze path, which still runs a single-thread pass.
- **`inspection_mode`**: Enables or disables inspection mode in the GUI.
- **`other_menu`**: Enables or disables the "Other" menu in the GUI.
- **`save_jobs`**: Enables or disables saving routing jobs to disk.

#### **`api_server` Section**

- **`enabled`**: Enables or disables the built-in API server.
- **`http_allowed`**: Allows or disallows HTTP connections to the API server.
- **`endpoints`**: A list of endpoints that the API server will listen on. Each endpoint is specified as
  `[protocol]://[host]:[port]`.
  When set via CLI or environment variable, provide a **comma-separated string** of endpoint URLs:
  - CLI: `--api_server.endpoints=http://0.0.0.0:37864,http://127.0.0.1:37864`
  - Env var: `FREEROUTING__API_SERVER__ENDPOINTS=http://0.0.0.0:37864,http://127.0.0.1:37864`
- *`cors_origins`*: A comma-separated list of origins for the `Access-Control-Allow-Origin` CORS header. Set to `*` to accept all origins (this can be a security risk). When CORS is enabled, the server automatically allows the following request headers in preflight responses: `Content-Type`, `Accept`, `Origin`, `X-Requested-With`, `Authorization`, `Freerouting-Profile-ID`, `Freerouting-Profile-Email`, and `Freerouting-Environment-Host`. This ensures browser-based clients (e.g. EasyEDA at `https://pro.lceda.cn`) can authenticate successfully without being blocked by CORS preflight checks.
- **`authentication`**: API-key authentication (`enabled`, `providers`, provider credentials). A key that the provider binds to a profile (Google Sheets: optional `Profile ID` column) acts only as that profile: a request naming another `Freerouting-Profile-ID` gets `403`, a request without the header acts as the key's profile. Unbound keys and disabled authentication keep using the header. See [API_authentication.md](API/API_authentication.md).
- **`rate_limit`**: Fixed-window throttling for API requests.
  - `enabled`: Enable/disable API-side rate limiting.
  - `requests_per_window`: Maximum accepted requests per identity in each window. An authenticated request counts against its API key, any other request against its address. Failed API-key attempts (missing or invalid key) count separately against their address under the same limit: once they fill the window, further requests from that address get `429` without their key being checked, until the window ends.
  - `window_seconds`: Window duration in seconds.
- **`local_file_root`**: Directory whose files clients may name by path in `POST /v1/autoroute` (`file_path`, `rules_path`, `session_path`). Unset (default): local paths are accepted only while every `endpoints` entry is a loopback address (`127.0.0.1`, `::1`, `localhost`), and refused when the server is reachable from the network. Set: only files under this directory are accepted, after resolving `..` and symbolic links. Files larger than 100 MB are always refused.
  - CLI: `--api_server.local_file_root=/srv/boards`
  - Env var: `FREEROUTING__API_SERVER__LOCAL_FILE_ROOT=/srv/boards`
- **`max_parallel_jobs`**: Maximum number of routing jobs the scheduler runs concurrently (default: `CPU cores - 1`, minimum `1`). Setting to `0` or omitting triggers auto-detection. Useful for self-hosted instances that size job concurrency to their hardware and JVM heap.
  - Env var: `FREEROUTING__API_SERVER__MAX_PARALLEL_JOBS=10`
- **`max_finished_jobs`**: Maximum number of finished routing jobs (completed, cancelled, timed out, terminated or invalid) the server keeps (default: `200`; `0`, negative values or omitting use the default). When more jobs have finished, the oldest are removed and their status, output and logs are no longer available through the API (`404`). Queued and running jobs are never removed and do not count, and neither do the jobs of the GUI session. A finished job holds its input and output files, so size this to the JVM heap and to how long clients may wait before they download a result.
  - CLI: `--api_server.max_finished_jobs=500`
  - Env var: `FREEROUTING__API_SERVER__MAX_FINISHED_JOBS=500`
- **`max_finished_job_boards`**: Number of the most recently finished jobs that keep their routed board in memory (default: twice `max_parallel_jobs`, at least `4`; `0` keeps none, negative values or omitting use the default). The DRC endpoints (`/v1/jobs/{jobId}/drc`, `/v1/jobs/{jobId}/drc/summary`) and the KiCad JSON output generated for a job with SES output need that board; for an older finished job they answer `410 Gone`, while its output, status and statistics stay available. A routed board can take tens of MB for a large design. The CLI and `POST /v1/autoroute` keep the board of their own job until they have written their outputs.
  - CLI: `--api_server.max_finished_job_boards=8`
  - Env var: `FREEROUTING__API_SERVER__MAX_FINISHED_JOB_BOARDS=8`

#### **`mcp_server` Section**

- **`enabled`**: Enables or disables the dedicated MCP server.
- **`http_allowed`**: Allows or disallows HTTP connections to the MCP server.
- **`endpoints`**: A list of MCP listen endpoints (`[protocol]://[host]:[port]`).
- **`authentication`**: API-key authentication settings specific to MCP (`enabled`, `providers`, provider credentials). As for the REST API, a key that the provider binds to a profile (Google Sheets: optional `Profile ID` column) acts only as that profile; see [API_authentication.md](API/API_authentication.md).
- **`cors_origins`**: Optional CORS allowlist for browser-hosted MCP clients.
- **`target_api_base_url`**: Base URL of the REST API server used by MCP tools to execute operations.
  Must point to the REST API base URL (for example `http://127.0.0.1:37864`) and not to MCP paths such as `/v1/mcp` or `/.well-known/*`.
- **`local_file_root`**: The same as `api_server.local_file_root`, for the MCP tools `upload_job_input_from_local_file` and `download_job_output_to_local_file` (stdio mode counts as loopback). See [MCP local file paths](API/MCP.md#local-file-paths).
  - CLI: `--mcp_server.local_file_root=/srv/boards`
- **`rate_limit`**: Fixed-window throttling for MCP HTTP requests (for example `/v1/mcp`).
  - `enabled`: Enable/disable MCP-side rate limiting.
  - `requests_per_window`: Maximum accepted requests per identity in each window. Failed API-key attempts are counted by address as for `api_server.rate_limit`.
  - `window_seconds`: Window duration in seconds.

#### Recommended Rate-Limit Presets

Use these as practical starting points, then tune based on observed traffic and client retry behavior.

| Environment | API (`api_server.rate_limit`) | MCP (`mcp_server.rate_limit`) | Notes |
|---|---|---|---|
| Local development | `enabled=false` | `enabled=false` | Fast feedback loop, no throttling noise while debugging. |
| Staging / internal QA | `enabled=true`, `requests_per_window=120`, `window_seconds=60` | `enabled=true`, `requests_per_window=60`, `window_seconds=60` | Catches runaway polling while staying permissive for tests. |
| Production (default baseline) | `enabled=true`, `requests_per_window=180`, `window_seconds=60` | `enabled=true`, `requests_per_window=90`, `window_seconds=60` | Balanced baseline for mixed interactive + automation traffic. |
| Production (strict) | `enabled=true`, `requests_per_window=120`, `window_seconds=60` | `enabled=true`, `requests_per_window=45`, `window_seconds=60` | For public exposure or when abuse pressure is expected. |

Tuning guidance:

- If legitimate clients hit HTTP `429` frequently, raise `requests_per_window` first.
- Keep `window_seconds` at `60` unless you have a clear reason to use shorter bursts.
- MCP generally needs lower limits than REST because tool loops can burst quickly.
- Pair rate limits with authentication and correlation-ID logging for reliable incident analysis.

### Command Line Arguments

Freerouting can also be configured using command-line arguments. These arguments override the settings specified in the JSON configuration file. You must use `--{property-name}={property-value}` format, where `property-name` is the hierarchical definition of the property you want to change and the `property-value` is its desired value. You can use `.`, `-` and `:` characters to separate the hierarchical levels in the `property-name` parameter.

Boolean values accept `true`/`false`, `1`/`0`, `yes`/`no` and `on`/`off` (in any case). Any other value is rejected and logged, and the setting keeps the value it has from the lower-priority sources.

Command-line arguments and `FREEROUTING__*` environment variables apply to that run only, for every section (for example `--router.autorouter.max_passes=3`, `-mt 1`, `--api_server.authentication.enabled=false` or `-di <dir>`). When the GUI saves its settings during the session, `freerouting.json` keeps its own values for them, so they do not become defaults for later runs. A value the user changes in the GUI during the session is still saved, even if it was first given on the command line. The one exception is the analytics opt-out (`-da`, `--usage_and_diagnostic_data.disable_analytics=true` or the matching environment variable): it is kept, so that opting out once is not undone by a later run. To make any other option permanent, put it in `freerouting.json`.

**Scalar example:**

```bash
java -jar freerouting.jar --gui.enabled=false --router.autorouter.max_passes=200
```

**List-valued settings** (e.g. `api_server.endpoints`, `mcp_server.endpoints`) must be passed as a **comma-separated string**; whitespace around commas is ignored:

```bash
java -jar freerouting.jar --api_server.endpoints=http://0.0.0.0:37864
java -jar freerouting.jar --api_server.endpoints=http://0.0.0.0:37864,http://127.0.0.1:37864
java -jar freerouting.jar --mcp_server.enabled=true --mcp_server.endpoints=http://127.0.0.1:37964 --mcp_server.target_api_base_url=http://127.0.0.1:37864
java -jar freerouting.jar --api_server.rate_limit.enabled=true --api_server.rate_limit.requests_per_window=120 --api_server.rate_limit.window_seconds=60
java -jar freerouting.jar --mcp_server.rate_limit.enabled=true --mcp_server.rate_limit.requests_per_window=60 --mcp_server.rate_limit.window_seconds=60
```

### Environment Variables

Environment variables provide another way to override settings. The environment variable names correspond to the keys in the JSON settings file, starting with `FREEROUTING__` and periods replaced by double underscores. Like command-line arguments, they apply to the current process only and are not saved to `freerouting.json`.

**Scalar example:**

```bash
FREEROUTING__GUI__ENABLED=false
FREEROUTING__ROUTER__AUTOROUTER__MAX_PASSES=200
java -jar freerouting.jar
```

**List-valued settings** use the same comma-separated format as CLI arguments:

```bash
FREEROUTING__API_SERVER__ENDPOINTS=http://0.0.0.0:37864,http://127.0.0.1:37864
FREEROUTING__MCP_SERVER__ENABLED=true
FREEROUTING__MCP_SERVER__ENDPOINTS=http://127.0.0.1:37964
FREEROUTING__MCP_SERVER__TARGET_API_BASE_URL=http://127.0.0.1:37864
java -jar freerouting.jar
```

## Settings Precedence

Settings are resolved by the `SettingsMerger` class, which collects all active `SettingsSource` implementations, sorts them by ascending priority, and applies each source on top of the previously accumulated result. The full priority ladder (lowest → highest) is:

| Priority | Source | Class |
|----------|--------|-------|
| 0 | Default Settings (hardcoded baseline) | `DefaultSettings` |
| 10 | JSON configuration file (`freerouting.json`) | `JsonFileSettings` |
| 20 | DSN file metadata | `DsnFileSettings` |
| 30 | SES file metadata | `SesFileSettings` |
| 40 | RULES file overrides | `RulesFileSettings` |
| 55 | Environment variables (`FREEROUTING__ROUTER__*`) | `EnvironmentVariablesSource` |
| 60 | CLI arguments (`--router.*`) | `CliSettings` |
| 65 | GUI (interactive user changes) | `GuiSettingsSource` / `WorkspaceSettings` |
| 70 | REST API caller — highest priority | `ApiSettings` |

If a setting is not defined in any source, the hardcoded default from `DefaultSettings` is used.

### Specctra `.rules` File Settings (Priority 40)

When a `.rules` file is provided (via CLI `-dr`, `-de board.dsn+board.rules`, API `POST /v1/jobs/{jobId}/rules`, or an adjacent `<designName>.rules` file), `RulesFileSettings` parses both general routing rules and the `(autoroute_settings ...)` block. Supported parameters include:
- `(autoroute on|off)` / `(postroute on|off)` / `(vias on|off)`
- `(via_costs <int>)`, `(plane_via_costs <int>)`, `(start_ripup_costs <int>)`
- Per-layer settings via `(layer_rule <layer_name> ...)`:
  - `(active on|off)`
  - `(preferred_direction horizontal|vertical)`
  - `(preferred_direction_trace_costs <float>)`
  - `(against_preferred_direction_trace_costs <float>)`

## Storage Locations

Freerouting stores configuration (`freerouting.json`), user data (`data/`), and logs (`freerouting.log`) in dedicated, platform-standard operating system directories:

| Platform | Configuration (`freerouting.json`) & Data (`data/`) | Logs (`freerouting.log`) | Cache (JREs, artifacts) |
|---|---|---|---|
| **Windows** | `%APPDATA%\freerouting` (e.g. `C:\Users\<User>\AppData\Roaming\freerouting`) | `%LOCALAPPDATA%\freerouting\logs` | `%LOCALAPPDATA%\freerouting\cache` |
| **macOS** | `~/Library/Application Support/freerouting` | `~/Library/Logs/freerouting` | `~/Library/Caches/freerouting` |
| **Linux / POSIX (XDG)** | `$XDG_CONFIG_HOME/freerouting` (`~/.config/freerouting`) | `$XDG_STATE_HOME/freerouting/logs` (`~/.local/state/freerouting/logs`) | `$XDG_CACHE_HOME/freerouting` (`~/.cache/freerouting`) |

You can override the base configuration/data root directory using `--user_data_path=<dir>` or the `FREEROUTING__USER_DATA_PATH` environment variable. On first launch, Freerouting automatically migrates any legacy configuration found in `<tmpdir>/freerouting/freerouting.json`.

## Settings Architecture — Why Fields Must Be Nullable

`RouterSettings` intentionally declares all its fields as nullable reference types (e.g. `Integer`, `Boolean`, `String`) **with no default initializers**. This is a deliberate architectural constraint required by the merge mechanism:

`SettingsMerger.merge()` calls `RouterSettings.applyNewValuesFrom(source)`, which delegates to `ReflectionUtil.copyFields()`. That method copies a field from the incoming source into the accumulated result **only when the source field is non-null**. A primitive field cannot be unset, so it is always copied; this is why every `RouterSettings` field is a nullable wrapper.

If any field were initialised to a non-null value inside the `RouterSettings` constructor (e.g. `public Integer maxPasses = 9999;`), every source's settings object would carry that value, and the merger would incorrectly treat it as an explicit override. A low-priority source (such as the JSON file) would then silently win over a higher-priority source (such as the API) whenever the user left that field unspecified in the high-priority source.

**Keep all `RouterSettings` fields null-initialised.** Concrete defaults belong exclusively in `DefaultSettings.getSettings()`, which is always the first source applied and therefore acts as the safe fallback for every field
