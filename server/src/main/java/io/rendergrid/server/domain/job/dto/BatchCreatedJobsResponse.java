package io.rendergrid.server.domain.job.dto;

import io.rendergrid.server.domain.job.entity.JobStatus;
import java.util.List;

/** 요청 순서의 Scene–Job 대응을 반환한다. 같은 입력의 재요청도 새로운 Job 목록을 반환한다. */
public record BatchCreatedJobsResponse(List<CreatedSceneJob> jobs, long totalTasks) {
    public record CreatedSceneJob(String sceneName, long jobId, JobStatus status, long totalTasks) {}
}
