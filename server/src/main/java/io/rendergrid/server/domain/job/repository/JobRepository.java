package io.rendergrid.server.domain.job.repository;

import io.rendergrid.server.domain.job.entity.Job;
import org.springframework.data.jpa.repository.JpaRepository;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface JobRepository extends JpaRepository<Job, Long> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select job from Job job where job.id = :jobId")
    Optional<Job> findByIdForUpdate(@Param("jobId") long jobId);
}
