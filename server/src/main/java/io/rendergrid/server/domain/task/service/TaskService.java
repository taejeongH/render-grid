package io.rendergrid.server.domain.task.service;

import io.rendergrid.server.common.dto.PageResponse;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.domain.job.exception.JobErrorCode;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.task.dto.TaskResponse;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TaskService {
    private final TaskRepository taskRepository;
    private final JobRepository jobRepository;

    public TaskService(TaskRepository taskRepository, JobRepository jobRepository) {
        this.taskRepository = taskRepository;
        this.jobRepository = jobRepository;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PageResponse<TaskResponse> getTasks(long jobId, Pageable pageable) {
        if (!jobRepository.existsById(jobId)) throw new BusinessException(JobErrorCode.JOB_NOT_FOUND);
        if (pageable.isUnpaged() || pageable.getPageSize() > 100) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        Pageable taskPageable = PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(), Sort.by("frameNumber"));
        return PageResponse.from(taskRepository.findByJobId(jobId, taskPageable).map(TaskResponse::from));
    }
}
