package io.rendergrid.server.domain.job.repository;

import io.rendergrid.server.domain.job.entity.Job;
import org.springframework.data.jpa.repository.JpaRepository;

public interface JobRepository extends JpaRepository<Job, Long> {
}
