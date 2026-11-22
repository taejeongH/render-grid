package io.rendergrid.server.domain.task.service;

import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.task.entity.Task;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import java.time.Clock;
import java.util.Optional;
import java.util.Collection;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TaskSelectionService {
    /** 선택 시 건 Job Lock과 관리 중인 엔티티를 같은 배정 트랜잭션에서 사용한다. */
    public record SelectedTask(Job job, Task task) {}

    private final JobRepository jobRepository;
    private final TaskRepository taskRepository;
    private final Clock clock;

    public TaskSelectionService(JobRepository jobRepository, TaskRepository taskRepository, Clock clock) {
        this.jobRepository = jobRepository;
        this.taskRepository = taskRepository;
        this.clock = clock;
    }

    /**
     * Job ID 순으로 Lock을 걸고 실행 가능한 Job의 준비된 첫 프레임을 선택한다.
     * 선택 후 Lock이 풀리지 않도록 호출자의 배정 트랜잭션 참여를 강제한다.
     * 후보 조회 이후 취소되거나 삭제된 Job과 아직 재시도할 수 없는 Task는 건너뛴다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<SelectedTask> selectForAssignment() {
        return selectForAssignment(null);
    }

    /** Worker 후보 ID는 Lock 없이 받고 Job Lock 이후 예산 조건을 만족하는 FIFO Task를 선택한다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<SelectedTask> selectForAssignment(Collection<Long> workerIds) {
        for (Long jobId : jobRepository.findClaimableJobIds()) {
            Job job = jobRepository.findByIdForUpdate(jobId).orElse(null);
            if (job == null || job.getStatus() != JobStatus.PENDING && job.getStatus() != JobStatus.RUNNING) continue;
            Optional<Task> task = (workerIds == null
                    ? taskRepository.findReadyTasks(jobId, TaskStatus.PENDING, clock.instant(), PageRequest.of(0, 1))
                    : taskRepository.findReadyTasksForWorkers(jobId, TaskStatus.PENDING, clock.instant(), workerIds, PageRequest.of(0, 1)))
                    .stream().findFirst();
            if (task.isPresent()) return Optional.of(new SelectedTask(job, task.get()));
        }
        return Optional.empty();
    }
}
