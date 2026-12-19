package app.freerouting.autoroute.pipeline;

import static app.freerouting.autoroute.pipeline.BatchAutorouter.FANOUT_RECOVERY_STAGNATION_PASSES;
import static app.freerouting.autoroute.pipeline.BatchAutorouter.LAST_MILE_INCOMPLETE_LIMIT;
import static app.freerouting.autoroute.pipeline.BatchAutorouter.LAST_MILE_MAX_ATTEMPTS;
import static app.freerouting.autoroute.pipeline.BatchAutorouter.LAST_MILE_STAGNATION_PASSES;
import static app.freerouting.autoroute.pipeline.BatchAutorouter.MAX_RESTORES_OF_A_BOARD;
import static app.freerouting.autoroute.pipeline.BatchAutorouter.STAGNATION_SCORE_THRESHOLD;
import static app.freerouting.autoroute.pipeline.BatchAutorouter.STOP_AT_PASS_MINIMUM;
import static app.freerouting.autoroute.pipeline.BatchAutorouter.STOP_AT_PASS_MODULO;

import app.freerouting.autoroute.BoardHistory;
import app.freerouting.autoroute.PerformanceProfiler;
import app.freerouting.autoroute.events.TaskStateChangedEvent;
import app.freerouting.board.facade.RoutingBoard;
import app.freerouting.board.model.items.Item;
import app.freerouting.board.model.items.WholeNetConnectivity;
import app.freerouting.core.RouterCounters;
import app.freerouting.core.RoutingJob;
import app.freerouting.core.StoppableThread;
import app.freerouting.core.results.RoutingResultManifest;
import app.freerouting.core.scoring.BoardStatistics;
import app.freerouting.datastructures.FillWorkMeter;
import app.freerouting.datastructures.TreeWorkMeter;
import app.freerouting.drc.NetRoutingLedger;
import app.freerouting.geometry.planar.Point;
import app.freerouting.logger.FRLogger;
import app.freerouting.settings.RouterSettings;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;

/** Owns fanout, autoroute-pass, stagnation, and final-board lifecycle decisions. */
final class AutorouteBatchLoop {

  private final BatchAutorouter router;

  AutorouteBatchLoop(BatchAutorouter router) {
    this.router = router;
  }

  void run() {
    RoutingBoard board = router.board;
    final RouterSettings settings = router.settings;
    final RoutingJob job = Objects.requireNonNull(router.job, "routing job");
    final StoppableThread thread = router.thread;
    final boolean isOptimizerAutorouter = router.isOptimizerAutorouter;

    boolean anyRoutable = false;
    for (int i = 0; i < router.settings.getLayerCount(); i++) {
      if (router.settings.getLayerActive(i) && router.board.layerStructure.layers[i].isSignal) {
        anyRoutable = true;
        break;
      }
    }
    if (!anyRoutable) {
      FRLogger.warn("Cannot start autorouter: all layers are disabled.");
      router.fireTaskStateChangedEvent(
          new TaskStateChangedEvent(router, TaskState.CANCELLED, 0, router.board.getHash()));
      throw new IllegalArgumentException("Cannot start autorouter: all layers are disabled.");
    }

    router.fireTaskStateChangedEvent(
        new TaskStateChangedEvent(router, TaskState.STARTED, 0, router.board.getHash()));

    int optimizerThreads = settings.getOptimizerMaxThreads();
    job.logInfo(
        "Pipeline thread limits: autorouter pass is single-threaded, optimizer.max_threads="
            + optimizerThreads
            + ".");

    // Capture initial state for session summary
    router.sessionStartTime = Instant.now();
    router.initialUnroutedCount = calculateIncompleteCount(router.board);
    router.startPassLoop();
    router.lastStopReason = null;
    router.lastPassFailure = null;

    final BoardHistory bh = new BoardHistory(job.routerSettings);

    // Record configuration for profiler
    if (router.settings.getLayerCount() > 0) {
      int layerCount = router.settings.getLayerCount();
      double[] prefCosts = new double[layerCount];
      double[] againstCosts = new double[layerCount];
      for (int i = 0; i < layerCount; i++) {
        prefCosts[i] = router.settings.getPreferredDirectionTraceCosts(i);
        againstCosts[i] = router.settings.getAgainstPreferredDirectionTraceCosts(i);
      }
      PerformanceProfiler.recordConfiguration(
          router.settings.getViaCosts(),
          router.settings.getPlaneViaCosts(),
          prefCosts,
          againstCosts);
    }

    job.logDebug(
        "Checking fanout pre-pass. settings.fanout.enabled="
            + router.settings.isFanoutEnabled()
            + ", smdPins="
            + router.board.getSmdPins().size());
    Instant fanoutStageStart = null;
    float fanoutStageCpuStart = -1f;
    BoardStatistics fanoutBeforeStats = null;
    if (router.settings.isFanoutEnabled()) {
      fanoutStageStart = Instant.now();
      fanoutStageCpuStart = AutorouteRuntimeMetrics.currentThreadCpuSeconds();
      fanoutBeforeStats = router.board.getStatistics();
    }
    // Run SMD fanout pre-pass when the board has SMD pins and fanout is enabled
    if (router.settings.isFanoutEnabled()) {
      if (router.board.getSmdPins().isEmpty()) {
        job.logInfo("Fanout stage is enabled but skipped because the board has no SMD pins.");
      } else {
        final float fanoutCpuSecondsStart = AutorouteRuntimeMetrics.currentThreadCpuSeconds();
        final float fanoutAllocatedMbStart = AutorouteRuntimeMetrics.currentThreadAllocatedMb();
        float fanoutPeakHeapMbAtStart = AutorouteRuntimeMetrics.currentHeapUsageMb();
        final float[] fanoutPeakHeapMbObserved = new float[] {fanoutPeakHeapMbAtStart};
        // Count pins that actually need fanout. BatchFanout only processes SMD pins that
        // belong to an active (non-ignored) net, so exclude netless and ignored pins from the
        // total. Among routable pins, count those that are already fully connected (empty
        // unconnected set).
        int netConnectedSmdPins = 0;
        int alreadyConnectedAtStart = 0;
        int ignoredSmdPins = 0;
        WholeNetConnectivity connectivity = new WholeNetConnectivity();
        for (app.freerouting.board.model.items.Pin pin : router.board.getSmdPins()) {
          if (pin.netCount() > 0) {
            if (pin.hasIgnoredNets()) {
              ignoredSmdPins++;
            } else {
              netConnectedSmdPins++;
              if (connectivity.isConnectedToWholeNet(pin, pin.getNetNumber(0))) {
                alreadyConnectedAtStart++;
              }
            }
          }
        }
        int pinsToFanout = netConnectedSmdPins - alreadyConnectedAtStart;
        int netlessPins = router.board.getSmdPins().size() - netConnectedSmdPins - ignoredSmdPins;
        job.logInfo(
            "Fanout stage started on board '"
                + router.board.getHash()
                + "' with "
                + pinsToFanout
                + " of "
                + router.board.getSmdPins().size()
                + " SMD pins needing fanout ("
                + alreadyConnectedAtStart
                + " already connected, "
                + netlessPins
                + " netless, "
                + ignoredSmdPins
                + " ignored).");
        BatchFanout.FanoutRunSummary fanoutSummary =
            BatchFanout.fanoutBoard(
                router.board,
                router.settings,
                router.thread,
                status -> {
                  fanoutPeakHeapMbObserved[0] =
                      Math.max(
                          fanoutPeakHeapMbObserved[0],
                          AutorouteRuntimeMetrics.currentHeapUsageMb());
                  RouterCounters fanoutCounters = new RouterCounters();
                  fanoutCounters.phase = "fanout";
                  fanoutCounters.passCount = status.passNo();
                  fanoutCounters.queuedToBeRoutedCount = status.pinsToGo();
                  fanoutCounters.routedCount = status.routedCount();
                  fanoutCounters.skippedCount = 0;
                  fanoutCounters.rippedCount = 0;
                  fanoutCounters.failedToBeRoutedCount =
                      status.notRoutedCount() + status.insertErrorCount();
                  fanoutCounters.incompleteCount =
                      status.boardStatistics().connections.incompleteCount;
                  fanoutCounters.fanoutExtraViasCount = status.extraViasThisPass();
                  router.fireBoardUpdatedEvent(
                      status.boardStatistics(), fanoutCounters, router.board);

                  if (status.passCompleted()) {
                    String boardHash = router.board.getHash();
                    String fanoutMessage =
                        String.format(
                            java.util.Locale.US,
                            "Fanout pass #%d on board '%s' completed in %.2f seconds with "
                                + "%d SMD pin%s fanouted, %d not routed, %d insert error%s, "
                                + "+%d extra via%s (%d SMD pin%s still to check in pass, "
                                + "ripup costs=%d).",
                            status.passNo(),
                            boardHash,
                            status.passDurationMillis() / 1000.0,
                            status.routedCount(),
                            status.routedCount() == 1 ? "" : "s",
                            status.notRoutedCount(),
                            status.insertErrorCount(),
                            status.insertErrorCount() == 1 ? "" : "s",
                            status.extraViasThisPass(),
                            status.extraViasThisPass() == 1 ? "" : "s",
                            status.pinsToGo(),
                            status.pinsToGo() == 1 ? "" : "s",
                            status.ripupCosts());
                    job.logInfo(fanoutMessage);
                  }
                });
        router.fanoutTimedOut = fanoutSummary.isTimedOut();

        float fanoutCpuSecondsEnd = AutorouteRuntimeMetrics.currentThreadCpuSeconds();
        float fanoutAllocatedMbEnd = AutorouteRuntimeMetrics.currentThreadAllocatedMb();

        float fanoutCpuSecondsUsed;
        if (fanoutCpuSecondsStart >= 0f && fanoutCpuSecondsEnd >= fanoutCpuSecondsStart) {
          fanoutCpuSecondsUsed = fanoutCpuSecondsEnd - fanoutCpuSecondsStart;
        } else {
          fanoutCpuSecondsUsed = Math.max(0f, AutorouteRuntimeMetrics.cpuSecondsSnapshot(job));
        }

        float fanoutAllocatedMb;
        if (fanoutAllocatedMbStart >= 0f && fanoutAllocatedMbEnd >= fanoutAllocatedMbStart) {
          fanoutAllocatedMb = fanoutAllocatedMbEnd - fanoutAllocatedMbStart;
        } else {
          fanoutAllocatedMb = Math.max(0f, AutorouteRuntimeMetrics.allocatedMemoryMbSnapshot(job));
        }

        float fanoutPeakHeapMb =
            Math.max(fanoutPeakHeapMbObserved[0], AutorouteRuntimeMetrics.currentHeapUsageMb());
        fanoutPeakHeapMb =
            Math.max(fanoutPeakHeapMb, AutorouteRuntimeMetrics.peakHeapMbSnapshot(job));
        BatchFanout.EscapeStatistics finalEscape = fanoutSummary.escapeStatistics();
        String fanoutCompletionStatus =
            fanoutSummary.isTimedOut()
                ? "completed with timeout:"
                : (router.thread.isStopAutoRouterRequested() ? "interrupted:" : "completed:");
        String fanoutSummaryMessage =
            String.format(
                java.util.Locale.US,
                "Fanout stage %s started with %d total SMD pins, completed in %.2f seconds, "
                    + "escaped pins: %d/%d (%.1f%%), using %.2f total CPU seconds, "
                    + "%.2f GB total allocated, and %.1f MB peak heap usage.",
                fanoutCompletionStatus,
                finalEscape.totalSmdPins(),
                fanoutSummary.totalDurationMillis() / 1000.0,
                finalEscape.escapedCount(),
                finalEscape.totalSmdPins(),
                finalEscape.escapedPercentage(),
                fanoutCpuSecondsUsed,
                fanoutAllocatedMb / 1024.0f,
                fanoutPeakHeapMb);
        job.logInfo(fanoutSummaryMessage);
      }
    }

    if (fanoutBeforeStats != null) {
      BoardStatistics fanoutAfterStats = router.board.getStatistics();
      RoutingResultManifest.PhaseDetail phase = router.phaseMetrics.fanout;
      phase.before = new RoutingResultManifest.PhaseSnapshot();
      phase.before.boardStatistics = fanoutBeforeStats;
      phase.before.scoreSource = "not_applicable";
      phase.after = new RoutingResultManifest.PhaseSnapshot();
      phase.after.boardStatistics = fanoutAfterStats;
      phase.after.scoreSource = "not_applicable";
      phase.durationSeconds =
          (float) (Duration.between(fanoutStageStart, Instant.now()).toMillis() / 1000.0);
      float fanoutStageCpuEnd = AutorouteRuntimeMetrics.currentThreadCpuSeconds();
      if (fanoutStageCpuStart >= 0f && fanoutStageCpuEnd >= fanoutStageCpuStart) {
        phase.cpuSeconds = fanoutStageCpuEnd - fanoutStageCpuStart;
      }
    }

    int currentUnrouted = calculateIncompleteCount(router.board);
    boolean isRouterEnabled =
        router.settings.getRunRouter()
            && (router.settings.autorouter.maxPasses == null
                || router.settings.autorouter.maxPasses >= 0);
    Instant autorouterStageStart = null;
    float autorouterCpuStart = -1f;
    float autorouterAllocatedStart = -1f;
    BoardStatistics autorouterBeforeStats = null;
    if (isRouterEnabled) {
      autorouterStageStart = Instant.now();
      autorouterCpuStart = AutorouteRuntimeMetrics.currentThreadCpuSeconds();
      autorouterAllocatedStart = AutorouteRuntimeMetrics.currentThreadAllocatedMb();
      autorouterBeforeStats = router.board.getStatistics();
      float routerScoreBefore = autorouterBeforeStats.getRouterScore(job.routerSettings);
      job.logInfo(
          String.format(
              java.util.Locale.US,
              "Auto-routing stage started on board '%s' with baseline score %.2f for %d "
                  + "unrouted item%s.",
              router.board.getHash(),
              routerScoreBefore,
              currentUnrouted,
              currentUnrouted == 1 ? "" : "s"));
    }
    boolean continueAutorouting = isRouterEnabled;
    if (isRouterEnabled) {
      router.passLoopStartHash = router.board.getHash();
      if (router.repeatsEarlierPassLoop(router.passLoopStartHash)) {
        router.lastStopReason = BatchAutorouter.StopReason.REPEATED;
        continueAutorouting = false;
        job.logInfo(
            "Pass loop skipped: fanout left the board an earlier pass loop with the same settings started on.");
      }
    }

    int currentPass = 1;
    int passesCompleted = 0;
    // autorouter.max_work is the job's budget: this loop starts with what the job's earlier pass
    // loops (the default configuration's, earlier fallback attempts') spent. Its search steps are
    // the router's search step meter, the count the fallback search budget reads.
    final long workBase = job.workSpent;
    final long stepsStart = router.searchSteps.steps();
    final double passWeight = workWeight(router.settings.autorouter.workPassWeight);
    final double unroutedWeight = workWeight(router.settings.autorouter.workUnroutedWeight);
    // pour fill work on this thread, which runs the pass loop (FillWorkMeter)
    final double fillWeight = workWeight(router.settings.autorouter.workFillWeight);
    final long fillStart = FillWorkMeter.count();
    // shape search tree work on this thread (TreeWorkMeter): room completion and overlap queries,
    // what routing a connection costs beyond its search steps
    final double treeWeight = workWeight(router.settings.autorouter.workTreeWeight);
    final long treeStart = TreeWorkMeter.count();
    final java.util.function.LongSupplier meteredWork =
        () ->
            fillWork(fillWeight, FillWorkMeter.count() - fillStart)
                + fillWork(treeWeight, TreeWorkMeter.count() - treeStart);
    final int boardPins =
        (passWeight > 0 || unroutedWeight > 0) ? router.board.getPins().size() : 0;
    double passWork = 0; // the weighted per-pass terms of the passes started
    int consecutiveNoImprovementPasses = 0;
    boolean fanoutRecoveryApplied = false;
    int lastMileAttempts = 0;
    float lastBestScore = Float.NEGATIVE_INFINITY; // score at last board-restore or improvement
    float globalBestScore = router.stagnationBaselineScore; // best score seen across all passes
    int passOfBestScore = 0; // pass where globalBestScore was achieved
    int incompleteCountAtBestScore = 0; // incomplete count when globalBestScore was recorded
    final int stagnationPassLimit =
        (router.settings.autorouter != null
                && router.settings.autorouter.stagnationPassLimit != null)
            ? router.settings.autorouter.stagnationPassLimit
            : BatchAutorouter.STAGNATION_PASS_LIMIT;
    // Track board hashes that have already been routed. If the board does not change between
    // two consecutive passes (same hash at pass start), the router is making no progress and
    // would produce identical decisions with identical ripup budgets — stop immediately rather
    // than waiting for the full stagnation window. This mirrors the v1.9 behaviour and catches
    // the degenerate case where plane-net items repeatedly fail or are inserted+removed each
    // pass without updating the board state.
    Set<String> alreadyRoutedBoardHashes = new java.util.HashSet<>();
    while (continueAutorouting && !router.thread.isStopAutoRouterRequested()) {
      String currentBoardHash = router.board.getHash();

      // Same-hash stop disabled because ripup budgets and random seeds change per-pass, making
      // progress possible in later passes.
      // if (alreadyRoutedBoardHashes.contains(currentBoardHash)) {
      //   job.logInfo("Board state has not changed since pass #" + (currentPass - 1)
      //       + " (hash " + currentBoardHash + "). The auto-router cannot make further progress;
      // stopping.");
      //   thread.request_stop_auto_router();
      //   break;
      // }
      // alreadyRoutedBoardHashes.add(currentBoardHash);

      final Long maxWork = router.settings.autorouter.maxWork;
      long workDone =
          workBase
              + (router.searchSteps.steps() - stepsStart)
              + (long) passWork
              + meteredWork.getAsLong();
      if (maxWork != null && maxWork > 0 && workDone >= maxWork) {
        job.logInfo(
            String.format(
                java.util.Locale.US,
                "Stopping the auto-router before pass #%d: its work budget is spent (%d of %d "
                    + "work units).",
                currentPass,
                workDone,
                maxWork));
        stopFor(BatchAutorouter.StopReason.WORK_BUDGET);
        break;
      }
      if (router.settings.autorouter.maxPasses != null
          && router.settings.autorouter.maxPasses > 0
          && currentPass > router.settings.autorouter.maxPasses) {
        stopFor(BatchAutorouter.StopReason.MAX_PASSES);
        break;
      }
      if (router.searchStepLimit > 0 && router.searchSteps.steps() >= router.searchStepLimit) {
        job.logInfo(
            "Stopping the auto-router before pass #"
                + currentPass
                + ": its search budget of "
                + router.searchStepLimit
                + " steps is used up ("
                + router.searchSteps.steps()
                + ").");
        stopFor(BatchAutorouter.StopReason.SEARCH_BUDGET);
        break;
      }

      // the pass starts: its per-pass work terms count
      if (passWeight > 0 || unroutedWeight > 0) {
        passWork +=
            passWeight * boardPins
                + (unroutedWeight > 0
                    ? unroutedWeight * calculateIncompleteCount(router.board) * (double) boardPins
                    : 0.0);
      }

      job.setCurrentPass(currentPass);

      router.fireTaskStateChangedEvent(
          new TaskStateChangedEvent(router, TaskState.RUNNING, currentPass, currentBoardHash));

      bh.add(router.board, router.board.getStatistics().getRouterScore(job.routerSettings));

      FRLogger.traceEntry(
          "BatchAutorouter.autoroute_pass #"
              + currentPass
              + " on board '"
              + currentBoardHash
              + "'");

      // the same count, checked by the pass before each item (the per-pass terms of this pass are
      // already in passWork)
      final double passWorkNow = passWork;
      router.workBudgetSpent =
          (maxWork != null && maxWork > 0)
              ? () ->
                  workBase
                          + (router.searchSteps.steps() - stepsStart)
                          + (long) passWorkNow
                          + meteredWork.getAsLong()
                      >= maxWork
              : null;
      router.workLeft =
          (maxWork != null && maxWork > 0)
              ? () ->
                  maxWork
                      - (workBase
                          + (router.searchSteps.steps() - stepsStart)
                          + (long) passWorkNow
                          + meteredWork.getAsLong())
              : null;
      router.meteredWork = (maxWork != null && maxWork > 0) ? meteredWork : null;
      continueAutorouting = autoroutePass(currentPass);
      router.workBudgetSpent = null;
      router.workLeft = null;
      router.meteredWork = null;
      final boolean stoppedByWork = router.passStoppedByWork;

      if (router.lastPassFailure != null) {
        // The pass stopped part way, possibly inside an insertion: continue from the board it
        // started on, not from whatever state the exception left behind.
        RoutingBoard boardBeforePass = bh.restoreLastAdded();
        if (boardBeforePass != null) {
          router.board = boardBeforePass;
          board = router.board;
        }
        job.logWarning(
            "Auto-routing pass #"
                + currentPass
                + " failed; the auto-router stopped "
                + (boardBeforePass != null
                    ? "with the board from the start of that pass."
                    : "with the board as the failure left it."));
        stopFor(BatchAutorouter.StopReason.ERROR);
        break;
      }
      passesCompleted = currentPass;
      long passSteps = router.searchSteps.steps() - stepsStart;
      long passFill = FillWorkMeter.count() - fillStart;
      long passTree = TreeWorkMeter.count() - treeStart;
      job.workSpent = workBase + passSteps + (long) passWork + meteredWork.getAsLong();
      job.logInfo(
          String.format(
              java.util.Locale.US,
              "Auto-routing pass #%d: %d search steps and %d work units so far in the job, %d pour"
                  + " fill work and %d tree nodes in the pass loop.",
              currentPass,
              passSteps,
              job.workSpent,
              passFill,
              passTree));
      if (stoppedByWork) {
        // the pass stopped part way on the work budget: the loop ends here, and the best board
        // seen (below) is the result
        job.logInfo(
            "Stopping the auto-router in pass #"
                + currentPass
                + ": its work budget is spent ("
                + job.workSpent
                + " of "
                + maxWork
                + " work units).");
        stopFor(BatchAutorouter.StopReason.WORK_BUDGET);
        break;
      }

      BoardStatistics boardStatisticsAfter = router.board.getStatistics();
      float boardScoreAfter = boardStatisticsAfter.getRouterScore(job.routerSettings);

      if ((bh.size() >= STOP_AT_PASS_MINIMUM) || (router.thread.isStopAutoRouterRequested())) {
        if (((currentPass % STOP_AT_PASS_MODULO == 0) && (currentPass >= STOP_AT_PASS_MINIMUM))
            || (router.thread.isStopAutoRouterRequested())) {
          // Check if the score improved compared to the previous passes, restore a
          // previous board if not. Use strict ">" so that equally-scored boards do NOT
          // trigger a restore — if every board has the same (possibly zero) score the old
          // ">=" test would restore on every check cycle, growing the history unboundedly
          // and never stopping.
          if (bh.getMaxScore() > boardScoreAfter) {
            var boardToRestore = bh.restoreBoard(MAX_RESTORES_OF_A_BOARD);
            if (boardToRestore == null) {
              job.logInfo(
                  "The router was not able to improve the board, stopping the auto-router.");
              stopFor(BatchAutorouter.StopReason.NO_IMPROVEMENT);
              break;
            }

            router.board = boardToRestore;
            board = router.board;
            router.resetAntiOscillationState();
            var boardStatistics = router.board.getStatistics();
            // Reset pass-local stagnation counter when restoring a previous board state
            consecutiveNoImprovementPasses = 0;
            boardStatisticsAfter = boardStatistics;
            boardScoreAfter = boardStatisticsAfter.getRouterScore(job.routerSettings);
            lastBestScore = boardScoreAfter;
            currentBoardHash = router.board.getHash();
            // Reset the same-hash set after a board restore: the restored board will be
            // routed with a higher ripup budget on subsequent passes, so earlier routing
            // decisions from the same hash may no longer apply.
            alreadyRoutedBoardHashes.clear();
            job.logDebug(
                "Restoring an earlier board that has the score of "
                    + FRLogger.formatScore(
                        boardScoreAfter,
                        boardStatisticsAfter.connections.incompleteCount,
                        boardStatisticsAfter.clearanceViolations.totalCount)
                    + ".");
          }
        }
      }
      double autorouterPassDuration =
          FRLogger.traceExit(
              "BatchAutorouter.autoroute_pass #"
                  + currentPass
                  + " on board '"
                  + currentBoardHash
                  + "'");

      String passCompletedMessage =
          String.format(
              java.util.Locale.US,
              "Auto-routing pass #%d on board '%s' was completed in %.2f seconds with score %s",
              currentPass,
              currentBoardHash,
              autorouterPassDuration,
              FRLogger.formatScore(
                  boardScoreAfter,
                  boardStatisticsAfter.connections.incompleteCount,
                  boardStatisticsAfter.clearanceViolations.totalCount));
      passCompletedMessage += " after " + router.searchSteps.steps() + " search steps";
      if (job.resourceUsage.cpuTimeUsed > 0) {
        passCompletedMessage +=
            String.format(
                java.util.Locale.US,
                ", using %.2f CPU seconds and the job allocated %.2f GB of memory so far.",
                job.resourceUsage.cpuTimeUsed,
                job.resourceUsage.maxMemoryUsed / 1024.0f);
      } else {
        passCompletedMessage += ".";
      }
      if (!isOptimizerAutorouter) {
        job.logInfo(passCompletedMessage);
      }

      logUnroutedBreakdown(currentPass);

      // Stagnation detection: abort when the normalized score hasn't improved by
      // at least STAGNATION_SCORE_THRESHOLD over STAGNATION_PASS_LIMIT consecutive
      // passes. This now fires whenever the router is still actively running
      // (continueAutorouting == true) after the mandatory minimum passes, regardless
      // of incompleteCount.  The old condition guarded on incompleteCount > 0, which
      // caused the check to be bypassed — and the counter to be silently reset — for
      // boards where DRC shows 0 incompletes but the router keeps cycling (e.g. when
      // plane-net false-work items kept autoroutePass() returning true).  If the
      // board is genuinely done (continueAutorouting == false) the while-loop exits
      // naturally and we never reach this block.
      if (currentPass >= STOP_AT_PASS_MINIMUM && continueAutorouting) {

        // --- Pass-local counter (resets after board restores) ---
        if (boardScoreAfter > lastBestScore + STAGNATION_SCORE_THRESHOLD) {
          consecutiveNoImprovementPasses = 0;
          lastBestScore = boardScoreAfter;
        } else {
          consecutiveNoImprovementPasses++;

          // One-time recovery for fanout-enabled jobs: aggressively remove tails, including
          // fanout vias, when score plateaus with remaining incompletes. This gives the
          // autorouter a chance to escape local dead-ends introduced by pre-fanout geometry
          // while keeping fanout enabled as the default behavior.
          if (router.settings.isFanoutEnabled()
              && !fanoutRecoveryApplied
              && boardStatisticsAfter.connections.incompleteCount > 0
              && consecutiveNoImprovementPasses >= FANOUT_RECOVERY_STAGNATION_PASSES) {
            final int incompletesBeforeRecovery = boardStatisticsAfter.connections.incompleteCount;
            removeTails(Item.StopConnectionOption.NONE);
            boardStatisticsAfter = router.board.getStatistics();
            boardScoreAfter = boardStatisticsAfter.getRouterScore(job.routerSettings);
            lastBestScore = boardScoreAfter;
            consecutiveNoImprovementPasses = 0;
            passOfBestScore = currentPass;
            fanoutRecoveryApplied = true;
            alreadyRoutedBoardHashes.clear();
            job.logDebug(
                "Applied one-time fanout recovery cleanup (removed fanout tails/vias). "
                    + "Incompletes: "
                    + incompletesBeforeRecovery
                    + " -> "
                    + boardStatisticsAfter.connections.incompleteCount
                    + ".");
          }

          int incompleteNow = boardStatisticsAfter.connections.incompleteCount;
          if (incompleteNow > 0
              && incompleteNow <= LAST_MILE_INCOMPLETE_LIMIT
              && lastMileAttempts < LAST_MILE_MAX_ATTEMPTS
              && consecutiveNoImprovementPasses >= LAST_MILE_STAGNATION_PASSES) {
            int removed = LastMileBlockerRipup.ripBlockers(router.board, router.ripupMemory);
            lastMileAttempts++;
            if (removed > 0) {
              boardStatisticsAfter = router.board.getStatistics();
              boardScoreAfter = boardStatisticsAfter.getRouterScore(job.routerSettings);
              lastBestScore = boardScoreAfter;
              consecutiveNoImprovementPasses = 0;
              alreadyRoutedBoardHashes.clear();
              job.logInfo(
                  "Last-mile rip-up removed "
                      + removed
                      + " blocking trace(s) or via(s) around "
                      + incompleteNow
                      + " remaining connection(s).");
            }
          }

          if (stagnationPassLimit > 0 && consecutiveNoImprovementPasses >= stagnationPassLimit) {
            String report = buildUnroutedConnectionsReport();
            job.logInfo(
                "The router's score ("
                    + FRLogger.defaultFloatFormat.format(boardScoreAfter)
                    + ") has not improved by more than "
                    + STAGNATION_SCORE_THRESHOLD
                    + " points in the last "
                    + stagnationPassLimit
                    + " passes ("
                    + boardStatisticsAfter.connections.incompleteCount
                    + " item"
                    + (boardStatisticsAfter.connections.incompleteCount == 1 ? "" : "s")
                    + " still unconnected). Stopping the auto-router.\n"
                    + "The following connections could not be routed -- please review your design "
                    + "(e.g. check pad clearances, trace width rules, and available routing "
                    + "space):\n"
                    + report);
            stopFor(BatchAutorouter.StopReason.STAGNATION);
            break;
          }
        }

        // --- Global best tracker (not reset by board restores) ---
        // Stops the router if no pass anywhere has meaningfully improved the score
        // in the last stagnationPassLimit passes, even across board-restore cycles.
        if (boardScoreAfter > globalBestScore + STAGNATION_SCORE_THRESHOLD) {
          globalBestScore = boardScoreAfter;
          passOfBestScore = currentPass;
          incompleteCountAtBestScore = boardStatisticsAfter.connections.incompleteCount;
        } else if (stagnationPassLimit > 0
            && (currentPass - passOfBestScore) >= stagnationPassLimit) {
          String report = buildUnroutedConnectionsReport();
          job.logInfo(
              "The router's best score ("
                  + FRLogger.defaultFloatFormat.format(globalBestScore)
                  + ") has not improved by more than "
                  + STAGNATION_SCORE_THRESHOLD
                  + " points since pass #"
                  + passOfBestScore
                  + ". Stopping the auto-router after "
                  + currentPass
                  + " passes ("
                  + incompleteCountAtBestScore
                  + " item"
                  + (incompleteCountAtBestScore == 1 ? "" : "s")
                  + " still unconnected).\n"
                  + "The following connections could not be routed -- please review your design "
                  + "(e.g. check pad clearances, trace width rules, and available routing space):\n"
                  + report);
          stopFor(BatchAutorouter.StopReason.STAGNATION);
          break;
        }

      } else if (boardStatisticsAfter.connections.incompleteCount == 0
          && boardScoreAfter > STAGNATION_SCORE_THRESHOLD) {
        // Board is fully routed AND has a positive score (genuine success).
        // A fully-routed board with score == 0 (e.g. caused by clearance violations
        // from plane routing) must NOT reset the stagnation counter; it should keep
        // accumulating until the global tracker fires.
        consecutiveNoImprovementPasses = 0;
        lastBestScore = boardScoreAfter;
      }

      // check if there are still unrouted items
      if (continueAutorouting && !router.thread.isStopAutoRouterRequested()) {
        currentPass++;
      }
    }
    // The job's work includes all this loop spent: also steps after its last pass's line and the
    // terms of a pass that started but did not complete.
    job.workSpent =
        workBase
            + (router.searchSteps.steps() - stepsStart)
            + (long) passWork
            + meteredWork.getAsLong();

    // Ensure we finish with the best board ever seen during this routing session.
    // When stagnation or the max-pass limit fires, the loop exits with the board from the last
    // completed pass, which may be worse than an earlier pass that was recorded in the history.
    BoardStatistics currentStats = router.board.getStatistics();
    float currentFinalScore = currentStats.getRouterScore(job.routerSettings);
    float bestHistoryScore = bh.getMaxScore();
    if (bestHistoryScore > currentFinalScore) {
      RoutingBoard bestBoard = bh.restoreBestBoard();
      if (bestBoard != null) {
        router.board = bestBoard;
        BoardStatistics bestStats = router.board.getStatistics();
        job.logDebug(
            "The final board state (score "
                + FRLogger.formatScore(
                    currentFinalScore,
                    currentStats.connections.incompleteCount,
                    currentStats.clearanceViolations.totalCount)
                + ") is worse than the best board seen during routing (score "
                + FRLogger.formatScore(
                    bestStats.getRouterScore(job.routerSettings),
                    bestStats.connections.incompleteCount,
                    bestStats.clearanceViolations.totalCount)
                + "). Restoring the best board as the final result.");
      }
    }

    job.board = router.board;

    if (router.lastStopReason == null) {
      if (!thread.isStopAutoRouterRequested()) {
        router.lastStopReason = BatchAutorouter.StopReason.COMPLETED;
      } else if (job.isTimedOut()) {
        router.lastStopReason = BatchAutorouter.StopReason.TIMED_OUT;
      } else {
        router.lastStopReason = BatchAutorouter.StopReason.CANCELLED;
      }
    }

    boolean endedOnItsOwn =
        switch (router.lastStopReason) {
          case COMPLETED, MAX_PASSES, WORK_BUDGET, SEARCH_BUDGET, STAGNATION, NO_IMPROVEMENT ->
              true;
          default -> false;
        };
    if (isRouterEnabled && endedOnItsOwn) {
      // clean up dangling tails and unused orphan fanout vias when autorouting finishes normally.
      removeTails(Item.StopConnectionOption.NONE);
    }

    if (isRouterEnabled && autorouterBeforeStats != null) {
      BoardStatistics autorouterAfterStats = router.board.getStatistics();
      RoutingResultManifest.PhaseDetail phase = router.phaseMetrics.autorouter;
      phase.before =
          RoutingResultManifest.PhaseSnapshot.fromBoardStatistics(
              autorouterBeforeStats, job.routerSettings, "current");
      phase.before.score = phase.before.routerScore;
      phase.after =
          RoutingResultManifest.PhaseSnapshot.fromBoardStatistics(
              autorouterAfterStats, job.routerSettings, "current");
      phase.after.score = phase.after.routerScore;
      phase.passesCompleted = passesCompleted;
      phase.stopReason = RoutingResultManifest.stopReason(router.lastStopReason);
      phase.durationSeconds =
          (float) (Duration.between(autorouterStageStart, Instant.now()).toMillis() / 1000.0);
      float autorouterCpuEnd = AutorouteRuntimeMetrics.currentThreadCpuSeconds();
      if (autorouterCpuStart >= 0f && autorouterCpuEnd >= autorouterCpuStart) {
        phase.cpuSeconds = autorouterCpuEnd - autorouterCpuStart;
      }
      float autorouterAllocatedEnd = AutorouteRuntimeMetrics.currentThreadAllocatedMb();
      if (autorouterAllocatedStart >= 0f && autorouterAllocatedEnd >= autorouterAllocatedStart) {
        phase.totalAllocatedGb = (autorouterAllocatedEnd - autorouterAllocatedStart) / 1024.0f;
      }
      phase.peakHeapMb = AutorouteRuntimeMetrics.peakHeapMbSnapshot(job);
    }

    bh.clear();

    if (router.startNeckedRouted + router.startNeckedFailed > 0) {
      job.logInfo(
          "Start necked: "
              + router.startNeckedRouted
              + " connection(s) of nets that needed the neck before routed at the neck width without a class-width search, "
              + router.startNeckedFailed
              + " did not and went on to the class-width search.");
    }

    if (router.pourJoins > 0) {
      job.logInfo(
          "Pour joins: "
              + router.pourJoins
              + " connection attempt(s) with a fill of their own net at both ends, searched at class"
              + " width only (no necked start, need or necked retry).");
    }

    if (router.startCurrentAtClass > 0) {
      job.logInfo(
          "Start at class width: "
              + router.startCurrentAtClass
              + " connection(s) of nets with a planned current that needed the neck before, 0 started"
              + " necked.");
    }

    if (router.needRetryRouted + router.needRetryFailed > 0) {
      job.logInfo(
          "Need-width retry: "
              + router.needRetryRouted
              + " connection(s) that failed at class width routed at their net's current need, "
              + router.needRetryFailed
              + " fell to the neck width.");
      StringBuilder byNet = new StringBuilder();
      for (var e : router.needRetryByNet.entrySet()) {
        app.freerouting.rules.Net net = router.board.rules.nets.get(e.getKey());
        int[] c = e.getValue();
        byNet
            .append(byNet.length() > 0 ? "; " : "")
            .append(net != null ? net.name : "#" + e.getKey())
            .append(' ')
            .append(c[0])
            .append('/')
            .append(c[1])
            .append(" (neck routed ")
            .append(c[2])
            .append(", out of time ")
            .append(c[3])
            .append(')');
      }
      job.logInfo("Need-width retry by net (routed/failed): " + byNet);
    }

    // Print all profiling results at the end of session
    PerformanceProfiler.printResults();
    PerformanceProfiler.reset();

    TaskState endState =
        switch (router.lastStopReason) {
          case TIMED_OUT -> TaskState.TIMED_OUT;
          case CANCELLED, ERROR -> TaskState.CANCELLED;
          default -> TaskState.FINISHED;
        };
    router.fireTaskStateChangedEvent(
        new TaskStateChangedEvent(router, endState, currentPass, router.board.getHash()));
  }

  private void logUnroutedBreakdown(int currentPass) {
    if (!FRLogger.isTraceEnabled()) {
      return;
    }
    NetRoutingLedger ledger = router.board.routingLedger();
    StringBuilder perNetBreakdown = new StringBuilder();
    for (int netNumber : ledger.incompleteNetNumbers()) {
      int netIncomplete = ledger.incompleteCount(netNumber);
      FRLogger.trace(
          "BatchAutorouter.autoroute_pass",
          "compare_unrouted_net",
          "pass=" + currentPass + ", net=" + netNumber + ", incomplete=" + netIncomplete,
          "Net #" + netNumber,
          new Point[0]);
      if (!perNetBreakdown.isEmpty()) {
        perNetBreakdown.append(',');
      }
      perNetBreakdown.append(netNumber).append('=').append(netIncomplete);
    }
    FRLogger.trace(
        "BatchAutorouter.autoroute_pass",
        "compare_unrouted_breakdown",
        "pass="
            + currentPass
            + ", total="
            + ledger.incompleteCount()
            + ", breakdown="
            + perNetBreakdown,
        "",
        new Point[0]);
  }

  private int calculateIncompleteCount(RoutingBoard board) {
    return router.calculateIncompleteCount(board);
  }

  private void removeTails(Item.StopConnectionOption option) {
    router.removeTails(option);
  }

  private boolean autoroutePass(int passNo) {
    return router.autoroutePass(passNo);
  }

  private String buildUnroutedConnectionsReport() {
    return router.buildUnroutedConnectionsReport();
  }

  /** A work weight's value; unset, zero, negative or NaN count as 0. */
  private static double workWeight(Double w) {
    return w == null || !(w > 0) ? 0.0 : w;
  }

  /** The work units of {@code fill} units of pour fill work (FillWorkMeter) at {@code weight}. */
  static long fillWork(double weight, long fill) {
    return weight > 0 ? Math.round(weight * fill) : 0;
  }

  /**
   * Records why the loop stops on its own criterion. The caller leaves the loop; the decision is
   * not a stop request, so the thread's stop flags keep meaning that someone asked the job to stop.
   */
  private void stopFor(BatchAutorouter.StopReason reason) {
    if (router.lastStopReason == null) {
      router.lastStopReason = reason;
    }
  }
}
