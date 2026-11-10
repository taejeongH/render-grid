package io.rendergrid.server.domain.job.repository;

import io.rendergrid.server.domain.job.entity.Job;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface JobRepository extends JpaRepository<Job, Long> {
    @Query("""
            select job.id
            from Job job
            where job.status in (io.rendergrid.server.domain.job.entity.JobStatus.PENDING,
                    io.rendergrid.server.domain.job.entity.JobStatus.RUNNING)
                and exists (
                    select 1 from Task task
                    where task.jobId = job.id
                        and task.status = io.rendergrid.server.domain.task.entity.TaskStatus.PENDING
                        and (task.retryAvailableAt is null or task.retryAvailableAt <= :now)
                )
            order by coalesce(job.lastAssignedAt, job.createdAt), job.id
            """)
    // 실행할 수 있는 프레임이 있는 Job 중 배정 기회를 가장 오래 기다린 순서로 읽는다.
    List<Long> findClaimableJobIds(@Param("now") Instant now, Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select job from Job job where job.id = :jobId")
    Optional<Job> findByIdForUpdate(@Param("jobId") long jobId);
}
