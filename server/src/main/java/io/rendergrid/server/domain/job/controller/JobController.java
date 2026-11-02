package io.rendergrid.server.domain.job.controller;

import io.rendergrid.server.common.dto.PageResponse;
import io.rendergrid.server.domain.job.dto.*;
import io.rendergrid.server.domain.job.service.JobService;
import io.rendergrid.server.domain.task.dto.TaskResponse;
import java.io.IOException;
import java.net.URI;
import org.springframework.data.domain.Pageable;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/jobs")
public class JobController {
    private final JobService jobService;
    public JobController(JobService jobService) { this.jobService = jobService; }

    @PostMapping
    public ResponseEntity<CreatedJobResponse> createJob(@RequestBody CreateJobRequest request) throws IOException {
        CreatedJobResponse response = jobService.createJob(request);
        return ResponseEntity.created(URI.create("/api/v1/jobs/" + response.jobId())).body(response);
    }

    @GetMapping
    public PageResponse<JobResponse> getJobs(Pageable pageable) { return jobService.getJobs(pageable); }

    @GetMapping("/{jobId}")
    public JobResponse getJob(@PathVariable long jobId) { return jobService.getJob(jobId); }

    @GetMapping("/{jobId}/tasks")
    public PageResponse<TaskResponse> getTasks(@PathVariable long jobId, Pageable pageable) {
        return jobService.getTasks(jobId, pageable);
    }
}
