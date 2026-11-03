package io.rendergrid.server.domain.worker.repository;

import io.rendergrid.server.domain.worker.entity.Worker;
import org.springframework.data.jpa.repository.JpaRepository;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.List;
import java.time.Instant;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface WorkerRepository extends JpaRepository<Worker, Long> {
    @Query("""
            select worker.id
            from Worker worker
            where worker.id > :afterId
                and worker.status <> io.rendergrid.server.domain.worker.entity.WorkerStatus.OFFLINE
                and coalesce(worker.lastHeartbeatAt, worker.createdAt) <= :cutoff
            order by worker.id
            """)
    List<Long> findUnresponsiveIds(@Param("afterId") long afterId, @Param("cutoff") Instant cutoff, Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select worker from Worker worker where worker.id = :workerId")
    Optional<Worker> findByIdForUpdate(@Param("workerId") long workerId);
}
