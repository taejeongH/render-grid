package io.rendergrid.server.domain.worker.repository;

import io.rendergrid.server.domain.worker.entity.Worker;
import org.springframework.data.jpa.repository.JpaRepository;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.List;
import java.util.Collection;
import java.time.Instant;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface WorkerRepository extends JpaRepository<Worker, Long> {
    @Query("""
            select count(worker) > 0 from Worker worker
            where worker.renderMemoryLimitBytes >= :minimumBytes
                and worker.status <> io.rendergrid.server.domain.worker.entity.WorkerStatus.OFFLINE
                and worker.lastHeartbeatAt > :cutoff
            """)
    boolean existsLargerRenderWorker(@Param("minimumBytes") long minimumBytes, @Param("cutoff") Instant cutoff);

    interface ReadyWorker {
        long getWorkerId();
        Instant getIdleSince();
    }

    @Query("""
            select worker.id as workerId, worker.idleSince as idleSince
            from Worker worker
            where worker.id in :workerIds
                and worker.status = io.rendergrid.server.domain.worker.entity.WorkerStatus.IDLE
                and worker.availableSlots = 1
                and worker.lastHeartbeatAt > :cutoff
                and worker.idleSince is not null
            order by case when worker.cpuCores is null then 1 else 0 end,
                worker.cpuCores desc, worker.idleSince, worker.id
            """)
    List<ReadyWorker> findReadyWorkers(@Param("workerIds") Collection<Long> workerIds, @Param("cutoff") Instant cutoff);

    @Query("""
            select worker.id
            from Worker worker
            where worker.id > :afterId
                and worker.status <> io.rendergrid.server.domain.worker.entity.WorkerStatus.OFFLINE
                and coalesce(worker.lastHeartbeatAt, worker.createdAt) <= :cutoff
            order by worker.id
            """)
    // 최초 Heartbeat 전에는 등록 시각을 사용하며 잠금 후 재검사를 위한 후보 ID만 반환한다.
    List<Long> findUnresponsiveIds(@Param("afterId") long afterId, @Param("cutoff") Instant cutoff, Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select worker from Worker worker where worker.id = :workerId")
    Optional<Worker> findByIdForUpdate(@Param("workerId") long workerId);
}
