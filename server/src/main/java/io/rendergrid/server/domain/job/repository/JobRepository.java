package io.rendergrid.server.domain.job.repository;

import io.rendergrid.server.domain.job.entity.Job;
import org.springframework.data.jpa.repository.JpaRepository;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.List;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface JobRepository extends JpaRepository<Job, Long> {
    @Query("select job.projectId from Job job where job.id = :jobId")
    Optional<Long> findProjectId(@Param("jobId") long jobId);

    @Query("select job.id from Job job where job.projectId = :projectId order by job.id")
    List<Long> findProjectJobIds(@Param("projectId") long projectId);

    long countByProjectId(long projectId);

    @Query("""
            select distinct job.id
            from Job job, Task task
            where task.jobId = job.id
                and job.status in (io.rendergrid.server.domain.job.entity.JobStatus.PENDING,
                    io.rendergrid.server.domain.job.entity.JobStatus.RUNNING)
                and task.status = io.rendergrid.server.domain.task.entity.TaskStatus.PENDING
            order by job.id
            """)
    // 재시도 예약 시각은 포함하지 않은 후보 목록이다. 잠금 후 준비된 Task가 실제로 있는지 다시 확인한다.
    List<Long> findClaimableJobIds();

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select job from Job job where job.id = :jobId")
    Optional<Job> findByIdForUpdate(@Param("jobId") long jobId);
}
