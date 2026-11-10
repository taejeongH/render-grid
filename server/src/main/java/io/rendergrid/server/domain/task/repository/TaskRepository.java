package io.rendergrid.server.domain.task.repository;

import io.rendergrid.server.domain.task.entity.Task;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Collection;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface TaskRepository extends JpaRepository<Task, Long> {
    @Query("""
            select task
            from Task task
            where task.jobId = :jobId
                and task.status = :status
                and (task.retryAvailableAt is null
                    or task.retryAvailableAt <= :now)
            order by task.frameNumber
            """)
    // 예약이 없거나 서버 현재 시각에 도달한 Task만 프레임 순서로 선택한다. 호출자는 해당 Job을 잠근다.
    List<Task> findReadyTasks(@Param("jobId") long jobId, @Param("status") TaskStatus status,
                             @Param("now") Instant now, Pageable pageable);

    interface ReadyJob {
        long getJobId();
        long getFrameCount();
    }

    @Query("""
            select job.id as jobId, count(task) as frameCount
            from Job job, Task task
            where task.jobId = job.id
                and job.status in (io.rendergrid.server.domain.job.entity.JobStatus.PENDING,
                    io.rendergrid.server.domain.job.entity.JobStatus.RUNNING)
                and task.status = io.rendergrid.server.domain.task.entity.TaskStatus.PENDING
                and (task.retryAvailableAt is null or task.retryAvailableAt <= :now)
            group by job.id
            order by job.id
            """)
    List<ReadyJob> findReadyJobs(@Param("now") Instant now);

    List<Task> findByJobIdAndStatus(long jobId, TaskStatus status);
    Optional<Task> findFirstByJobIdAndStatusOrderByFrameNumberAsc(long jobId, TaskStatus status);

    Page<Task> findByJobId(long jobId, Pageable pageable);

    interface StatusCount {
        Long getJobId();
        TaskStatus getStatus();
        long getTaskCount();
    }

    @Query("""
            select task.jobId as jobId, task.status as status, count(task) as taskCount
            from Task task
            where task.jobId in :jobIds
            group by task.jobId, task.status
            """)
    List<StatusCount> countByJobIds(@Param("jobIds") Collection<Long> jobIds);
}
