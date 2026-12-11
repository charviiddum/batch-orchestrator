package com.batchforge.job;

import java.io.InputStream;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.batchforge.common.ConflictException;
import com.batchforge.common.NotFoundException;
import com.batchforge.common.ValidationException;
import com.batchforge.config.SubmissionProperties;
import com.batchforge.control.ConcurrencyGate;
import com.batchforge.control.CostCalculator;
import com.batchforge.job.JobDtos.JobStatusResponse;
import com.batchforge.job.JobDtos.JobSubmission;
import com.batchforge.job.JobDtos.JobSubmissionResponse;
import com.batchforge.job.JobDtos.Page;
import com.batchforge.provider.ProviderRouter;
import com.batchforge.reliability.IdempotencyService;
import com.batchforge.task.ResultView;
import com.batchforge.task.TaskRepository;
import com.batchforge.task.TaskRepository.NewAlias;
import com.batchforge.task.TaskRepository.NewTask;
import com.batchforge.task.TaskResultRepository;
import com.batchforge.task.TaskStatus;
import com.batchforge.task.TaskView;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class JobService {

    private static final int MAX_PAGE_SIZE = 500;

    private final JobRepository jobs;
    private final TaskRepository tasks;
    private final TaskResultRepository results;
    private final JsonlParser parser;
    private final IdempotencyService idempotency;
    private final CostCalculator costs;
    private final ProviderRouter providers;
    private final ConcurrencyGate gate;
    private final SubmissionProperties props;
    private final TransactionTemplate tx;

    public JobService(JobRepository jobs, TaskRepository tasks, TaskResultRepository results, JsonlParser parser,
                      IdempotencyService idempotency, CostCalculator costs, ProviderRouter providers,
                      ConcurrencyGate gate, SubmissionProperties props, TransactionTemplate tx) {
        this.jobs = jobs;
        this.tasks = tasks;
        this.results = results;
        this.parser = parser;
        this.idempotency = idempotency;
        this.costs = costs;
        this.providers = providers;
        this.gate = gate;
        this.props = props;
        this.tx = tx;
    }

    /**
     * Validates the whole dataset first, then inserts the job and all its tasks in ONE transaction, so a
     * job is never visible to workers half-inserted. Identical requests within the upload (same idempotency
     * key) are collapsed into one task; each later copy is recorded as an alias of it, so the provider is called
     * once but every input line still gets its own line in the export.
     */
    public JobSubmissionResponse submit(JobSubmission request, InputStream dataset) {
        String model = blankToDefault(request.model(), props.defaultModel());
        String template = blankToDefault(request.promptTemplate(), PromptTemplate.DEFAULT);
        int maxConcurrency = orDefault(request.maxConcurrency(), props.defaultMaxConcurrency());
        int maxAttempts = orDefault(request.maxAttempts(), props.defaultMaxAttempts());
        int maxOutputTokens = orDefault(request.maxOutputTokens(), props.defaultMaxOutputTokens());
        BigDecimal temperature = request.temperature() == null ? BigDecimal.ZERO : request.temperature();
        boolean cacheEnabled = request.cacheEnabled() == null || request.cacheEnabled();
        validate(request.maxBudgetUsd(), model, maxConcurrency, maxAttempts, maxOutputTokens, temperature);

        List<JsonlParser.ParsedLine> lines = parser.parse(dataset, template, props.maxLines(), props.maxPromptChars());

        Map<String, NewTask> unique = new LinkedHashMap<>();
        List<NewAlias> aliases = new ArrayList<>();
        BigDecimal estimatedTotal = BigDecimal.ZERO;
        for (JsonlParser.ParsedLine line : lines) {
            String key = idempotency.key(model, line.prompt(), maxOutputTokens, temperature);
            NewTask existing = unique.get(key);
            if (existing != null) {
                aliases.add(new NewAlias(line.lineNo(), line.input().toString(), existing.id()));
                continue;
            }
            BigDecimal estimate = costs.estimateMaxCost(model, line.prompt(), maxOutputTokens);
            estimatedTotal = estimatedTotal.add(estimate);
            unique.put(key, new NewTask(UUID.randomUUID(), line.lineNo(), line.input().toString(), line.prompt(),
                    key, estimate));
        }
        List<NewTask> newTasks = new ArrayList<>(unique.values());

        Job job = new Job(UUID.randomUUID(), request.name(), model, template, JobStatus.QUEUED, newTasks.size(), 0, 0,
                request.maxBudgetUsd(), BigDecimal.ZERO, BigDecimal.ZERO, maxConcurrency, maxAttempts,
                maxOutputTokens, temperature, cacheEnabled, OffsetDateTime.now(), OffsetDateTime.now());

        tx.executeWithoutResult(status -> {
            jobs.insert(job);
            tasks.batchInsert(job.id(), maxAttempts, newTasks);
            if (!aliases.isEmpty()) {
                tasks.batchInsertAliases(job.id(), aliases);
            }
        });

        return new JobSubmissionResponse(job.id(), job.status(), newTasks.size(), lines.size() - newTasks.size(),
                job.maxBudgetUsd(), estimatedTotal);
    }

    public JobStatusResponse status(UUID jobId) {
        Job job = require(jobId);
        Map<TaskStatus, Long> counts = jobs.taskCounts(jobId);
        long succeeded = counts.get(TaskStatus.SUCCEEDED);
        long dead = counts.get(TaskStatus.DEAD_LETTER);
        double progress = job.totalTasks() == 0 ? 100.0
                : Math.round((succeeded + dead) * 10000.0 / job.totalTasks()) / 100.0;
        return new JobStatusResponse(job.id(), job.name(), job.model(), job.status(), job.totalTasks(),
                succeeded, dead, counts.get(TaskStatus.PENDING), counts.get(TaskStatus.RUNNING),
                counts.get(TaskStatus.RETRY_WAIT), job.maxBudgetUsd(), job.actualSpendUsd(), job.reservedCostUsd(),
                progress, job.maxConcurrency(), gate.limit(), job.cacheEnabled(), job.createdAt(), job.updatedAt());
    }

    public Page<TaskView> tasks(UUID jobId, TaskStatus status, int page, int size) {
        require(jobId);
        int safeSize = pageSize(size);
        int safePage = Math.max(0, page);
        return new Page<>(tasks.findPage(jobId, status, safeSize, (long) safePage * safeSize), safePage, safeSize,
                tasks.count(jobId, status));
    }

    public Page<ResultView> results(UUID jobId, int page, int size) {
        require(jobId);
        int safeSize = pageSize(size);
        int safePage = Math.max(0, page);
        return new Page<>(results.findPage(jobId, safeSize, (long) safePage * safeSize), safePage, safeSize,
                results.count(jobId));
    }

    public JobStatusResponse pause(UUID jobId) {
        require(jobId);
        if (jobs.transition(jobId, List.of(JobStatus.QUEUED, JobStatus.RUNNING, JobStatus.PAUSED_BUDGET),
                JobStatus.PAUSED) == 0) {
            throw new ConflictException("Job " + jobId + " cannot be paused in its current state");
        }
        return status(jobId);
    }

    public JobStatusResponse resume(UUID jobId) {
        require(jobId);
        if (jobs.transition(jobId, List.of(JobStatus.PAUSED, JobStatus.PAUSED_BUDGET), JobStatus.RUNNING) == 0) {
            throw new ConflictException("Job " + jobId + " is not paused");
        }
        return status(jobId);
    }

    public JobStatusResponse updateBudget(UUID jobId, BigDecimal maxBudgetUsd) {
        if (maxBudgetUsd == null || maxBudgetUsd.signum() < 0) {
            throw new ValidationException("maxBudgetUsd must be >= 0");
        }
        require(jobId);
        jobs.updateBudget(jobId, maxBudgetUsd);
        return status(jobId);
    }

    private Job require(UUID jobId) {
        return jobs.findById(jobId).orElseThrow(() -> new NotFoundException("Job " + jobId + " not found"));
    }

    private void validate(BigDecimal budget, String model, int maxConcurrency, int maxAttempts, int maxOutputTokens,
                          BigDecimal temperature) {
        List<String> errors = new ArrayList<>();
        if (budget == null) {
            errors.add("maxBudgetUsd is required");
        } else if (budget.signum() < 0) {
            errors.add("maxBudgetUsd must be >= 0");
        } else if (budget.compareTo(new BigDecimal("999999")) > 0) {
            errors.add("maxBudgetUsd must be <= 999999");
        }
        if (!providers.supports(model)) {
            errors.add("unsupported model '" + model + "' (use mock-* or enable the OpenAI-compatible provider)");
        }
        if (maxConcurrency < 1 || maxConcurrency > 1000) {
            errors.add("maxConcurrency must be between 1 and 1000");
        }
        if (maxAttempts < 1 || maxAttempts > 20) {
            errors.add("maxAttempts must be between 1 and 20");
        }
        if (maxOutputTokens < 1 || maxOutputTokens > 100_000) {
            errors.add("maxOutputTokens must be between 1 and 100000");
        }
        if (temperature.signum() < 0 || temperature.compareTo(BigDecimal.valueOf(2)) > 0) {
            errors.add("temperature must be between 0 and 2");
        }
        if (!errors.isEmpty()) {
            throw new ValidationException("Invalid job parameters", errors);
        }
    }

    private static int pageSize(int size) {
        return Math.max(1, Math.min(MAX_PAGE_SIZE, size));
    }

    private static String blankToDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static int orDefault(Integer value, int fallback) {
        return value == null ? fallback : value;
    }
}
