package io.rendergrid.server.domain.output.repository;

import io.rendergrid.server.domain.output.entity.ResultTransfer;
import java.util.UUID;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ResultTransferRepository extends JpaRepository<ResultTransfer, UUID> {
    List<ResultTransfer> findByAttemptIdAndPurposeAndUploadMode(long attemptId, ResultTransfer.Purpose purpose, ResultTransfer.UploadMode uploadMode);
}
