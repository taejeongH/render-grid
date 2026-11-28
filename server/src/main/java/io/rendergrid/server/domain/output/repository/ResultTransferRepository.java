package io.rendergrid.server.domain.output.repository;

import io.rendergrid.server.domain.output.dto.ResultTransferPutRequest;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface ResultTransferRepository extends JpaRepository<ResultTransfer, UUID> {
    List<ResultTransfer> findByAttemptIdAndPurposeAndUploadMode(long attemptId, ResultTransfer.Purpose purpose, ResultTransfer.UploadMode uploadMode);
    @Query("""
            select new io.rendergrid.server.domain.output.dto.ResultTransferPutRequest(
                transfer.purpose, transfer.inputFingerprint, transfer.executionRound,
                transfer.fileFormat, transfer.expectedSize, transfer.workerWholeSha256)
            from ResultTransfer transfer
            where transfer.id = :transferId and transfer.attemptId = :attemptId
            """)
    Optional<ResultTransferPutRequest> findVerificationMetadata(UUID transferId, long attemptId);
}
