package com.batchforge.job;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.util.UUID;

import com.batchforge.common.ValidationException;
import com.batchforge.job.JobDtos.BudgetUpdate;
import com.batchforge.job.JobDtos.JobStatusResponse;
import com.batchforge.job.JobDtos.JobSubmission;
import com.batchforge.job.JobDtos.JobSubmissionResponse;
import com.batchforge.job.JobDtos.Page;
import com.batchforge.task.ResultView;
import com.batchforge.task.TaskStatus;
import com.batchforge.task.TaskView;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/** HTTP adapter only: no SQL and no business rules here. */
@RestController
@RequestMapping("/api/v1/jobs")
public class JobController {

    private final JobService jobs;
    private final ResultExportService export;

    public JobController(JobService jobs, ResultExportService export) {
        this.jobs = jobs;
        this.export = export;
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<JobSubmissionResponse> submit(
            @RequestPart("file") MultipartFile file,
            @RequestParam(value = "name", required = false) String name,
            @RequestParam(value = "model", required = false) String model,
            @RequestParam(value = "promptTemplate", required = false) String promptTemplate,
            @RequestParam(value = "maxBudgetUsd") BigDecimal maxBudgetUsd,
            @RequestParam(value = "maxConcurrency", required = false) Integer maxConcurrency,
            @RequestParam(value = "maxAttempts", required = false) Integer maxAttempts,
            @RequestParam(value = "maxOutputTokens", required = false) Integer maxOutputTokens,
            @RequestParam(value = "temperature", required = false) BigDecimal temperature,
            @RequestParam(value = "cacheEnabled", required = false) Boolean cacheEnabled) {
        if (file.isEmpty()) {
            throw new ValidationException("Dataset is empty");
        }
        JobSubmission request = new JobSubmission(name, model, promptTemplate, maxBudgetUsd, maxConcurrency,
                maxAttempts, maxOutputTokens, temperature, cacheEnabled);
        try (InputStream in = file.getInputStream()) {
            JobSubmissionResponse response = jobs.submit(request, in);
            return ResponseEntity.created(URI.create("/api/v1/jobs/" + response.jobId())).body(response);
        } catch (IOException e) {
            throw new ValidationException("Could not read uploaded file: " + e.getMessage());
        }
    }

    @GetMapping("/{id}")
    public JobStatusResponse get(@PathVariable UUID id) {
        return jobs.status(id);
    }

    @GetMapping("/{id}/tasks")
    public Page<TaskView> tasks(@PathVariable UUID id,
                                @RequestParam(value = "status", required = false) TaskStatus status,
                                @RequestParam(value = "page", defaultValue = "0") int page,
                                @RequestParam(value = "size", defaultValue = "50") int size) {
        return jobs.tasks(id, status, page, size);
    }

    @GetMapping("/{id}/results")
    public Page<ResultView> results(@PathVariable UUID id,
                                    @RequestParam(value = "page", defaultValue = "0") int page,
                                    @RequestParam(value = "size", defaultValue = "50") int size) {
        return jobs.results(id, page, size);
    }

    /** Every task's outcome as JSONL (one line per input line, in input order, failures included). */
    @GetMapping("/{id}/results.jsonl")
    public void exportJsonl(@PathVariable UUID id, HttpServletResponse response) throws IOException {
        export.requireJob(id);                     // 404 before any byte is written
        response.setContentType("application/x-ndjson");
        response.setCharacterEncoding("UTF-8");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"batchforge-" + id + ".jsonl\"");
        export.writeJsonl(id, response.getOutputStream());
    }

    @PostMapping("/{id}/pause")
    public JobStatusResponse pause(@PathVariable UUID id) {
        return jobs.pause(id);
    }

    @PostMapping("/{id}/resume")
    public JobStatusResponse resume(@PathVariable UUID id) {
        return jobs.resume(id);
    }

    @PostMapping("/{id}/budget")
    public JobStatusResponse budget(@PathVariable UUID id, @RequestBody BudgetUpdate body) {
        return jobs.updateBudget(id, body.maxBudgetUsd());
    }
}
