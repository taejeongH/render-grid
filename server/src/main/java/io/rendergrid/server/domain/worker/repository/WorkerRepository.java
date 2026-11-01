package io.rendergrid.server.domain.worker.repository;

import io.rendergrid.server.domain.worker.entity.Worker;
import org.springframework.data.jpa.repository.JpaRepository;

public interface WorkerRepository extends JpaRepository<Worker, Long> {
}
