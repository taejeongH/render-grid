package io.rendergrid.server.domain.output.service;

import io.rendergrid.server.common.config.S3PutProperties;
import io.rendergrid.server.common.config.S3ReadProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.output.dto.ConfirmedOutput;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import io.rendergrid.server.domain.output.model.ResultLocator;
import io.rendergrid.server.domain.output.model.ResultStorageBackend;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Objects;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

@Service
@Transactional(propagation = Propagation.NEVER)
public class OutputReadService {
    private final OutputQueryService outputQueryService;
    private final OutputStorage outputStorage;
    private final ObjectProvider<S3PutGateway> s3PutGatewayProvider;
    private final S3PutProperties s3PutProperties;
    private final S3ReadProperties s3ReadProperties;
    public OutputReadService(OutputQueryService outputQueryService, OutputStorage outputStorage,
            ObjectProvider<S3PutGateway> s3PutGatewayProvider,S3PutProperties s3PutProperties,S3ReadProperties s3ReadProperties) {
        this.outputQueryService=outputQueryService;this.outputStorage=outputStorage;this.s3PutGatewayProvider=s3PutGatewayProvider;
        this.s3PutProperties=s3PutProperties;this.s3ReadProperties=s3ReadProperties;
    }
    public Resource resource(long jobId,ConfirmedOutput output) throws IOException {
        if(output.storageBackend()==ResultStorageBackend.DISK)return outputStorage.confirmedResource(output.storagePath());
        S3PutGateway gateway=boundGateway(output);
        try {
            var head=gateway.headVersion(output.bucket(),output.objectKey(),output.versionId());
            if(head.sdkHttpResponse()==null || !head.sdkHttpResponse().isSuccessful()
                    || !Objects.equals(output.versionId(),head.versionId()) || !Objects.equals(output.fileSize(),head.contentLength()))throw unavailable(null);
        }catch(BusinessException failure){throw failure;}catch(RuntimeException failure){throw unavailable(failure);}
        recheck(jobId,output);
        // 응답 길이는 DB 메타데이터에서 지정하고 Resource의 길이 계산으로 본문을 소비하지 않는다.
        return new InputStreamResource(()->openVersion(jobId,output),"고정 버전 S3 결과");
    }
    public InputStream png(long jobId,ConfirmedOutput output) throws IOException {
        return output.storageBackend()==ResultStorageBackend.DISK?outputStorage.openConfirmed(output.storagePath()):resource(jobId,output).getInputStream();
    }
    public void recheckZip(long jobId,List<ConfirmedOutput> outputs) {
        if(outputs.stream().anyMatch(output->output.storageBackend()==ResultStorageBackend.S3)
                && !outputs.equals(outputQueryService.list(jobId)))throw new BusinessException(OutputErrorCode.OUTPUT_NOT_FOUND);
    }
    public void rejectRange(ConfirmedOutput output,String range) {
        if(output.storageBackend()==ResultStorageBackend.S3 && range!=null)throw new BusinessException(OutputErrorCode.OUTPUT_RANGE_UNSUPPORTED);
    }
    private InputStream openVersion(long jobId,ConfirmedOutput output) {
        if(TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("S3 스트림은 DB 트랜잭션 밖에서 열어야 합니다.");
        S3PutGateway gateway=boundGateway(output);
        ResponseInputStream<GetObjectResponse> input;
        try{input=gateway.getVersion(output.bucket(),output.objectKey(),output.versionId());}
        catch(RuntimeException failure){throw unavailable(failure);}
        try {
            if(!Objects.equals(output.versionId(),input.response().versionId()) || !Objects.equals(output.fileSize(),input.response().contentLength()))throw unavailable(null);
            recheck(jobId,output);return input;
        }catch(RuntimeException | Error failure){
            try{input.close();}catch(IOException | RuntimeException cleanup){failure.addSuppressed(cleanup);}throw failure;
        }
    }
    private S3PutGateway boundGateway(ConfirmedOutput output) {
        if(!s3ReadProperties.testEnabled())throw unavailable(null);
        S3PutGateway gateway=s3PutGatewayProvider.getIfAvailable();
        if(gateway==null || !Objects.equals(s3PutProperties.bucket(),output.bucket())
                || !gateway.targetFingerprint().equals(output.storageTargetFingerprint()))throw unavailable(null);
        try{ResultLocator.s3(output.bucket(),output.objectKey(),output.versionId());}
        catch(IllegalArgumentException failure){throw unavailable(failure);}
        return gateway;
    }
    private void recheck(long jobId,ConfirmedOutput output) {
        if(!output.equals(outputQueryService.get(jobId,output.frameNumber())))throw new BusinessException(OutputErrorCode.OUTPUT_NOT_FOUND);
    }
    private BusinessException unavailable(Throwable cause){return cause==null?new BusinessException(OutputErrorCode.OUTPUT_STORAGE_UNAVAILABLE):new BusinessException(OutputErrorCode.OUTPUT_STORAGE_UNAVAILABLE,cause);}
}
