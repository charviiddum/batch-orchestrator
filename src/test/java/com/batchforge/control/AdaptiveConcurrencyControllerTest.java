package com.batchforge.control;

import java.util.concurrent.atomic.AtomicLong;

import com.batchforge.config.ConcurrencyProperties;
import com.batchforge.config.ConcurrencyProperties.RateControl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AdaptiveConcurrencyControllerTest {

    private static final int WINDOW = 20;
    private static final long THRESHOLD_MS = 2000;
    private static final long COOLDOWN_MS = 2000;

    private final AtomicLong now = new AtomicLong(1_000_000);
    private ConcurrencyGate gate;
    private AdaptiveConcurrencyController controller;

    @BeforeEach
    void setUp() {
        gate = new ConcurrencyGate(8, 1, 20);
        controller = new AdaptiveConcurrencyController(gate, props(ConcurrencyMode.ADAPTIVE), 8, now::get);
    }

    @Test
    void rateLimitHalvesTheLimit() {
        controller.onRateLimited();
        assertThat(gate.limit()).isEqualTo(4);
        assertThat(controller.snapshot().decreases()).isEqualTo(1);
    }

    @Test
    void burstOf429sDuringCooldownDecreasesOnlyOnce() {
        for (int i = 0; i < 10; i++) {
            controller.onRateLimited();
        }
        assertThat(gate.limit()).isEqualTo(4);
        assertThat(controller.snapshot().ignoredDuringCooldown()).isEqualTo(9);

        now.addAndGet(COOLDOWN_MS);
        controller.onRateLimited();
        assertThat(gate.limit()).isEqualTo(2);
    }

    @Test
    void sustainedFastSuccessesIncreaseByOnePerWindow() {
        succeed(WINDOW - 1, 100);
        assertThat(gate.limit()).isEqualTo(8);
        succeed(1, 100);
        assertThat(gate.limit()).isEqualTo(9);
        succeed(WINDOW * 3, 100);
        assertThat(gate.limit()).isEqualTo(12);
    }

    @Test
    void slowWindowDecreasesGently() {
        succeed(WINDOW, THRESHOLD_MS + 500);
        assertThat(gate.limit()).isEqualTo(6); // floor(8 * 0.75)
        assertThat(controller.snapshot().recentEvents())
                .last()
                .satisfies(e -> assertThat(e.reason()).startsWith("latency"));
    }

    @Test
    void aSingleSlowRequestInAFastWindowDoesNotTriggerADecrease() {
        succeed(1, 10_000);                       // one outlier
        succeed(WINDOW - 1, 50);                  // mean = (10000 + 19*50) / 20 = 547 ms
        assertThat(gate.limit()).isEqualTo(9);
    }

    @Test
    void decreaseDiscardsThePartialWindow() {
        succeed(WINDOW - 1, 100);
        controller.onRateLimited();               // 8 -> 4, window reset
        succeed(1, 100);
        assertThat(gate.limit()).isEqualTo(4);    // the 19 earlier successes no longer count
        succeed(WINDOW - 1, 100);
        assertThat(gate.limit()).isEqualTo(5);
    }

    @Test
    void neverLeavesItsBounds() {
        for (int i = 0; i < 20; i++) {
            controller.onRateLimited();
            now.addAndGet(COOLDOWN_MS);
        }
        assertThat(gate.limit()).isEqualTo(1);

        succeed(WINDOW * 100, 10);
        assertThat(gate.limit()).isEqualTo(20);
        assertThat(controller.snapshot().max()).isEqualTo(20);
    }

    @Test
    void maxIsCappedByTheGate() {
        ConcurrencyGate small = new ConcurrencyGate(4, 1, 6);
        AdaptiveConcurrencyController c =
                new AdaptiveConcurrencyController(small, props(ConcurrencyMode.ADAPTIVE), 4, now::get);
        for (int i = 0; i < WINDOW * 10; i++) {
            c.onSuccess(10);
        }
        assertThat(small.limit()).isEqualTo(6);
    }

    @Test
    void fixedModeIgnoresSignals() {
        controller.configure(ConcurrencyMode.FIXED, 10);
        assertThat(gate.limit()).isEqualTo(10);

        controller.onRateLimited();
        succeed(WINDOW * 5, 10);
        succeed(WINDOW, THRESHOLD_MS * 2);
        assertThat(gate.limit()).isEqualTo(10);
        assertThat(controller.mode()).isEqualTo(ConcurrencyMode.FIXED);
    }

    @Test
    void resetRestoresConfiguredState() {
        controller.configure(ConcurrencyMode.FIXED, 3);
        controller.reset();
        assertThat(controller.mode()).isEqualTo(ConcurrencyMode.ADAPTIVE);
        assertThat(gate.limit()).isEqualTo(8);
        assertThat(controller.snapshot().decreases()).isZero();
    }

    @Test
    void historyRecordsEveryChange() {
        controller.onRateLimited();
        now.addAndGet(COOLDOWN_MS);
        succeed(WINDOW, 100);
        assertThat(controller.snapshot().recentEvents())
                .extracting(AdaptiveConcurrencyController.Event::to)
                .containsExactly(8.0, 4.0, 5.0);
    }

    @Test
    void ceilRoundingIsGentlerAtSmallLimitsThanFloor() {
        controller.configure(ConcurrencyMode.ADAPTIVE, 3);
        controller.onRateLimited();
        assertThat(gate.limit()).isEqualTo(2);                 // ceil(1.5) = 2

        controller.configure(ConcurrencyMode.ADAPTIVE, 3, DecreaseRounding.FLOOR);
        now.addAndGet(COOLDOWN_MS);
        controller.onRateLimited();
        assertThat(gate.limit()).isEqualTo(1);                 // floor(1.5) = 1, the v1 behaviour
        assertThat(controller.snapshot().decreaseRounding()).isEqualTo(DecreaseRounding.FLOOR);
    }

    @Test
    void ceilRoundingStillDecreasesByAtLeastOne() {
        controller.configure(ConcurrencyMode.ADAPTIVE, 2);
        succeed(WINDOW, THRESHOLD_MS * 2);                     // ceil(2 * 0.75) = 2 would be a no-op
        assertThat(gate.limit()).isEqualTo(1);
    }

    @Test
    void retryAfterPausesTheWholeGateWhenEnabledEvenInFixedMode() {
        AtomicLong nanos = new AtomicLong();
        ConcurrencyGate g = new ConcurrencyGate(8, 1, 20, nanos::get);
        AdaptiveConcurrencyController c =
                new AdaptiveConcurrencyController(g, props(ConcurrencyMode.ADAPTIVE), 8, now::get);

        c.onRateLimited(1_000L);                                   // disabled by default: no pause
        assertThat(g.pausedRemainingMs()).isZero();

        c.configure(ConcurrencyMode.FIXED, 8, null, true);
        c.onRateLimited(1_000L);
        assertThat(g.pausedRemainingMs()).isEqualTo(1_000);
        assertThat(g.limit()).isEqualTo(8);                        // FIXED: pause, but no decrease
        assertThat(c.snapshot().pauses()).isEqualTo(1);

        nanos.addAndGet(400_000_000L);
        c.onRateLimited(200L);                                     // would end earlier: never shortens
        assertThat(g.pausedRemainingMs()).isEqualTo(600);
        c.onRateLimited(null);                                     // no Retry-After: nothing to honour
        assertThat(c.snapshot().pauses()).isEqualTo(1);
        assertThat(c.snapshot().rateLimitSignals()).isEqualTo(4);

        c.reset();
        assertThat(g.pausedRemainingMs()).isZero();
        assertThat(c.snapshot().pauses()).isZero();               // per-run statistic, not cumulative
        assertThat(c.snapshot().pauseOnRetryAfter()).isFalse();
    }

    // ------------------------------------------------------------------ ADAPTIVE_RATE

    private final AtomicLong limiterNanos = new AtomicLong();

    private AdaptiveConcurrencyController rateController(ConcurrencyGate g) {
        ConcurrencyProperties p = new ConcurrencyProperties(ConcurrencyMode.ADAPTIVE_RATE, 1, 20, 1, 0.5, 0.75,
                THRESHOLD_MS, WINDOW, COOLDOWN_MS, DecreaseRounding.CEIL, false, RateControl.DEFAULTS);
        return new AdaptiveConcurrencyController(g, new ClientRateLimiter(0.2, limiterNanos::get), p, 5, now::get);
    }

    private static void succeed(AdaptiveConcurrencyController c, int count, long latencyMs) {
        for (int i = 0; i < count; i++) {
            c.onSuccess(latencyMs);
        }
    }

    @Test
    void rateModeStartsAtTheInitialRateWithTheInFlightCapAtMaximum() {
        ConcurrencyGate g = new ConcurrencyGate(5, 1, 20);
        AdaptiveConcurrencyController c = rateController(g);
        assertThat(c.snapshot().rate()).isEqualTo(5.0);
        assertThat(c.snapshot().slowStart()).isTrue();
        assertThat(g.limit()).isEqualTo(20);
    }

    @Test
    void slowStartDoublesUntilTheFirst429ThenIncreasesAdditively() {
        AdaptiveConcurrencyController c = rateController(new ConcurrencyGate(5, 1, 20));
        succeed(c, 10, 100);
        assertThat(c.snapshot().rate()).isEqualTo(10.0);
        succeed(c, 10, 100);
        assertThat(c.snapshot().rate()).isEqualTo(20.0);

        c.onRateLimited();                         // 20 accepted in the last second: min(20 x 0.75, 20 x 0.95)
        assertThat(c.snapshot().rate()).isEqualTo(15.0);
        assertThat(c.snapshot().slowStart()).isFalse();

        succeed(c, 10, 100);
        assertThat(c.snapshot().rate()).isEqualTo(15.5);
    }

    @Test
    void after429TheRateDropsToWhatTheProviderActuallyAccepted() {
        AdaptiveConcurrencyController c = rateController(new ConcurrencyGate(5, 1, 20));
        succeed(c, 20, 100);                       // slow start to 20 req/s
        now.addAndGet(2_000);                      // those responses fall out of the 1 s window
        for (int i = 0; i < 5; i++) {
            c.onProviderError();                   // provider now answers ~5 per second
        }
        c.onRateLimited();
        assertThat(c.snapshot().rate()).isCloseTo(4.75, org.assertj.core.data.Offset.offset(1e-9));
    }

    @Test
    void rateDecreasesAreRateLimitedByTheCooldownAndBounded() {
        AdaptiveConcurrencyController c = rateController(new ConcurrencyGate(5, 1, 20));
        c.onRateLimited();                         // nothing accepted yet: 5 x 0.75
        assertThat(c.snapshot().rate()).isEqualTo(3.75);
        c.onRateLimited();                         // within the 1 s cooldown: ignored
        assertThat(c.snapshot().rate()).isEqualTo(3.75);
        for (int i = 0; i < 30; i++) {
            now.addAndGet(1_000);
            c.onRateLimited();
        }
        assertThat(c.snapshot().rate()).isEqualTo(RateControl.DEFAULTS.min());
    }

    @Test
    void slowRateWindowDecreasesTheRate() {
        AdaptiveConcurrencyController c = rateController(new ConcurrencyGate(5, 1, 20));
        succeed(c, 10, THRESHOLD_MS + 1_000);
        assertThat(c.snapshot().rate()).isEqualTo(3.75);   // 5 x 0.75
        assertThat(c.snapshot().slowStart()).isFalse();
    }

    @Test
    void switchingModesEnablesAndDisablesPacing() {
        ConcurrencyGate g = new ConcurrencyGate(5, 1, 20);
        AdaptiveConcurrencyController c = rateController(g);

        c.configure(ConcurrencyMode.FIXED, 4);
        assertThat(c.snapshot().rate()).isNull();
        assertThat(g.limit()).isEqualTo(4);

        c.configure(ConcurrencyMode.ADAPTIVE_RATE, null, null, null, 8.0, null);
        assertThat(c.snapshot().rate()).isEqualTo(8.0);
        assertThat(c.snapshot().slowStart()).isTrue();
        assertThat(g.limit()).isEqualTo(20);

        c.configure(ConcurrencyMode.ADAPTIVE_RATE, 6, null, null, null, 5_000L);
        assertThat(g.limit()).isEqualTo(6);                 // in-flight cap
        assertThat(c.snapshot().latencyThresholdMs()).isEqualTo(5_000);
    }

    private void succeed(int count, long latencyMs) {
        for (int i = 0; i < count; i++) {
            controller.onSuccess(latencyMs);
        }
    }

    private static ConcurrencyProperties props(ConcurrencyMode mode) {
        return new ConcurrencyProperties(mode, 1, 20, 1, 0.5, 0.75, THRESHOLD_MS, WINDOW, COOLDOWN_MS,
                DecreaseRounding.CEIL, false, null);
    }
}
