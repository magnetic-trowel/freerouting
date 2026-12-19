package app.freerouting.datastructures;

/**
 * Class used to cancel a performance critical algorithm after a limit is exceeded.
 *
 * <p>The limit is a deterministic work budget, not wall-clock time: every call of {@link
 * #limitExceeded()} counts as one step, so an algorithm stops at the same point on every machine
 * and under any load. The budget is given in nominal milliseconds.
 */
public class TimeLimit {

  /**
   * Steps per nominal millisecond. The integration build uses 1000 times the upstream value (250)
   * so that search budgets do not bind on real boards; job timeouts and cancellation still stop
   * work.
   */
  private static final long STEPS_PER_MILLISECOND = 250_000;

  private final long maxSteps;
  private final Meter meter;
  private long steps;

  /** Creates a new instance with a budget of milliSeconds nominal milliseconds. */
  public TimeLimit(int milliSeconds) {
    this(milliSeconds, null);
  }

  /**
   * Creates a new instance with a budget of milliSeconds nominal milliseconds whose steps are also
   * counted by {@code meter}, if not null.
   */
  public TimeLimit(int milliSeconds, Meter meter) {
    this(milliSeconds * STEPS_PER_MILLISECOND, meter);
  }

  private TimeLimit(
      long maxSteps, Meter meter, boolean bound, java.util.function.LongSupplier other) {
    this.maxSteps = maxSteps;
    this.meter = meter;
    this.bound = bound;
    this.other = bound ? other : null;
  }

  private TimeLimit(long maxSteps, Meter meter) {
    this(maxSteps, meter, false, null);
  }

  /** Whether a step bound (see {@link #bounded}) and not the nominal budget sets the limit. */
  private final boolean bound;

  /** Work counted against the bound besides the steps (see {@link #bounded}); null: none. */
  private final java.util.function.LongSupplier other;

  /** Whether the bound stopped this limit. */
  private boolean boundHit;

  /**
   * A budget of {@code milliSeconds} nominal milliseconds, lowered to {@code stepBound} steps when
   * that is positive and smaller; its steps are also counted by {@code meter}, if not null.
   */
  public static TimeLimit bounded(int milliSeconds, long stepBound, Meter meter) {
    return bounded(milliSeconds, stepBound, meter, null);
  }

  /**
   * As {@link #bounded(int, long, Meter)}, with {@code other} (if not null) the work units spent
   * besides this limit's steps since it was made, counted against the bound with them: the bound is
   * reached when the steps plus {@code other} pass it.
   */
  public static TimeLimit bounded(
      int milliSeconds, long stepBound, Meter meter, java.util.function.LongSupplier other) {
    long steps = milliSeconds * STEPS_PER_MILLISECOND;
    boolean binds = stepBound > 0 && stepBound < steps;
    return new TimeLimit(binds ? stepBound : steps, meter, binds, other);
  }

  /** Whether a step bound set this limit and the work counted against it reached it. */
  public boolean boundExceeded() {
    return this.boundHit;
  }

  /** Counts one step and returns true, if the budget provided in the constructor is exceeded. */
  public boolean limitExceeded() {
    if (this.meter != null) {
      this.meter.steps++;
    }
    long used = ++steps + (this.other != null ? this.other.getAsLong() : 0);
    if (used > maxSteps) {
      this.boundHit = this.bound;
      return true;
    }
    return false;
  }

  /**
   * Sums the steps of every limit created with it: a deterministic measure of search work across
   * many searches. Not thread-safe; one meter belongs to one single-threaded pass loop.
   */
  public static final class Meter {
    private long steps;

    /** The steps counted so far. */
    public long steps() {
      return this.steps;
    }
  }
}
