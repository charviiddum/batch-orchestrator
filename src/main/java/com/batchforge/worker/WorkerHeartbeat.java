package com.batchforge.worker;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import com.batchforge.config.WorkerProperties;
import com.batchforge.task.ClaimedTask;
import com.batchforge.task.TaskRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Extends the leases of every task this instance is currently executing. A renewal only succeeds while the
 * worker still holds the fencing token; on failure the task is dropped from the registry (its eventual
 * completion will be rejected by the fenced commit anyway).
 */
@Component
public class WorkerHeartbeat {

    private static final Logger log = LoggerFactory.getLogger(WorkerHeartbeat.class);

    private final Map<UUID, ClaimedTask> inFlight = new ConcurrentHashMap<>();
    private final TaskRepository tasks;
    private final WorkerProperties properties;

    public WorkerHeartbeat(TaskRepository tasks, WorkerProperties properties) {
        this.tasks = tasks;
        this.properties = properties;
    }

    public void register(ClaimedTask task) {
        inFlight.put(task.taskId(), task);
    }

    public void unregister(ClaimedTask task) {
        inFlight.remove(task.taskId(), task);
    }

    public int inFlightCount() {
        return inFlight.size();
    }

    @Scheduled(fixedDelayString = "${batchforge.worker.heartbeat-seconds}", timeUnit = TimeUnit.SECONDS)
    public void renewAll() {
        for (ClaimedTask t : inFlight.values()) {
            try {
                boolean renewed = tasks.renewLease(t.taskId(), t.workerId(), t.leaseVersion(),
                        properties.leaseSeconds());
                if (!renewed) {
                    log.warn("Lost lease on task {} (worker {}, lease {})", t.taskId(), t.workerId(), t.leaseVersion());
                    inFlight.remove(t.taskId(), t);
                }
            } catch (RuntimeException e) {
                // Keep the task registered: the next heartbeat may succeed before the lease runs out.
                log.error("Heartbeat failed for task {}", t.taskId(), e);
            }
        }
    }
}
