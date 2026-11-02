package io.rendergrid.server.domain.task.repository;

import io.rendergrid.server.domain.task.entity.Task;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface TaskRepository extends JpaRepository<Task, Long> {
    Optional<Task> findFirstByJobIdAndStatusOrderByFrameNumberAsc(long jobId, TaskStatus status);

    Page<Task> findByJobId(long jobId, Pageable pageable);

    interface StatusCount {
        Long getJobId();
        TaskStatus getStatus();
        long getTaskCount();
    }

    @Query("select task.jobId as jobId, task.status as status, count(task) as taskCount from Task task "
            + "where task.jobId in :jobIds group by task.jobId, task.status")
    List<StatusCount> countByJobIds(@Param("jobIds") Collection<Long> jobIds);
}
