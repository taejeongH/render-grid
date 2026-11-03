package io.rendergrid.server.domain.job.controller;

import io.rendergrid.server.domain.job.service.JobDeletionService;
import java.io.IOException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class JobDeletionController {
    private final JobDeletionService jobDeletionService;
    public JobDeletionController(JobDeletionService jobDeletionService) { this.jobDeletionService = jobDeletionService; }

    @DeleteMapping("/api/v1/jobs/{jobId}")
    public ResponseEntity<Void> delete(@PathVariable long jobId) throws IOException {
        jobDeletionService.delete(jobId);
        return ResponseEntity.noContent().build();
    }
}
