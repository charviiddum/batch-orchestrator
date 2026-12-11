package com.batchforge.metrics;

import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class MetricsController {

    private final JobMetricsService metrics;

    public MetricsController(JobMetricsService metrics) {
        this.metrics = metrics;
    }

    @GetMapping("/api/v1/jobs/{id}/metrics")
    public JobMetrics metrics(@PathVariable UUID id) {
        return metrics.metrics(id);
    }
}
