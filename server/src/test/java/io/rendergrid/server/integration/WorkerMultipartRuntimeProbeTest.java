package io.rendergrid.server.integration;

import io.rendergrid.server.domain.output.service.S3PutGateway;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import jakarta.persistence.Column;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkerMultipartRuntimeProbeTest {
    @Test void transferVersionProjectionMatchesJpaColumn() throws Exception {
        String column=ResultTransfer.class.getDeclaredField("versionId").getAnnotation(Column.class).name();
        assertEquals(column+" AS storage_version_id",WorkerMultipartRuntimeProbe.TRANSFER_VERSION_COLUMN);
    }
    @Test void storageCallCountsWithoutChangingDelegate(){
        S3PutGateway delegate=mock(S3PutGateway.class);
        int before=WorkerMultipartRuntimeProbe.storageCounts().getOrDefault("requireVersioning",0);
        S3PutGateway observed=(S3PutGateway)WorkerMultipartRuntimeProbe.wrap(delegate);
        observed.requireVersioning();verify(delegate).requireVersioning();
        assertEquals(before+1,WorkerMultipartRuntimeProbe.storageCounts().get("requireVersioning"));
    }
    @Test void storageCallInsideTransactionFailsBeforeDelegate(){
        S3PutGateway delegate=mock(S3PutGateway.class);
        S3PutGateway observed=(S3PutGateway)WorkerMultipartRuntimeProbe.wrap(delegate);
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try{assertThrows(IllegalStateException.class,observed::requireVersioning);verifyNoInteractions(delegate);}
        finally{TransactionSynchronizationManager.setActualTransactionActive(false);}
    }
}
