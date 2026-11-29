package io.rendergrid.server.domain.output.repository;

import io.rendergrid.server.domain.output.entity.RenderOutput;
import io.rendergrid.server.domain.output.dto.ConfirmedOutput;
import java.util.List;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;

public interface RenderOutputRepository extends JpaRepository<RenderOutput, Long> {
    Optional<RenderOutput> findByTaskId(Long taskId);

    @Query("""
            select new io.rendergrid.server.domain.output.dto.ConfirmedOutput(
                output.id, task.frameNumber, output.fileFormat, output.fileSize, output.createdAt, output.storagePath, job.outputPrefix, output.storageBackend,
                output.storageBucket, output.storageObjectKey, output.storageVersionId, transfer.storageTargetFingerprint)
            from RenderOutput output
                join Task task on task.id = output.taskId
                join Job job on job.id = task.jobId
                left join ResultTransfer transfer on transfer.id = output.resultTransferId
            where task.jobId = :jobId
            order by task.frameNumber
            """)
    List<ConfirmedOutput> findConfirmedByJobId(long jobId);

    @Query("""
            select new io.rendergrid.server.domain.output.dto.ConfirmedOutput(
                output.id, task.frameNumber, output.fileFormat, output.fileSize, output.createdAt, output.storagePath, job.outputPrefix, output.storageBackend,
                output.storageBucket, output.storageObjectKey, output.storageVersionId, transfer.storageTargetFingerprint)
            from RenderOutput output
                join Task task on task.id = output.taskId
                join Job job on job.id = task.jobId
                left join ResultTransfer transfer on transfer.id = output.resultTransferId
            where task.jobId = :jobId
                and task.frameNumber = :frame
            """)
    Optional<ConfirmedOutput> findConfirmedByJobIdAndFrame(long jobId, int frame);
}
