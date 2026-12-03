package io.rendergrid.server.domain.output.service;

import io.rendergrid.server.common.config.S3PutProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.output.dto.MultipartTransferRequest;
import io.rendergrid.server.domain.output.dto.MultipartStatusRequest;
import io.rendergrid.server.domain.output.dto.MultipartStatusResponse;
import io.rendergrid.server.domain.output.dto.MultipartCompletionRequest;
import io.rendergrid.server.domain.output.dto.MultipartTransferResponse;
import io.rendergrid.server.domain.output.dto.ResultTransferPutRequest;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import io.rendergrid.server.domain.output.entity.ResultTransfer.MultipartOperation;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import io.rendergrid.server.domain.output.model.MultipartEvidence;
import io.rendergrid.server.domain.output.repository.ResultTransferRepository;
import io.rendergrid.server.domain.output.repository.MultipartReceiptRepository;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import java.time.Clock;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** 단일 진행권을 먼저 커밋하고 외부 호출 뒤 권한을 다시 확인한다. VERIFIED는 Task 완료가 아니다. */
@Service
@Transactional(propagation=Propagation.NEVER)
public class ResultTransferMultipartService {
    private final ResultTransferRepository resultTransferRepository;
    private final MultipartReceiptRepository multipartReceiptRepository;
    private final ResultTransferPutService resultTransferPutService;
    private final ProjectRepository projectRepository;
    private final JobRepository jobRepository;
    private final TaskRepository taskRepository;
    private final ObjectProvider<S3PutGateway> s3PutGatewayProvider;
    private final ObjectProvider<S3MultipartGateway> s3MultipartGatewayProvider;
    private final S3PutProperties s3PutProperties;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;
    private final JsonMapper jsonMapper=JsonMapper.builder().build();
    public ResultTransferMultipartService(ResultTransferRepository resultTransferRepository,MultipartReceiptRepository multipartReceiptRepository,
            ResultTransferPutService resultTransferPutService,ProjectRepository projectRepository,JobRepository jobRepository,TaskRepository taskRepository,
            ObjectProvider<S3PutGateway> s3PutGatewayProvider,ObjectProvider<S3MultipartGateway> s3MultipartGatewayProvider,
            S3PutProperties s3PutProperties,Clock clock,PlatformTransactionManager transactionManager) {
        this.resultTransferRepository=resultTransferRepository;this.multipartReceiptRepository=multipartReceiptRepository;this.resultTransferPutService=resultTransferPutService;
        this.projectRepository=projectRepository;this.jobRepository=jobRepository;this.taskRepository=taskRepository;
        this.s3PutGatewayProvider=s3PutGatewayProvider;this.s3MultipartGatewayProvider=s3MultipartGatewayProvider;
        this.s3PutProperties=s3PutProperties;this.clock=clock;transactionTemplate=new TransactionTemplate(transactionManager);
    }
    private record Context(ResultTransfer transfer,long projectId,long jobId){}
    private record Reservation(Context context,boolean create){}

    /** 데이터 읽기만 수행한다. 기존 권한 잠금 순서를 위해 짧은 일반 TX를 쓰며 원격 호출/갱신은 없다. */
    public MultipartStatusResponse status(long attemptId,UUID id,Long workerId,MultipartStatusRequest request) {
        requireEnabled();
        if(request.plan().metadata().purpose()!=ResultTransfer.Purpose.NORMAL)throw conflict();
        return transactionTemplate.execute(status->{
            var transfer=authorized(attemptId,id,workerId,null).transfer();
            requireBinding(transfer,request.plan().metadata());
            if(transfer.getPurpose()!=ResultTransfer.Purpose.NORMAL||!Objects.equals(request.uploadId(),transfer.getMultipartUploadId())
                ||!Objects.equals(request.workerUploadTargetFingerprint(),workerUploadTargetFingerprint(transfer))||!encode(request.plan()).equals(transfer.getMultipartPlan())
                ||!encode(request.manifest()).equals(transfer.getMultipartCompletionManifest()))throw conflict();
            try{MultipartEvidence.requireVerifiedNormalTransfer(transfer);}catch(IllegalArgumentException invalid){throw new BusinessException(OutputErrorCode.OUTPUT_CONFLICT,invalid);}
            authorized(attemptId,id,workerId,null);
            return new MultipartStatusResponse(request,response(transfer,List.of()));
        });
    }

    public MultipartTransferResponse create(long attemptId,Long workerId,String secret,MultipartTransferRequest request) {
        S3MultipartGateway gateway=requireEnabled();
        if(request.metadata().fileSize()>s3PutProperties.maxFileSize())throw new BusinessException(CommonErrorCode.UPLOAD_LIMIT_EXCEEDED);
        transactionTemplate.executeWithoutResult(status->resultTransferPutService.requireTransferSource(attemptId,workerId,secret,request.metadata()));
        try{s3PutGatewayProvider.getObject().requireVersioning();}
        catch(BusinessException failure){throw failure;}catch(RuntimeException failure){throw unavailable(failure);}
        Reservation reservation=transactionTemplate.execute(status->{
            var source=resultTransferPutService.requireTransferSource(attemptId,workerId,secret,request.metadata());
            var matches=resultTransferRepository.findByAttemptIdAndPurposeAndUploadMode(attemptId,request.metadata().purpose(),ResultTransfer.UploadMode.MULTIPART);
            if(matches.size()>1)throw conflict();
            if(!matches.isEmpty()) {
                ResultTransfer existing=matches.getFirst();requireBinding(existing,request.metadata());
                if(!encode(request).equals(existing.getMultipartPlan()) || existing.getState()!=ResultTransfer.State.ISSUED || existing.getMultipartOperation()!=MultipartOperation.READY)throw conflict();
                return new Reservation(context(existing),false);
            }
            UUID id=UUID.randomUUID();var m=request.metadata();
            ResultTransfer transfer=new ResultTransfer(id,source.getTaskId(),attemptId,m.executionRound(),m.inputFingerprint(),m.purpose(),s3PutProperties.bucket(),
                "attempt-results/"+attemptId+"/transfers/"+id,m.fileSize(),m.fileFormat(),m.sha256(),clock.instant());
            transfer.reserveMultipart(encode(request),s3PutGatewayProvider.getObject().targetFingerprint(),clock.instant().plus(s3PutProperties.urlTtl()),clock.instant());
            resultTransferRepository.saveAndFlush(transfer);return new Reservation(context(transfer),true);
        });
        Context captured=reservation.context();String uploadId=null;
        if(reservation.create()) {
            try {
                uploadId=gateway.create(captured.transfer());
                if(uploadId==null || uploadId.isBlank())throw new IllegalStateException("저장소 Multipart 식별자가 없습니다.");
                String actual=uploadId;
                transactionTemplate.executeWithoutResult(status->{
                    Context current=authorized(attemptId,captured.transfer().getId(),workerId,secret);
                    if(current.transfer().getMultipartOperation()!=MultipartOperation.CREATING)throw conflict();
                    current.transfer().multipartCreated(actual,clock.instant());resultTransferRepository.saveAndFlush(current.transfer());
                });
            }catch(RuntimeException failure){hold(captured,receipt("CREATE",uploadId,null,failure),uploadId,failure);throw unavailable(failure);}
        }
        return urls(attemptId,captured.transfer().getId(),workerId,secret);
    }
    public MultipartTransferResponse urls(long attemptId,UUID id,Long workerId,String secret) {
        S3MultipartGateway gateway=requireEnabled();
        return transactionTemplate.execute(status->{
            Context current=authorized(attemptId,id,workerId,secret);var transfer=current.transfer();
            if(transfer.getState()!=ResultTransfer.State.ISSUED || transfer.getMultipartOperation()!=MultipartOperation.READY)throw conflict();
            var parts=plan(transfer).parts().stream().map(p->gateway.partUrl(transfer,p)).toList();
            for(var part:parts)transfer.authorizeMultipartUntil(part.expiresAt(),clock.instant());
            resultTransferRepository.saveAndFlush(transfer);
            authorized(attemptId,id,workerId,secret);
            return response(transfer,parts);
        });
    }
    public MultipartTransferResponse complete(long attemptId,UUID id,Long workerId,String secret,MultipartCompletionRequest manifest) {
        S3MultipartGateway gateway=requireEnabled();
        Context captured=transactionTemplate.execute(status->{
            Context current=authorized(attemptId,id,workerId,secret);var transfer=current.transfer();
            MultipartEvidence.requireManifest(plan(transfer),manifest);
            if(transfer.getState()==ResultTransfer.State.VERIFIED && transfer.getMultipartOperation()==MultipartOperation.COMPLETED) {
                if(!encode(manifest).equals(transfer.getMultipartCompletionManifest()))throw conflict();return current;
            }
            if(transfer.getState()!=ResultTransfer.State.ISSUED || transfer.getMultipartOperation()!=MultipartOperation.READY)throw conflict();
            transfer.reserveMultipartOperation(MultipartOperation.COMPLETING,encode(manifest),clock.instant());resultTransferRepository.saveAndFlush(transfer);return current;
        });
        if(captured.transfer().getState()==ResultTransfer.State.VERIFIED)return response(captured.transfer(),List.of());
        String observed=null;
        try {
            var transfer=captured.transfer();var plan=plan(transfer);var listed=gateway.list(transfer);
            if(!transfer.getMultipartUploadId().equals(listed.uploadId()) || !transfer.getBucket().equals(listed.bucket()) || !transfer.getObjectKey().equals(listed.key()))throw conflict();
            MultipartEvidence.requireListed(plan,manifest,listed);
            var completed=gateway.complete(transfer,plan,manifest);
            Map<String,Object> fields=new LinkedHashMap<>();fields.put("operation","COMPLETE");fields.put("uploadId",transfer.getMultipartUploadId());
            fields.put("versionId",completed.versionId());fields.put("checksum",completed.checksumSHA256());fields.put("checksumType",completed.checksumTypeAsString());
            fields.put("listParts",listed.parts().stream().map(p->{Map<String,Object> f=new LinkedHashMap<>();f.put("partNumber",p.partNumber());f.put("size",p.size());f.put("etag",p.eTag());f.put("checksumSHA256",p.checksumSHA256());return f;}).toList());
            observed=encode(fields);
            String version=completed.versionId();
            if(version==null || version.isBlank() || "null".equals(version))throw conflict();
            var head=s3PutGatewayProvider.getObject().headVersion(transfer.getBucket(),transfer.getObjectKey(),version);
            MultipartEvidence.requireCompleted(plan,completed,head);String retained=observed;
            return transactionTemplate.execute(status->{
                var current=authorized(attemptId,id,workerId,secret).transfer();
                if(current.getMultipartOperation()!=MultipartOperation.COMPLETING || !encode(manifest).equals(current.getMultipartCompletionManifest()))throw conflict();
                current.completeMultipartEvidence(version,MultipartEvidence.composite(plan),retained,clock.instant());resultTransferRepository.saveAndFlush(current);
                authorized(attemptId,id,workerId,secret);return response(current,List.of());
            });
        }catch(RuntimeException failure){hold(captured,observed==null?receipt("COMPLETE",captured.transfer().getMultipartUploadId(),null,failure):observed,null,failure);throw unavailable(failure);}
    }
    public MultipartTransferResponse abort(long attemptId,UUID id,Long workerId,String secret) {
        S3MultipartGateway gateway=requireEnabled();
        Context captured=transactionTemplate.execute(status->{
            var current=authorized(attemptId,id,workerId,secret);var transfer=current.transfer();
            if(transfer.getState()==ResultTransfer.State.HELD && transfer.getMultipartOperation()==MultipartOperation.ABORTED)return current;
            if(transfer.getState()!=ResultTransfer.State.ISSUED || transfer.getMultipartOperation()!=MultipartOperation.READY)throw conflict();
            transfer.reserveMultipartOperation(MultipartOperation.ABORTING,null,clock.instant());resultTransferRepository.saveAndFlush(transfer);return current;
        });
        if(captured.transfer().getMultipartOperation()==MultipartOperation.ABORTED)return response(captured.transfer(),List.of());
        try {
            gateway.abort(captured.transfer());String receipt=receipt("ABORT",captured.transfer().getMultipartUploadId(),"ABORTED",null);
            return transactionTemplate.execute(status->{
                var transfer=authorized(attemptId,id,workerId,secret).transfer();
                transfer.abortMultipartEvidence(receipt,clock.instant());resultTransferRepository.saveAndFlush(transfer);return response(transfer,List.of());
            });
        }catch(RuntimeException failure){hold(captured,receipt("ABORT",captured.transfer().getMultipartUploadId(),null,failure),null,failure);throw unavailable(failure);}
    }
    /** 기존 서버 대상 해시와 별개인 Worker의 query 제외 업로드 URL 해시다. prefix endpoint는 추측하지 않는다. */
    private String workerUploadTargetFingerprint(ResultTransfer transfer){
        var endpoint=s3PutProperties.endpoint();String path=endpoint.getRawPath();
        if(path!=null&&!path.isEmpty()&&!path.equals("/"))throw conflict();
        try{
            URI target=new URI(endpoint.getScheme(),endpoint.getAuthority(),"/"+transfer.getBucket()+"/"+transfer.getObjectKey(),null,null);
            String value=target.getScheme()+"://"+target.getAuthority()+target.getRawPath();
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        }catch(URISyntaxException failure){throw new BusinessException(OutputErrorCode.OUTPUT_CONFLICT,failure);}
        catch(NoSuchAlgorithmException failure){throw new IllegalStateException("SHA-256을 사용할 수 없습니다.",failure);}
    }
    private Context authorized(long attemptId,UUID id,Long workerId,String secret) {
        ResultTransferPutRequest metadata=resultTransferRepository.findVerificationMetadata(id,attemptId).orElseThrow(this::conflict);
        resultTransferPutService.requireTransferSource(attemptId,workerId,secret,metadata);
        ResultTransfer transfer=resultTransferRepository.findById(id).orElseThrow(this::conflict);requireBinding(transfer,metadata);
        if(transfer.getUploadMode()!=ResultTransfer.UploadMode.MULTIPART || transfer.getMultipartPlan()==null)throw conflict();
        return context(transfer);
    }
    private void requireBinding(ResultTransfer transfer,ResultTransferPutRequest metadata) {
        if(transfer.getPurpose()!=metadata.purpose() || transfer.getExecutionRound()!=metadata.executionRound() || !transfer.getInputFingerprint().equals(metadata.inputFingerprint())
                || transfer.getExpectedSize()!=metadata.fileSize() || !transfer.getFileFormat().equals(metadata.fileFormat()) || !transfer.getWorkerWholeSha256().equals(metadata.sha256())
                || !s3PutProperties.bucket().equals(transfer.getBucket()) || !s3PutGatewayProvider.getObject().targetFingerprint().equals(transfer.getStorageTargetFingerprint()))throw conflict();
    }
    private Context context(ResultTransfer transfer) {
        long jobId=taskRepository.findById(transfer.getTaskId()).orElseThrow(this::conflict).getJobId();
        return new Context(transfer,jobRepository.findProjectId(jobId).orElseThrow(this::conflict),jobId);
    }
    private void hold(Context captured,String receipt,String uploadId,RuntimeException original) {
        try{transactionTemplate.executeWithoutResult(status->{
            projectRepository.findByIdForUpdate(captured.projectId());jobRepository.findByIdForUpdate(captured.jobId());
            var current=resultTransferRepository.findById(captured.transfer().getId());
            if(current.isPresent()) {
                var transfer=current.get();
                if(!Objects.equals(transfer.getObjectKey(),captured.transfer().getObjectKey()) || !Objects.equals(transfer.getMultipartPlan(),captured.transfer().getMultipartPlan()))throw conflict();
                if(uploadId!=null && transfer.getMultipartUploadId()==null && transfer.getState()==ResultTransfer.State.ISSUED)transfer.bindMultipartUpload(uploadId,clock.instant());
                transfer.holdMultipart(receipt,clock.instant());resultTransferRepository.saveAndFlush(transfer);
            }else if(!multipartReceiptRepository.retain(captured.transfer().getId(),captured.transfer().getBucket(),captured.transfer().getObjectKey(),captured.transfer().getMultipartOperation().name(),receipt))
                throw new IllegalStateException("삭제 후 Multipart 관측을 보존할 소유권 기록이 없습니다.");
        });}catch(RuntimeException preservation){original.addSuppressed(preservation);}
    }
    private String receipt(String operation,String uploadId,String disposition,RuntimeException failure) {
        Map<String,Object> values=new LinkedHashMap<>();values.put("operation",operation);values.put("uploadId",uploadId);values.put("disposition",disposition);
        values.put("failureType",failure==null?null:failure.getClass().getSimpleName());return encode(values);
    }
    private MultipartTransferRequest plan(ResultTransfer transfer){return jsonMapper.readValue(transfer.getMultipartPlan(),MultipartTransferRequest.class);}
    private String encode(Object value){return jsonMapper.writeValueAsString(value);}
    private MultipartTransferResponse response(ResultTransfer transfer,List<MultipartTransferResponse.PartUrl> parts) {
        return new MultipartTransferResponse(transfer.getId(),transfer.getState().name(),transfer.getMultipartOperation().name(),transfer.getVersionId(),transfer.getStorageChecksumType(),transfer.getStorageChecksumValue(),parts);
    }
    private S3MultipartGateway requireEnabled() {
        var gateway=s3MultipartGatewayProvider.getIfAvailable();
        if(!s3PutProperties.testEnabled() || gateway==null || s3PutGatewayProvider.getIfAvailable()==null)throw new BusinessException(OutputErrorCode.RESULT_TRANSFER_DISABLED);
        return gateway;
    }
    private BusinessException conflict(){return new BusinessException(OutputErrorCode.OUTPUT_CONFLICT);}
    private BusinessException unavailable(RuntimeException cause){return new BusinessException(OutputErrorCode.RESULT_TRANSFER_UNAVAILABLE,cause);}
}
