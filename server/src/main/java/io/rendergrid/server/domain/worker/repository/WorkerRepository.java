package io.rendergrid.server.domain.worker.repository;

import io.rendergrid.server.domain.worker.entity.Worker;
import org.springframework.data.jpa.repository.JpaRepository;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface WorkerRepository extends JpaRepository<Worker, Long> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select worker from Worker worker where worker.id = :workerId")
    Optional<Worker> findByIdForUpdate(@Param("workerId") long workerId);
}
