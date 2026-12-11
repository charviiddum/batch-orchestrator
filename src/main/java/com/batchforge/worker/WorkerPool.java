package com.batchforge.worker;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.batchforge.config.WorkerProperties;
import com.batchforge.control.ClientRateLimiter;
import com.batchforge.control.ConcurrencyGate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Fixed pool of worker threads. Each loop iteration passes the {@link ConcurrencyGate} (in-flight limit and
 * Retry-After pause) and the {@link ClientRateLimiter} (request pacing, ADAPTIVE_RATE mode only) before claiming,
 * so a claimed task never waits for a permit while its lease ticks. A rate token is refunded when the iteration
 * made no provider call (nothing to do, or a cache hit), so idle polling and cached results are not paced.
 */
@Component
public class WorkerPool implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(WorkerPool.class);

    private final Worker worker;
    private final ConcurrencyGate gate;
    private final ClientRateLimiter rateLimiter;
    private final WorkerId workerId;
    private final WorkerProperties properties;

    private volatile boolean running;
    private ExecutorService executor;

    public WorkerPool(Worker worker, ConcurrencyGate gate, ClientRateLimiter rateLimiter, WorkerId workerId,
                      WorkerProperties properties) {
        this.worker = worker;
        this.gate = gate;
        this.rateLimiter = rateLimiter;
        this.workerId = workerId;
        this.properties = properties;
    }

    @Override
    public synchronized void start() {
        if (!properties.enabled() || running) {
            return;
        }
        running = true;
        executor = Executors.newFixedThreadPool(properties.poolSize(), namedThreads());
        for (int slot = 0; slot < properties.poolSize(); slot++) {
            String id = workerId.forSlot(slot);
            executor.submit(() -> loop(id));
        }
        log.info("Started {} worker threads (instance {}, initial concurrency {})",
                properties.poolSize(), workerId.instanceId(), gate.limit());
    }

    private void loop(String id) {
        while (running) {
            try {
                gate.acquire();
                if (!running) {
                    gate.release();
                    return;
                }
                Worker.WorkResult result = Worker.WorkResult.NONE;
                boolean holdingToken = false;
                try {
                    // A token obtained while a Retry-After pause is in force is given back, and the thread waits
                    // for the pause before asking again. Holding it instead (benchmark v3) let every waiting thread
                    // collect a token during the pause and fire together when it lifted: the rejections that burst
                    // caused drove ADAPTIVE_RATE + pause to 192.7 s against 108.4 s without the pause.
                    while (true) {
                        rateLimiter.acquire();
                        holdingToken = true;
                        if (gate.pausedRemainingMs() == 0) {
                            break;
                        }
                        rateLimiter.refund();
                        holdingToken = false;
                        gate.awaitPauseEnd();
                    }
                    result = worker.processNextDetailed(id);
                } finally {
                    if (holdingToken && result != Worker.WorkResult.PROVIDER_CALL) {
                        rateLimiter.refund();
                    }
                    gate.release();
                }
                if (result == Worker.WorkResult.NONE) {
                    Thread.sleep(properties.pollIntervalMs());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                log.error("Worker {} iteration failed; backing off", id, e);
                try {
                    Thread.sleep(Math.max(1000, properties.pollIntervalMs()));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    @Override
    public synchronized void stop() {
        if (!running) {
            return;
        }
        running = false;
        executor.shutdown();
        try {
            // Let in-flight calls finish and commit; anything still running afterwards is recovered via lease expiry.
            if (!executor.awaitTermination(20, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        log.info("Worker pool stopped");
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** Start last, stop first: workers depend on the datasource and other beans. */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 100;
    }

    private static ThreadFactory namedThreads() {
        AtomicInteger n = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, "bf-worker-" + n.getAndIncrement());
            t.setDaemon(false);
            return t;
        };
    }
}
