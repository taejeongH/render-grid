package io.rendergrid.server.domain.task.repository;

import io.rendergrid.server.domain.task.entity.TaskAttempt;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import java.util.Collection;
import java.util.List;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface TaskAttemptRepository extends JpaRepository<TaskAttempt, Long> {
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
    List<TaskAttempt> findCurrentActiveByWorkerId(@Param("workerId") long workerId);
}
