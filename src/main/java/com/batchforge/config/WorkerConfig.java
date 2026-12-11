package com.batchforge.config;

import com.batchforge.control.AdaptiveConcurrencyController;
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

    @Bean
    public AdaptiveConcurrencyController adaptiveConcurrencyController(ConcurrencyGate gate,
                                                                       ConcurrencyProperties concurrency,
                                                                       WorkerProperties worker) {
        return new AdaptiveConcurrencyController(gate, concurrency, worker.initialConcurrency(),
                System::currentTimeMillis);
    }
}
