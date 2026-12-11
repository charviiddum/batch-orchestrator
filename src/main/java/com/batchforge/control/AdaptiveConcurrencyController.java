package com.batchforge.control;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.function.LongSupplier;

import com.batchforge.config.ConcurrencyProperties;

/**
 * AIMD (additive increase, multiplicative decrease) control of how many provider requests may be in flight.
 *
 * <h2>Signals</h2>
 * <ul>
 *   <li><b>HTTP 429</b> (immediate): {@code limit = max(min, round(limit * rateLimitDecreaseFactor))}, where
 *       round is FLOOR or CEIL ({@link DecreaseRounding}).
 *       A cooldown follows: 429s arriving during it come from requests sent before the decrease took effect,
 *       so reacting to each of them would collapse the limit to the minimum.</li>
 *   <li><b>Window of {@code successWindow} successes</b>: if their mean latency exceeds
 *       {@code latencyThresholdMs}, the provider is slowing down (queueing), so
 *       {@code limit = max(min, round(limit * latencyDecreaseFactor))} (gentler than for a 429);
 *       otherwise {@code limit = min(max, limit + additiveIncrease)}.</li>
 *   <li>Other errors (5xx, timeouts, 400) are neutral: they are retried and say little about capacity.</li>
 * </ul>
 * Any decrease discards the current observation window, so recovery requires a fresh run of healthy successes.
 *
 * <h2>Provider-wide Retry-After</h2>
 * With {@code pauseOnRetryAfter}, a 429 that carries Retry-After pauses the whole gate until it expires, in either
 * mode. Without it, Retry-After only delays the rejected task; the freed slot immediately sends the next task,
 * which is rejected again (measured in benchmark v1: 45,780 rejections per 1,000 tasks at fixed concurrency 16).
 *
 * <h2>Why a gate and not the executor</h2>
 * The worker pool has a fixed number of threads; this controller only changes {@link ConcurrencyGate}'s limit.
 * Lowering it never interrupts in-flight calls: new calls simply wait until enough have finished.
 *
 * <p>This limits concurrency, not requests or tokens per minute. Under a pure RPM limit the right concurrency
 * is roughly {@code rpm/60 x latency}; AIMD discovers it empirically. A token bucket would be the direct tool.
 *
 * <p>Thread-safe: all state changes happen under this object's monitor.
 */
public class AdaptiveConcurrencyController {

    public record Event(long timestampMs, int from, int to, String reason) {
    }

    public record Snapshot(ConcurrencyMode mode, DecreaseRounding decreaseRounding, int limit, int inFlight,
                           int min, int max, long increases, long decreases, long rateLimitSignals,
                           long ignoredDuringCooldown, List<Event> recentEvents, boolean pauseOnRetryAfter,
                           long pauses, long pausedRemainingMs) {
    }

    private static final int HISTORY_SIZE = 500;

    private final ConcurrencyGate gate;
    private final ConcurrencyProperties props;
    private final int initialLimit;
    private final int min;
    private final int max;
    private final LongSupplier clockMs;

    private ConcurrencyMode mode;
    private DecreaseRounding rounding;
    private boolean pauseOnRetryAfter;
    private int windowSuccesses;
    private long windowLatencySumMs;
    private long lastDecreaseMs = Long.MIN_VALUE / 2;
    private long increases;
    private long decreases;
    private long rateLimitSignals;
    private long ignoredDuringCooldown;
    private final Deque<Event> history = new ArrayDeque<>();

    public AdaptiveConcurrencyController(ConcurrencyGate gate, ConcurrencyProperties props, int initialLimit,
                                         LongSupplier clockMs) {
        this.gate = gate;
        this.props = props;
        this.initialLimit = initialLimit;
        this.min = Math.max(gate.minLimit(), props.min());
        this.max = Math.min(gate.maxLimit(), props.max());
        if (min > max) {
            throw new IllegalArgumentException("concurrency min " + min + " > max " + max);
        }
        this.clockMs = clockMs;
        reset();
    }

    /** Restores configured mode and initial limit and clears all statistics. */
    public synchronized void reset() {
        mode = props.mode();
        rounding = props.decreaseRounding() == null ? DecreaseRounding.CEIL : props.decreaseRounding();
        pauseOnRetryAfter = props.pauseOnRetryAfter();
        gate.clearPause();
        windowSuccesses = 0;
        windowLatencySumMs = 0;
        lastDecreaseMs = Long.MIN_VALUE / 2;
        increases = 0;
        decreases = 0;
        rateLimitSignals = 0;
        ignoredDuringCooldown = 0;
        history.clear();
        apply(clamp(initialLimit), "reset");
    }

    // ------------------------------------------------------------------ signals

    public synchronized void onSuccess(long latencyMs) {
        if (mode != ConcurrencyMode.ADAPTIVE) {
            return;
        }
        windowSuccesses++;
        windowLatencySumMs += Math.max(0, latencyMs);
        if (windowSuccesses < props.successWindow()) {
            return;
        }
        long meanLatency = windowLatencySumMs / windowSuccesses;
        resetWindow();
        int current = gate.limit();
        if (meanLatency > props.latencyThresholdMs()) {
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

    public synchronized void onRateLimited() {
        onRateLimited(null);
    }

    /** @param retryAfterMs the provider's Retry-After, if it sent one */
    public synchronized void onRateLimited(Long retryAfterMs) {
        rateLimitSignals++;
        if (pauseOnRetryAfter && retryAfterMs != null && retryAfterMs > 0) {
            gate.pauseFor(retryAfterMs);
        }
        if (mode != ConcurrencyMode.ADAPTIVE) {
            return;
        }
        if (inCooldown()) {
            ignoredDuringCooldown++;
            return;
        }
        decrease(gate.limit(), props.rateLimitDecreaseFactor(), "HTTP 429");
    }

    // ------------------------------------------------------------------ manual control

    /**
     * Switches mode. In FIXED mode {@code limit} (if given) becomes the gate limit; in ADAPTIVE mode it is the
     * starting point for the controller.
     */
    public synchronized void configure(ConcurrencyMode newMode, Integer limit) {
        configure(newMode, limit, null);
    }

    /** As {@link #configure(ConcurrencyMode, Integer)}; a non-null {@code newRounding} also changes the rounding. */
    public synchronized void configure(ConcurrencyMode newMode, Integer limit, DecreaseRounding newRounding) {
        configure(newMode, limit, newRounding, null);
    }

    /** Null arguments leave the corresponding setting unchanged (except {@code newMode}, which is required). */
    public synchronized void configure(ConcurrencyMode newMode, Integer limit, DecreaseRounding newRounding,
                                       Boolean newPauseOnRetryAfter) {
        mode = newMode;
        if (newRounding != null) {
            rounding = newRounding;
        }
        if (newPauseOnRetryAfter != null) {
            pauseOnRetryAfter = newPauseOnRetryAfter;
            if (!pauseOnRetryAfter && gate.pausedRemainingMs() > 0) {
                gate.clearPause();
            }
        }
        resetWindow();
        if (limit != null) {
            apply(clamp(limit), "manual " + newMode);
        }
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(mode, rounding, gate.limit(), gate.inFlight(), min, max, increases, decreases,
                rateLimitSignals, ignoredDuringCooldown, new ArrayList<>(history), pauseOnRetryAfter,
                gate.pauseCount(), gate.pausedRemainingMs());
    }

    public synchronized ConcurrencyMode mode() {
        return mode;
    }

    // ------------------------------------------------------------------ internals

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
            history.addLast(new Event(clockMs.getAsLong(), previous, applied, reason));
            while (history.size() > HISTORY_SIZE) {
                history.removeFirst();
            }
        }
    }

    private int clamp(int value) {
        return Math.max(min, Math.min(max, value));
    }
}
