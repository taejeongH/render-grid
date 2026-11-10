package io.rendergrid.server.domain.task.repository;

import io.rendergrid.server.domain.task.entity.TaskAttempt;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import java.util.Collection;
import java.time.Instant;
import java.util.List;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface TaskAttemptRepository extends JpaRepository<TaskAttempt, Long> {
    interface SlotTime {
        long getJobId();
        int getCpuCores();
        double getMeanMillis();
    }

    @Query("""
            select task.jobId as jobId, worker.cpuCores as cpuCores,
                avg(timestampdiff(nanosecond, attempt.assignedAt, attempt.finishedAt) / 1000000.0) as meanMillis
            from TaskAttempt attempt, Task task, Worker worker
            where task.id = attempt.taskId and task.jobId in :jobIds
                and worker.id = attempt.workerId and worker.cpuCores > 0
                and attempt.status = io.rendergrid.server.domain.task.entity.AttemptStatus.COMPLETED
                and attempt.processExitCode = 0 and attempt.executionReportedAt is not null
                and attempt.finishedAt > attempt.assignedAt
            group by task.jobId, worker.cpuCores
            """)
    List<SlotTime> findSuccessfulSlotTimes(@Param("jobIds") Collection<Long> jobIds);

    interface ActiveSlot {
        long getJobId();
        long getWorkerId();
        Instant getAssignedAt();
    }

    @Query("""
            select task.jobId as jobId, attempt.workerId as workerId, attempt.assignedAt as assignedAt
            from TaskAttempt attempt, Task task
            where task.id = attempt.taskId and task.currentAttemptId = attempt.id
                and task.status = io.rendergrid.server.domain.task.entity.TaskStatus.RUNNING
                and attempt.status in (io.rendergrid.server.domain.task.entity.AttemptStatus.ASSIGNED,
                    io.rendergrid.server.domain.task.entity.AttemptStatus.RUNNING)
                and attempt.leaseExpiresAt > :now
                and attempt.stopRequestedAt is null
            """)
    List<ActiveSlot> findActiveSlots(@Param("now") Instant now);

    List<TaskAttempt> findByTaskIdAndExecutionRound(long taskId, int executionRound);
    @Query("""
            select attempt from TaskAttempt attempt
            where attempt.workerId = :workerId
                and attempt.stopRequestedAt is not null
                and attempt.stopConfirmedAt is null
            order by attempt.id
            """)
    List<TaskAttempt> findPendingStopsByWorkerId(@Param("workerId") long workerId);
    @Query("""
            select attempt.id
            from TaskAttempt attempt, Task task, Job job
            where attempt.id > :afterId
                and task.currentAttemptId = attempt.id
                and task.id = attempt.taskId
                and job.id = task.jobId
                and job.status in (io.rendergrid.server.domain.job.entity.JobStatus.PENDING,
                    io.rendergrid.server.domain.job.entity.JobStatus.RUNNING,
                    io.rendergrid.server.domain.job.entity.JobStatus.CANCELLING)
                and task.status = io.rendergrid.server.domain.task.entity.TaskStatus.RUNNING
                and attempt.status in (io.rendergrid.server.domain.task.entity.AttemptStatus.ASSIGNED,
                    io.rendergrid.server.domain.task.entity.AttemptStatus.RUNNING)
                and attempt.leaseExpiresAt <= :now
            order by attempt.id
            """)
    // 만료 후보 ID를 제한 조회할 뿐 전이하지 않는다. Job 잠금 아래 현재 소유권과 시각을 다시 판정해야 한다.
    List<Long> findExpiredCurrentIds(@Param("afterId") long afterId, @Param("now") Instant now, Pageable pageable);

    Page<TaskAttempt> findByTaskId(long taskId, Pageable pageable);
    @Query("select coalesce(max(attempt.attemptNumber), 0) from TaskAttempt attempt where attempt.taskId = :taskId")
    int findMaxAttemptNumber(@Param("taskId") long taskId);

    @Query("""
            select distinct task.jobId
            from Task task, TaskAttempt attempt
            where attempt.id in :attemptIds
                and attempt.taskId = task.id
            order by task.jobId
            """)
    List<Long> findJobIds(@Param("attemptIds") Collection<Long> attemptIds);

    @Query("""
            select distinct task.jobId
            from TaskAttempt attempt, Task task
            where attempt.workerId = :workerId
                and task.currentAttemptId = attempt.id
                and task.id = attempt.taskId
                and task.status = io.rendergrid.server.domain.task.entity.TaskStatus.RUNNING
                and attempt.status in (io.rendergrid.server.domain.task.entity.AttemptStatus.ASSIGNED,
                    io.rendergrid.server.domain.task.entity.AttemptStatus.RUNNING)
            order by task.jobId
            """)
    List<Long> findCurrentActiveJobIdsByWorkerId(@Param("workerId") long workerId);

    @Query("""
            select attempt
            from TaskAttempt attempt, Task task
            where attempt.workerId = :workerId
                and task.currentAttemptId = attempt.id
                and task.id = attempt.taskId
                and task.status = io.rendergrid.server.domain.task.entity.TaskStatus.RUNNING
                and attempt.status in (io.rendergrid.server.domain.task.entity.AttemptStatus.ASSIGNED,
                    io.rendergrid.server.domain.task.entity.AttemptStatus.RUNNING)
            order by attempt.id
            """)
    // 상태와 현재 참조만으로 활성 실행을 찾는다. Lease가 만료된 미복구 실행도 포함해 중복 할당을 막는다.
    List<TaskAttempt> findCurrentActiveByWorkerId(@Param("workerId") long workerId);
}
