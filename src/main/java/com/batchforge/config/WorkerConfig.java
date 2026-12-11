package com.batchforge.config;

import com.batchforge.control.ConcurrencyGate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class WorkerConfig {

    /** Global cap on in-flight provider requests for this instance. Bounds: [1, poolSize]. */
    @Bean
    public ConcurrencyGate concurrencyGate(WorkerProperties properties) {
        return new ConcurrencyGate(properties.initialConcurrency(), 1, properties.poolSize());
    }
}
