package io.rendergrid.server.domain.job.controller;

import io.rendergrid.server.common.dto.PageResponse;
import io.rendergrid.server.domain.job.dto.*;
import io.rendergrid.server.domain.job.service.JobService;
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

    /** 전체 생성이 커밋된 뒤 요청 순서의 목록을 반환한다. 별도 묶음 리소스는 생성하지 않는다. */
    @PostMapping("/batch")
    public ResponseEntity<BatchCreatedJobsResponse> createJobs(@RequestBody BatchCreateJobRequest request) throws IOException {
        return ResponseEntity.status(201).body(jobService.createJobs(request));
    }

    @GetMapping
    public PageResponse<JobResponse> getJobs(Pageable pageable) { return jobService.getJobs(pageable); }

    @GetMapping("/{jobId}")
    public JobResponse getJob(@PathVariable long jobId) { return jobService.getJob(jobId); }

}
