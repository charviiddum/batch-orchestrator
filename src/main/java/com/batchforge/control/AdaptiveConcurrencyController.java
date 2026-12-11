package com.batchforge.control;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.function.LongSupplier;

import com.batchforge.config.ConcurrencyProperties;
import com.batchforge.config.ConcurrencyProperties.RateControl;

/**
 * Adapts how hard BatchForge pushes the provider. Three modes ({@link ConcurrencyMode}):
 *
 * <h2>ADAPTIVE: AIMD on the in-flight limit (integer)</h2>
 * <ul>
 *   <li><b>HTTP 429</b> (immediate): {@code limit = max(min, round(limit * rateLimitDecreaseFactor))}, where
 *       round is FLOOR or CEIL ({@link DecreaseRounding}). A cooldown follows: 429s arriving during it come from
 *       requests sent before the decrease took effect, so reacting to each would collapse the limit.</li>
 *   <li><b>Window of {@code successWindow} successes</b>: mean latency above {@code latencyThresholdMs} means the
 *       provider is queueing, so {@code limit = round(limit * latencyDecreaseFactor)}; otherwise {@code limit + 1}.</li>
 *   <li>Other errors (5xx, timeouts, 400) are neutral.</li>
 * </ul>
 *
 * <h2>ADAPTIVE_RATE: AIMD on requests per second (real number)</h2>
 * Benchmark v1/v2 showed the integer limit's weakness: after the provider dropped to 5 req/s the sustainable
 * concurrency was ~1.2, so the controller alternated between 1 (too slow) and 2 (rejected). In this mode the
 * in-flight limit stays at its maximum and {@link ClientRateLimiter} paces requests instead:
 * <ul>
 *   <li><b>Slow start</b>: the rate doubles every {@code window} successes until the first 429 or latency
 *       signal, so a fast provider is reached in a few windows instead of +0.5 at a time.</li>
 *   <li><b>HTTP 429</b>: {@code rate = max(min, min(rate * decreaseFactor, acceptedLastSecond * measuredFactor))}
 *       where acceptedLastSecond counts provider responses that were not 429s. When the provider's limit
 *       collapses, the rate lands near the new limit in one step instead of several halvings. One decrease per
 *       {@code cooldownMs}.</li>
 *   <li><b>Window of {@code window} successes</b>: latency above the threshold multiplies the rate by
 *       {@code latencyDecreaseFactor}; otherwise {@code rate + additiveIncrease}.</li>
 * </ul>
 * The parameters were chosen with a model calibrated against measured runs (docs/simulation) and must be
 * confirmed by benchmark v3.
 *
 * <h2>All modes</h2>
 * With {@code pauseOnRetryAfter}, a 429 carrying Retry-After pauses the whole gate until it expires. Without it,
 * Retry-After only delays the rejected task; the freed slot immediately sends the next task, which is rejected
 * again (benchmark v1: 45,780 rejections per 1,000 tasks at fixed concurrency 16).
 *
 * <p>Thread-safe: all state changes happen under this object's monitor.
 */
public class AdaptiveConcurrencyController {

    /** A limit change ("from"/"to" are slots) or, in ADAPTIVE_RATE mode, a rate change (requests/second). */
    public record Event(long timestampMs, double from, double to, String reason) {
    }

    public record Snapshot(ConcurrencyMode mode, DecreaseRounding decreaseRounding, int limit, int inFlight,
                           int min, int max, long increases, long decreases, long rateLimitSignals,
                           long ignoredDuringCooldown, List<Event> recentEvents, boolean pauseOnRetryAfter,
                           long pauses, long pausedRemainingMs, Double rate, boolean slowStart,
                           long latencyThresholdMs) {
    }

    private static final int HISTORY_SIZE = 500;

    private final ConcurrencyGate gate;
    private final ClientRateLimiter limiter;
    private final ConcurrencyProperties props;
    private final RateControl rc;
    private final int initialLimit;
    private final int min;
    private final int max;
    private final LongSupplier clockMs;

    private ConcurrencyMode mode;
    private DecreaseRounding rounding;
    private boolean pauseOnRetryAfter;
    private long latencyThresholdMs;

    // ADAPTIVE state
    private int windowSuccesses;
    private long windowLatencySumMs;
    private long lastDecreaseMs = Long.MIN_VALUE / 2;

    // ADAPTIVE_RATE state
    private boolean slowStart;
    private int rateWindowSuccesses;
    private long rateWindowLatencySumMs;
    private long lastRateDecreaseMs = Long.MIN_VALUE / 2;
    private final Deque<Long> acceptedAtMs = new ArrayDeque<>();

    private long increases;
    private long decreases;
    private long rateLimitSignals;
    private long ignoredDuringCooldown;
    private final Deque<Event> history = new ArrayDeque<>();

    public AdaptiveConcurrencyController(ConcurrencyGate gate, ConcurrencyProperties props, int initialLimit,
                                         LongSupplier clockMs) {
        this(gate, new ClientRateLimiter(props.rateOrDefaults().burstSeconds()), props, initialLimit, clockMs);
    }

    public AdaptiveConcurrencyController(ConcurrencyGate gate, ClientRateLimiter limiter,
                                         ConcurrencyProperties props, int initialLimit, LongSupplier clockMs) {
        this.gate = gate;
        this.limiter = limiter;
        this.props = props;
        this.rc = props.rateOrDefaults();
        this.initialLimit = initialLimit;
        this.min = Math.max(gate.minLimit(), props.min());
        this.max = Math.min(gate.maxLimit(), props.max());
        if (min > max) {
            throw new IllegalArgumentException("concurrency min " + min + " > max " + max);
        }
        if (rc.min() <= 0 || rc.max() < rc.min()) {
            throw new IllegalArgumentException("invalid rate bounds " + rc.min() + ".." + rc.max());
        }
        this.clockMs = clockMs;
        reset();
    }

    /** Restores configured mode, settings and initial limit/rate, and clears all statistics. */
    public synchronized void reset() {
        mode = props.mode();
        rounding = props.decreaseRounding() == null ? DecreaseRounding.CEIL : props.decreaseRounding();
        pauseOnRetryAfter = props.pauseOnRetryAfter();
        latencyThresholdMs = props.latencyThresholdMs();
        resetWindow();
        resetRateWindow();
        lastDecreaseMs = Long.MIN_VALUE / 2;
        lastRateDecreaseMs = Long.MIN_VALUE / 2;
        acceptedAtMs.clear();
        increases = 0;
        decreases = 0;
        rateLimitSignals = 0;
        ignoredDuringCooldown = 0;
        history.clear();
        gate.clearPause();
        apply(clamp(initialLimit), "reset");
        enterMode(null, null);
    }

    // ------------------------------------------------------------------ signals

    public synchronized void onSuccess(long latencyMs) {
        recordAccepted();
        if (mode == ConcurrencyMode.ADAPTIVE) {
            onSuccessConcurrency(latencyMs);
        } else if (mode == ConcurrencyMode.ADAPTIVE_RATE) {
            onSuccessRate(latencyMs);
        }
    }

    /** A provider error other than 429 (5xx, timeout, 400): the provider accepted the request. */
    public synchronized void onProviderError() {
        recordAccepted();
    }

    public synchronized void onRateLimited() {
        onRateLimited(null);
    }

    /** @param retryAfterMs the provider's Retry-After, if it sent one */
    public synchronized void onRateLimited(Long retryAfterMs) {
        rateLimitSignals++;
        if (pauseOnRetryAfter && retryAfterMs != null && retryAfterMs > 0) {
            gate.pauseFor(retryAfterMs);
        }
        if (mode == ConcurrencyMode.ADAPTIVE) {
            if (inCooldown()) {
                ignoredDuringCooldown++;
                return;
            }
            decrease(gate.limit(), props.rateLimitDecreaseFactor(), "HTTP 429");
        } else if (mode == ConcurrencyMode.ADAPTIVE_RATE) {
            if (inRateCooldown()) {
                ignoredDuringCooldown++;
                return;
            }
            int accepted = acceptedLastSecond();
            double current = limiter.rate();
            double target = current * rc.decreaseFactor();
            if (accepted > 0) {
                target = Math.min(target, accepted * rc.measuredFactor());
            }
            decreaseRate(target, "HTTP 429 (provider accepted " + accepted + " in the last second)");
        }
    }

    // ------------------------------------------------------------------ manual control

    public synchronized void configure(ConcurrencyMode newMode, Integer limit) {
        configure(newMode, limit, null, null, null, null);
    }

    public synchronized void configure(ConcurrencyMode newMode, Integer limit, DecreaseRounding newRounding) {
        configure(newMode, limit, newRounding, null, null, null);
    }

    public synchronized void configure(ConcurrencyMode newMode, Integer limit, DecreaseRounding newRounding,
                                       Boolean newPauseOnRetryAfter) {
        configure(newMode, limit, newRounding, newPauseOnRetryAfter, null, null);
    }

    /**
     * Switches mode and optionally changes settings; null arguments leave a setting unchanged.
     *
     * @param limit       FIXED: the in-flight limit. ADAPTIVE: the starting limit. ADAPTIVE_RATE: the in-flight
     *                    cap (default: the maximum).
     * @param initialRate ADAPTIVE_RATE only: the starting rate (default: {@code rate.initial}); restarts slow start
     */
    public synchronized void configure(ConcurrencyMode newMode, Integer limit, DecreaseRounding newRounding,
                                       Boolean newPauseOnRetryAfter, Double initialRate,
                                       Long newLatencyThresholdMs) {
        if (newMode == null) {
            throw new IllegalArgumentException("mode is required");
        }
        if (newRounding != null) {
            rounding = newRounding;
        }
        if (newLatencyThresholdMs != null && newLatencyThresholdMs > 0) {
            latencyThresholdMs = newLatencyThresholdMs;
        }
        if (newPauseOnRetryAfter != null) {
            pauseOnRetryAfter = newPauseOnRetryAfter;
            if (!pauseOnRetryAfter && gate.pausedRemainingMs() > 0) {
                gate.clearPause();
            }
        }
        boolean modeChanged = newMode != mode;
        mode = newMode;
        resetWindow();
        if (mode == ConcurrencyMode.ADAPTIVE_RATE) {
            if (modeChanged || initialRate != null || limit != null) {
                enterMode(limit, initialRate);
            }
        } else {
            limiter.disable();
            if (limit != null) {
                apply(clamp(limit), "manual " + newMode);
            }
        }
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(mode, rounding, gate.limit(), gate.inFlight(), min, max, increases, decreases,
                rateLimitSignals, ignoredDuringCooldown, new ArrayList<>(history), pauseOnRetryAfter,
                gate.pauseCount(), gate.pausedRemainingMs(), limiter.rate(),
                mode == ConcurrencyMode.ADAPTIVE_RATE && slowStart, latencyThresholdMs);
    }

    public synchronized ConcurrencyMode mode() {
        return mode;
    }

    // ------------------------------------------------------------------ ADAPTIVE internals

    private void onSuccessConcurrency(long latencyMs) {
        windowSuccesses++;
        windowLatencySumMs += Math.max(0, latencyMs);
        if (windowSuccesses < props.successWindow()) {
            return;
        }
        long meanLatency = windowLatencySumMs / windowSuccesses;
        resetWindow();
        int current = gate.limit();
        if (meanLatency > latencyThresholdMs) {
            if (inCooldown()) {
                ignoredDuringCooldown++;
                return;
            }
            decrease(current, props.latencyDecreaseFactor(), "latency " + meanLatency + "ms");
        } else if (current < max) {
            increases++;
            apply(Math.min(max, current + props.additiveIncrease()), "success window");
        }
    }

    private void decrease(int current, double factor, String reason) {
        double raw = current * factor;
        int rounded = rounding == DecreaseRounding.FLOOR
                ? (int) Math.floor(raw)
                : Math.min(current - 1, (int) Math.ceil(raw));
        int next = Math.max(min, rounded);
        lastDecreaseMs = clockMs.getAsLong();
        resetWindow();
        if (next < current) {
            decreases++;
            apply(next, reason);
        }
    }

    private boolean inCooldown() {
        return clockMs.getAsLong() - lastDecreaseMs < props.decreaseCooldownMs();
    }

    private void resetWindow() {
        windowSuccesses = 0;
        windowLatencySumMs = 0;
    }

    private void apply(int next, String reason) {
        int previous = gate.limit();
        int applied = gate.setLimit(next);
        if (applied != previous || history.isEmpty()) {
            record(previous, applied, reason);
        }
    }

    private int clamp(int value) {
        return Math.max(min, Math.min(max, value));
    }

    // ------------------------------------------------------------------ ADAPTIVE_RATE internals

    /** Applies the current mode to the gate and the limiter. */
    private void enterMode(Integer inFlightCap, Double initialRate) {
        if (mode == ConcurrencyMode.ADAPTIVE_RATE) {
            apply(inFlightCap == null ? max : clamp(inFlightCap), "rate mode: in-flight cap");
            double start = clampRate(initialRate == null ? rc.initial() : initialRate);
            limiter.enable(start);
            slowStart = rc.slowStart();
            resetRateWindow();
            lastRateDecreaseMs = Long.MIN_VALUE / 2;
            acceptedAtMs.clear();
            record(start, start, "rate mode: start");
        } else {
            limiter.disable();
        }
    }

    private void onSuccessRate(long latencyMs) {
        rateWindowSuccesses++;
        rateWindowLatencySumMs += Math.max(0, latencyMs);
        if (rateWindowSuccesses < rc.window()) {
            return;
        }
        long meanLatency = rateWindowLatencySumMs / rateWindowSuccesses;
        resetRateWindow();
        double current = limiter.rate();
        if (meanLatency > latencyThresholdMs) {
            if (inRateCooldown()) {
                ignoredDuringCooldown++;
                return;
            }
            decreaseRate(current * props.latencyDecreaseFactor(), "latency " + meanLatency + "ms");
        } else if (current < rc.max()) {
            increases++;
            double next = slowStart ? current * 2 : current + rc.additiveIncrease();
            setRate(clampRate(next), slowStart ? "slow start" : "success window");
        }
    }

    private void decreaseRate(double target, String reason) {
        slowStart = false;
        lastRateDecreaseMs = clockMs.getAsLong();
        resetRateWindow();
        double current = limiter.rate();
        double next = clampRate(target);
        if (next < current) {
            decreases++;
            setRate(next, reason);
        }
    }

    private void setRate(double next, String reason) {
        double previous = limiter.rate();
        limiter.setRate(next);
        if (next != previous) {
            record(previous, next, reason);
        }
    }

    private boolean inRateCooldown() {
        return clockMs.getAsLong() - lastRateDecreaseMs < rc.cooldownMs();
    }

    private void resetRateWindow() {
        rateWindowSuccesses = 0;
        rateWindowLatencySumMs = 0;
    }

    private void recordAccepted() {
        if (mode != ConcurrencyMode.ADAPTIVE_RATE) {
            return;
        }
        long now = clockMs.getAsLong();
        acceptedAtMs.addLast(now);
        prune(now);
    }

    private int acceptedLastSecond() {
        prune(clockMs.getAsLong());
        return acceptedAtMs.size();
    }

    private void prune(long now) {
        while (!acceptedAtMs.isEmpty() && acceptedAtMs.peekFirst() <= now - 1000) {
            acceptedAtMs.removeFirst();
        }
    }

    private double clampRate(double value) {
        return Math.max(rc.min(), Math.min(rc.max(), value));
    }

    private void record(double from, double to, String reason) {
        history.addLast(new Event(clockMs.getAsLong(), from, to, reason));
        while (history.size() > HISTORY_SIZE) {
            history.removeFirst();
        }
    }
}
