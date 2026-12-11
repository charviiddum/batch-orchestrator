package com.batchforge.config;

import com.batchforge.control.AdaptiveConcurrencyController;
import com.batchforge.control.ClientRateLimiter;
import com.batchforge.control.ConcurrencyGate;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class WorkerConfig {

    /** Global cap on in-flight provider requests for this instance. Bounds: [1, poolSize]. */
    @Bean
    public ConcurrencyGate concurrencyGate(WorkerProperties properties, MeterRegistry registry) {
        ConcurrencyGate gate = new ConcurrencyGate(properties.initialConcurrency(), 1, properties.poolSize());
        Gauge.builder("batchforge.concurrency.limit", gate, ConcurrencyGate::limit)
                .description("Current in-flight request limit")
                .register(registry);
        Gauge.builder("batchforge.concurrency.in_flight", gate, ConcurrencyGate::inFlight)
                .description("Provider requests currently in flight")
                .register(registry);
        return gate;
    }

    /** Paces provider calls in ADAPTIVE_RATE mode; disabled (no limit) otherwise. */
    @Bean
    public ClientRateLimiter clientRateLimiter(ConcurrencyProperties concurrency, MeterRegistry registry) {
        ClientRateLimiter limiter = new ClientRateLimiter(concurrency.rateOrDefaults().burstSeconds());
        Gauge.builder("batchforge.concurrency.rate", limiter, l -> l.rate() == null ? Double.NaN : l.rate())
                .description("Client request rate limit (requests/second), NaN when not in ADAPTIVE_RATE mode")
                .register(registry);
        return limiter;
    }

    @Bean
    public AdaptiveConcurrencyController adaptiveConcurrencyController(ConcurrencyGate gate,
                                                                       ClientRateLimiter limiter,
                                                                       ConcurrencyProperties concurrency,
                                                                       WorkerProperties worker) {
        return new AdaptiveConcurrencyController(gate, limiter, concurrency, worker.initialConcurrency(),
                System::currentTimeMillis);
    }
}
