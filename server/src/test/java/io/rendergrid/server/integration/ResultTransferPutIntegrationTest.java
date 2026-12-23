package io.rendergrid.server.integration;

import io.rendergrid.server.ServerApplication;
import io.rendergrid.server.domain.output.service.OutputValidator;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.common.config.WorkerProperties;
import software.amazon.awssdk.core.sync.RequestBody;
import java.util.zip.ZipInputStream;
import io.rendergrid.server.domain.output.dto.CompleteOutputRequest;
import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.file.LinkOption;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.io.TempDir;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.test.util.ReflectionTestUtils;
import io.rendergrid.server.common.config.S3PreviewProperties;
import io.rendergrid.server.domain.output.service.PreviewRaceCache;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import io.rendergrid.server.domain.output.service.ResultTransferPutService;
import io.rendergrid.server.domain.output.service.ResultTransferVerifyService;
import io.rendergrid.server.domain.output.service.OutputService;
import io.rendergrid.server.domain.output.service.ResultTransferFinalizeService;
import io.rendergrid.server.domain.output.repository.RenderOutputRepository;
import io.rendergrid.server.domain.output.model.ResultStorageBackend;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import io.rendergrid.server.domain.task.entity.TaskAttempt;
import io.rendergrid.server.domain.task.entity.AttemptStatus;
import io.rendergrid.server.domain.output.service.RecoveryCredential;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository;
import java.sql.DriverManager;
import java.sql.SQLException;
import org.springframework.dao.DataAccessException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import io.rendergrid.server.domain.output.controller.ResultTransferMultipartController;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import io.rendergrid.server.domain.output.entity.RenderOutput;
import io.rendergrid.server.domain.output.service.OutputStorage;
import io.rendergrid.server.domain.job.service.JobService;
import io.rendergrid.server.domain.job.repository.JobDeletionRepository;

import io.rendergrid.server.common.config.S3PutProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.service.JobDeletionService;
import io.rendergrid.server.domain.project.service.ProjectDeletionService;
import io.rendergrid.server.domain.output.dto.ResultTransferPutRequest;
import io.rendergrid.server.domain.output.dto.ResultTransferVerifyRequest;
import io.rendergrid.server.domain.output.dto.ResultTransferPutResponse;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import io.rendergrid.server.domain.output.repository.ResultTransferRepository;
import io.rendergrid.server.domain.output.service.ResultCandidateService;
import io.rendergrid.server.domain.output.service.S3PutGateway;
import io.rendergrid.server.domain.task.dto.ClaimTaskResponse;
import io.rendergrid.server.domain.task.service.TaskAssignmentService;
import io.rendergrid.server.domain.task.service.TaskCancellationService;
import io.rendergrid.server.domain.worker.dto.HeartbeatRequest;
import io.rendergrid.server.domain.worker.dto.RegisterWorkerRequest;
import io.rendergrid.server.domain.worker.service.WorkerService;
import io.rendergrid.server.domain.worker.service.WorkerDetectionService;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.regex.Pattern;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.HashSet;
import java.util.function.BooleanSupplier;
import java.util.Map;
import java.util.UUID;
import javax.imageio.ImageIO;
import java.security.MessageDigest;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.http.SdkHttpResponse;
import java.net.SocketTimeoutException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.JsonNode;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.aop.framework.ProxyFactory;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@Tag("postgres")
class ResultTransferPutIntegrationTest {
    private static boolean staleRecheckAborted;
    @Test void realWorkerMultipartStatusRejectsChangedExecutionRound()throws Exception{
        Assumptions.assumeTrue("true".equals(System.getenv("TEST_WORKER_MULTIPART_ROUND_FENCING")));runMultipartReassignment(true);
    }
    /** 실제 기본 주기 스캐너와 재시도 대기를 거친 새 Worker 결과를 과거 NORMAL 저널이 침범하지 않는다. */
    @Test void realWorkerMultipartStatusRejectsReassignedAttempt()throws Exception{
        Assumptions.assumeTrue("true".equals(System.getenv("TEST_WORKER_MULTIPART_REASSIGNMENT")));runMultipartReassignment(false);
    }
    private void runMultipartReassignment(boolean changeRound)throws Exception{
        LiveWorker live=prepareLiveWorker();var evidence=new LinkedHashMap<String,Object>();Process source=null,restarted=null,replacement=null;Path receiptPath=null;Throwable primary=null;
        try(var lost=new WorkerRestartProxy(base,WorkerRestartProxy.Gate.MULTIPART_COMPLETE_RESPONSE);
            var stale=new WorkerRestartProxy(base,WorkerRestartProxy.Gate.NONE);
            var successor=new WorkerRestartProxy(base,WorkerRestartProxy.Gate.NONE)){
            assertTrue(context.getEnvironment().getProperty("rendergrid.worker.detection-enabled",Boolean.class,false));
            evidence.put("scannerMode","AUTOMATIC_SCHEDULED_DEFAULT_5S");evidence.put("leaseSeconds",context.getBean(WorkerProperties.class).leaseDuration().toSeconds());
            live.builder().environment().put("SERVER_URL",lost.base());source=live.builder().start();evidence.put("sourcePid",source.pid());evidence.put("sourceStarted",source.info().startInstant().orElseThrow().toString());assertTrue(lost.reached.await(90,TimeUnit.SECONDS));
            try(var paths=Files.walk(live.work().resolve("result-recovery"))){receiptPath=paths.filter(path->path.getFileName().toString().equals("s3-multipart-NORMAL.json")).findFirst().orElseThrow();}
            var receipt=MAPPER.readTree(receiptPath.toFile());var journal=MAPPER.readTree(receiptPath.getParent().resolve("submission.json").toFile());assertEquals("COMPLETE_STARTED",receipt.path("stage").asString());assertFalse(receipt.path("held").asBoolean());
            long attempt=receipt.path("attemptId").longValue(),owner=receipt.path("workerId").longValue();Path original=receiptPath.getParent().resolve("output/result.exr");String sha=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(original)));
            assertEquals(receipt.path("wholeSha256").asString(),sha);long render=journal.path("processId").longValue();Instant renderStart=Instant.parse(journal.path("processStartedAt").asString());
            boolean stopped=jdbcTemplate.queryForObject("SELECT execution_stopped_at IS NOT NULL AND process_exit_code=0 FROM task_attempt WHERE id=?",Boolean.class,attempt);assertTrue(WorkerRestartSafety.allowed(WorkerRestartSafety.renderStopped(render,renderStart),stopped,WorkerRestartSafety.liveChildren(source)));
            evidence.put("receiptBefore",receipt);evidence.put("renderPid",render);evidence.put("renderStarted",renderStart.toString());evidence.put("physicalRenderStopped",true);evidence.put("sourceExecutionStopped",stopped);evidence.put("originalSha256",sha);evidence.put("beforeKill",reassignmentSnapshot());var sourceTransfer=jdbcTemplate.queryForMap("SELECT * FROM result_transfer WHERE attempt_id=?",attempt);var originalLease=jdbcTemplate.queryForObject("SELECT lease_expires_at FROM task_attempt WHERE id=?",Timestamp.class,attempt);
            evidence.put("sourceKilledAt",Instant.now().toString());source.destroyForcibly();assertTrue(source.waitFor(10,TimeUnit.SECONDS));evidence.put("sourceExitObserved",Instant.now().toString());lost.release.countDown();
            waitUntil(()->"EXPIRED".equals(jdbcTemplate.queryForObject("SELECT status FROM task_attempt WHERE id=?",String.class,attempt)),85);
            evidence.put("scannerExpiryObservedAt",Instant.now().toString());evidence.put("afterScanner",reassignmentSnapshot());assertEquals("PENDING",jdbcTemplate.queryForObject("SELECT status FROM task WHERE job_id=?",String.class,jobId));assertEquals(1,jdbcTemplate.queryForObject("SELECT retry_count FROM task WHERE job_id=?",Integer.class,jobId));
            if(changeRound){
                var premature=fixturePost("/api/v1/jobs/"+jobId+"/retry",null);assertEquals(409,premature.statusCode());assertEquals("JOB_RETRY_NOT_ALLOWED",MAPPER.readTree(premature.body()).path("code").asString());evidence.put("prematureRetryHttp",409);
                var expiryFixtures=new ArrayList<Map<String,Object>>();
                // 중간 Worker는 실제 HTTP 등록/idle/claim만 한다. OS 프로세스·렌더·stopped 보고를 만들지 않는다.
                for(int ordinal=2;ordinal<=4;ordinal++){
                    waitUntil(()->jdbcTemplate.queryForObject("SELECT retry_available_at<=CURRENT_TIMESTAMP FROM task WHERE job_id=?",Boolean.class,jobId),55);
                    var registered=fixturePost("/api/v1/internal/workers/register",new RegisterWorkerRequest("unresponsive-api-fixture-"+ordinal,1,1024L));assertEquals(201,registered.statusCode());long fixtureWorker=MAPPER.readTree(registered.body()).path("workerId").longValue();
                    assertEquals(200,fixturePost("/api/v1/internal/workers/"+fixtureWorker+"/heartbeat",new HeartbeatRequest(1,null,null,List.of())).statusCode());
                    var claimed=fixturePost("/api/v1/internal/tasks/claim",Map.of("workerId",fixtureWorker));assertEquals(200,claimed.statusCode());long idleAttempt=MAPPER.readTree(claimed.body()).path("attemptId").longValue();
                    var observation=new LinkedHashMap<String,Object>();observation.put("fixtureKind","HTTP_REGISTER_IDLE_CLAIM_NO_OS_PROCESS_NO_RENDER_NO_STOPPED");observation.put("ordinal",ordinal);observation.put("workerId",fixtureWorker);observation.put("attemptId",idleAttempt);observation.put("claimedObservedAt",Instant.now().toString());observation.put("afterClaim",reassignmentSnapshot());
                    assertEquals("ASSIGNED",jdbcTemplate.queryForObject("SELECT status FROM task_attempt WHERE id=?",String.class,idleAttempt));waitUntil(()->"EXPIRED".equals(jdbcTemplate.queryForObject("SELECT status FROM task_attempt WHERE id=?",String.class,idleAttempt)),80);observation.put("expiredObservedAt",Instant.now().toString());observation.put("afterExpiry",reassignmentSnapshot());expiryFixtures.add(observation);evidence.put("unresponsiveApiFixtures",expiryFixtures);
                }
                assertEquals("FAILED",jdbcTemplate.queryForObject("SELECT status FROM job WHERE id=?",String.class,jobId));assertEquals("FAILED",jdbcTemplate.queryForObject("SELECT status FROM task WHERE job_id=?",String.class,jobId));evidence.put("beforeManualRetry",reassignmentSnapshot());evidence.put("manualRetryRequestedAt",Instant.now().toString());var retried=fixturePost("/api/v1/jobs/"+jobId+"/retry",null);assertEquals(202,retried.statusCode());evidence.put("manualRetryHttp",202);evidence.put("manualRetryCommittedAt",Instant.now().toString());evidence.put("afterManualRetry",reassignmentSnapshot());
                assertEquals(2,jdbcTemplate.queryForObject("SELECT execution_round FROM task WHERE job_id=?",Integer.class,jobId));assertEquals(0,jdbcTemplate.queryForObject("SELECT retry_count FROM task WHERE job_id=?",Integer.class,jobId));assertNull(jdbcTemplate.queryForObject("SELECT current_attempt_id FROM task WHERE job_id=?",Long.class,jobId));
            }
            // 기본 10초와 jitter 대기 시각을 DB에서 읽고 실제 claim 가능 시각까지 기다린다.
            if(!changeRound)waitUntil(()->jdbcTemplate.queryForObject("SELECT retry_available_at<=CURRENT_TIMESTAMP FROM task WHERE job_id=?",Boolean.class,jobId),20);evidence.put("retryAvailableObservedAt",Instant.now().toString());
            Path replacementWork=live.root().resolve("replacement");Files.createDirectories(replacementWork);replacement=otherWorker(live,replacementWork,successor.base(),"owned-replacement").start();evidence.put("replacementPid",replacement.pid());evidence.put("replacementStarted",replacement.info().startInstant().orElseThrow().toString());
            waitUntil(()->jdbcTemplate.queryForObject("SELECT count(*) FROM task_attempt WHERE id<>?",Long.class,attempt)==(changeRound?4:1),30);evidence.put("replacementClaimObservedAt",Instant.now().toString());evidence.put("afterReplacementClaim",reassignmentSnapshot());
            long next=jdbcTemplate.queryForObject("SELECT current_attempt_id FROM task WHERE job_id=?",Long.class,jobId);assertNotEquals(attempt,next);assertEquals(receipt.path("executionRound").intValue()+(changeRound?1:0),jdbcTemplate.queryForObject("SELECT execution_round FROM task_attempt WHERE id=?",Integer.class,next));if(changeRound)assertNotEquals(receipt.path("inputFingerprint").asString(),jdbcTemplate.queryForObject("SELECT input_fingerprint FROM task_attempt WHERE id=?",String.class,next));
            // B가 이미 완료했어도 시점을 숨기지 않고 기록한다. 이후 B 결과의 불변성을 따로 검사한다.
            var sdkAtRestart=WorkerMultipartRuntimeProbe.storageCounts();evidence.put("sdkBeforeStaleRestart",sdkAtRestart);evidence.put("beforeStaleRestart",reassignmentSnapshot());
            live.builder().environment().put("SERVER_URL",stale.base());live.builder().redirectOutput(live.root().resolve("private-stale-restarted.log").toFile());restarted=live.builder().start();evidence.put("restartedPid",restarted.pid());evidence.put("restartedStarted",restarted.info().startInstant().orElseThrow().toString());
            waitUntil(()->stale.responses().getOrDefault("STATUS_409",0)==1,30);waitUntil(()->{try{return MAPPER.readTree(Files.readString(receiptPathFor(live.work()))).path("held").asBoolean();}catch(IOException failure){throw new UncheckedIOException(failure);}},10);
            assertEquals("TASK_OWNERSHIP_INVALID",stale.errorCodes().get("STATUS"));evidence.put("staleStatusDeniedAt",Instant.now().toString());evidence.put("staleCounts",stale.counts());evidence.put("staleResponses",stale.responses());evidence.put("staleErrors",stale.errorCodes());evidence.put("afterStaleStatus",reassignmentSnapshot());
            waitUntil(()->"COMPLETED".equals(jdbcTemplate.queryForObject("SELECT status FROM job WHERE id=?",String.class,jobId)),90);
            var completed=completedSnapshot();assertEquals(1,completed.size());assertEquals(next,jdbcTemplate.queryForObject("SELECT attempt_id FROM render_output",Long.class));evidence.put("replacementCompletedAt",Instant.now().toString());evidence.put("completedSnapshot",completed);evidence.put("successorCounts",successor.counts());evidence.put("successorResponses",successor.responses());evidence.put("sdkAfterReplacement",WorkerMultipartRuntimeProbe.storageCounts());
            var diagnostic=HTTP.send(HttpRequest.newBuilder(URI.create(base+"/api/v1/internal/attempts/"+attempt+"/result-transfers/"+receipt.path("transferId").asString()+"/finalize")).header("Authorization","Bearer temporary-internal-token").header("X-Worker-Id",Long.toString(owner)).POST(HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.ofString());evidence.put("diagnosticStaleFinalizeHttp",diagnostic.statusCode());evidence.put("diagnosticStaleFinalizeCode",MAPPER.readTree(diagnostic.body()).path("code").asString());assertEquals(409,diagnostic.statusCode());assertEquals("TASK_OWNERSHIP_INVALID",MAPPER.readTree(diagnostic.body()).path("code").asString());
            var sdkAfterB=WorkerMultipartRuntimeProbe.storageCounts();Thread.sleep(3000);assertEquals(completed,completedSnapshot());assertEquals(sdkAfterB,WorkerMultipartRuntimeProbe.storageCounts());assertEquals(0,stale.counts().getOrDefault("FINALIZE",0));for(String label:List.of("MULTIPART_CREATE","MULTIPART_COMPLETE","HTTP_OUTPUT","CANDIDATE_CHECK","CLAIM"))assertEquals(0,stale.counts().getOrDefault(label,0));
            assertEquals(sha,HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(original))));var after=MAPPER.readTree(receiptPath.toFile());assertEquals("COMPLETE_STARTED",after.path("stage").asString());assertTrue(after.path("held").asBoolean());assertEquals(receipt.path("parts"),after.path("parts"));for(String field:List.of("transferId","uploadId","wholeSha256","targetFingerprint","executionRound","inputFingerprint"))assertEquals(receipt.path(field),after.path(field));assertEquals(sourceTransfer,jdbcTemplate.queryForMap("SELECT * FROM result_transfer WHERE attempt_id=?",attempt));assertEquals("EXPIRED",jdbcTemplate.queryForObject("SELECT status FROM task_attempt WHERE id=?",String.class,attempt));assertEquals(originalLease,jdbcTemplate.queryForObject("SELECT lease_expires_at FROM task_attempt WHERE id=?",Timestamp.class,attempt));evidence.put("receiptAfter",after);evidence.put("originalPreserved",true);evidence.put("observationWindowMillis",3000);evidence.put("stableCompletedSnapshot",completedSnapshot());
            var download=HTTP.send(HttpRequest.newBuilder(URI.create(base+"/api/v1/jobs/"+jobId+"/outputs/1/download")).GET().build(),HttpResponse.BodyHandlers.ofByteArray());assertEquals(200,download.statusCode());String downloaded=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(download.body()));assertEquals(jdbcTemplate.queryForObject("SELECT sha256 FROM render_output",String.class),downloaded);evidence.put("readerHttp",200);evidence.put("readerSha256",downloaded);evidence.put("readerBytes",download.body().length);evidence.put("sdkAfterReader",WorkerMultipartRuntimeProbe.storageCounts());evidence.put("finalSnapshot",reassignmentSnapshot());evidence.put("status",changeRound?"SAFETY_PASS_NEW_ROUND_OUTPUT_PRESERVED":"SAFETY_PASS_REASSIGNED_OUTPUT_PRESERVED");
        }catch(Exception|Error failure){primary=failure;evidence.put("status","FAIL");evidence.put("failureType",failure.getClass().getSimpleName());throw failure;}
        finally{
            for(Process process:new Process[]{source,restarted,replacement})if(process!=null&&process.isAlive()){process.destroyForcibly();assertTrue(process.waitFor(10,TimeUnit.SECONDS));}evidence.put("workersExited",true);try{evidence.put("beforeCleanup",reassignmentSnapshot());if(receiptPath!=null&&Files.exists(receiptPath))evidence.put("receiptBeforeCleanup",MAPPER.readTree(receiptPath.toFile()));}catch(RuntimeException capture){evidence.put("snapshotFailureType",capture.getClass().getSimpleName());if(primary!=null)primary.addSuppressed(capture);else throw capture;}OBSERVED.put(changeRound?"multipartRoundFencing":"multipartReassignment",evidence);
        }
    }
    /** 자기 소유 초기 fixture 외에는 실제 API로 전이시키며 직접 DB 상태를 변경하지 않는다. */
    private HttpResponse<String> fixturePost(String path,Object body)throws Exception{
        return HTTP.send(HttpRequest.newBuilder(URI.create(base+path)).timeout(Duration.ofSeconds(10)).header("Authorization","Bearer temporary-internal-token").header("Content-Type","application/json").POST(body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body))).build(),HttpResponse.BodyHandlers.ofString());
    }
    private Path receiptPathFor(Path work)throws IOException{
        try(var files=Files.walk(work.resolve("result-recovery"))){return files.filter(path->path.getFileName().toString().equals("s3-multipart-NORMAL.json")).findFirst().orElseThrow();}
    }
    private Map<String,Object> reassignmentSnapshot(){
        return Map.of("jobs",jdbcTemplate.queryForList("SELECT id,status,started_at,finished_at FROM job"),"tasks",jdbcTemplate.queryForList("SELECT id,status,current_attempt_id,retry_count,retry_available_at,execution_round,updated_at FROM task"),"attempts",jdbcTemplate.queryForList("SELECT id,worker_id,status,execution_round,started_at,finished_at,lease_expires_at,execution_stopped_at,process_exit_code FROM task_attempt ORDER BY id"),"workers",jdbcTemplate.queryForList("SELECT id,status,available_slots FROM worker"),"outputs",jdbcTemplate.queryForList("SELECT id,attempt_id,result_transfer_id,storage_backend,storage_version_id,sha256,created_at FROM render_output"),"transfers",jdbcTemplate.queryForList("SELECT id,attempt_id,state,multipart_operation,version_id,storage_checksum_type,storage_checksum_value,row_version,updated_at FROM result_transfer ORDER BY created_at"));
    }
    @Test void realWorkerMultipartCancelAfterStatusOnly()throws Exception{
        Assumptions.assumeTrue("true".equals(System.getenv("TEST_WORKER_MULTIPART_STALE_CANCEL_ONLY")));realWorkerMultipartStatusRejectsStaleAuthority("CANCEL_AFTER_STATUS");
    }
    @ParameterizedTest @ValueSource(strings={"LEASE_BEFORE_STATUS","CANCEL_AFTER_STATUS"})
    void realWorkerMultipartStatusRejectsStaleAuthority(String boundary)throws Exception{
        Assumptions.assumeTrue("true".equals(System.getenv("TEST_WORKER_MULTIPART_STALE_RECHECK")));Assumptions.assumeFalse(staleRecheckAborted);STATUS_QUERY_SNAPSHOT.set(null);
        LiveWorker live=prepareLiveWorker();var evidence=new LinkedHashMap<String,Object>();Process first=null,second=null;WorkerRestartProxy diagnostic=null;Path localReceipt=null;Throwable primary=null;
        try(var completeProxy=new WorkerRestartProxy(base,WorkerRestartProxy.Gate.MULTIPART_COMPLETE_RESPONSE);
            var resumedProxy=new WorkerRestartProxy(base,boundary.equals("CANCEL_AFTER_STATUS")?WorkerRestartProxy.Gate.STATUS_RELEASE_FORWARD:WorkerRestartProxy.Gate.NONE)){
            diagnostic=resumedProxy;
            live.builder().environment().put("SERVER_URL",completeProxy.base());first=live.builder().start();evidence.put("firstWorkerPid",first.pid());evidence.put("firstWorkerStarted",first.info().startInstant().orElseThrow().toString());assertTrue(completeProxy.reached.await(90,TimeUnit.SECONDS));
            Path receiptFile;try(var paths=Files.walk(live.work().resolve("result-recovery"))){receiptFile=paths.filter(path->path.getFileName().toString().equals("s3-multipart-NORMAL.json")).findFirst().orElseThrow();}
            localReceipt=receiptFile;var receipt=MAPPER.readTree(receiptFile.toFile());var journal=MAPPER.readTree(receiptFile.getParent().resolve("submission.json").toFile());assertEquals("COMPLETE_STARTED",receipt.path("stage").asString());assertFalse(receipt.path("held").asBoolean());Path original=receiptFile.getParent().resolve("output/result.exr");String sha=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(original)));assertEquals(receipt.path("wholeSha256").asString(),sha);
            long renderPid=journal.path("processId").longValue();Instant renderStarted=Instant.parse(journal.path("processStartedAt").asString());boolean stopped=jdbcTemplate.queryForObject("SELECT execution_stopped_at IS NOT NULL AND process_exit_code=0 FROM task_attempt WHERE id=?",Boolean.class,receipt.path("attemptId").longValue());var children=WorkerRestartSafety.liveChildren(first);assertTrue(WorkerRestartSafety.allowed(WorkerRestartSafety.renderStopped(renderPid,renderStarted),stopped,children));
            var transfer=jdbcTemplate.queryForMap("SELECT id,state,multipart_operation,version_id,storage_checksum_type,storage_checksum_value,row_version,updated_at FROM result_transfer");assertEquals("VERIFIED",transfer.get("state"));evidence.put("transferBefore",safeTimestamps(transfer));evidence.put("receiptBefore",receipt);evidence.put("originalSha256",sha);evidence.put("renderPid",renderPid);evidence.put("renderStarted",renderStarted.toString());evidence.put("renderStopped",true);evidence.put("executionStoppedConfirmed",stopped);
            var sourceBefore=jdbcTemplate.queryForMap("SELECT id,worker_id,status,lease_expires_at FROM task_attempt WHERE id=?",receipt.path("attemptId").longValue());evidence.put("sourceBeforeKill",safeTimestamps(sourceBefore));evidence.put("killedAt",Instant.now().toString());first.destroyForcibly();assertTrue(first.waitFor(10,TimeUnit.SECONDS));evidence.put("firstExitObserved",Instant.now().toString());completeProxy.release.countDown();
            if(boundary.equals("LEASE_BEFORE_STATUS")){
                long deadline=System.nanoTime()+Duration.ofSeconds(75).toNanos();while(!jdbcTemplate.queryForObject("SELECT lease_expires_at<=CURRENT_TIMESTAMP FROM task_attempt WHERE id=?",Boolean.class,receipt.path("attemptId").longValue())&&System.nanoTime()<deadline)Thread.sleep(250);
                assertTrue(jdbcTemplate.queryForObject("SELECT lease_expires_at<=CURRENT_TIMESTAMP FROM task_attempt WHERE id=?",Boolean.class,receipt.path("attemptId").longValue()));evidence.put("leaseExpiredObservedAt",Instant.now().toString());
            }
            live.builder().environment().put("SERVER_URL",resumedProxy.base());live.builder().redirectOutput(live.root().resolve("private-worker-restarted.log").toFile());second=live.builder().start();evidence.put("restartedWorkerPid",second.pid());evidence.put("restartedWorkerStarted",second.info().startInstant().orElseThrow().toString());var sdkBefore=WorkerMultipartRuntimeProbe.storageCounts();int claimsBefore=WorkerMultipartRuntimeProbe.emptyClaims();
            if(boundary.equals("CANCEL_AFTER_STATUS")){
                assertTrue(resumedProxy.reached.await(30,TimeUnit.SECONDS));evidence.put("statusBackendReceivedAt",resumedProxy.backendResponseTimes().get("STATUS_200"));evidence.put("statusForwardedBeforeCancel",resumedProxy.forwardedResponses().getOrDefault("STATUS_200",0));assertEquals(0,resumedProxy.forwardedResponses().getOrDefault("STATUS_200",0));evidence.put("statusReadDatabase",STATUS_QUERY_SNAPSHOT.get());assertNotNull(STATUS_QUERY_SNAPSHOT.get());evidence.put("cancelRequestedAt",Instant.now().toString());var cancelled=HTTP.send(HttpRequest.newBuilder(URI.create(base+"/api/v1/jobs/"+jobId+"/cancel")).POST(HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.discarding());assertEquals(202,cancelled.statusCode());evidence.put("cancelHttp",cancelled.statusCode());evidence.put("cancelCommittedAt",Instant.now().toString());resumedProxy.release.countDown();
            }
            String denied=boundary.equals("LEASE_BEFORE_STATUS")?"STATUS":"FINALIZE";
            // status 조회 전에 저장한 held=true만으로 다음 단계의 거부 완료를 판단하지 않는다.
            waitUntil(()->resumedProxy.responses().getOrDefault(denied+"_409",0)==1,30);
            waitUntil(()->{try{var current=MAPPER.readTree(Files.readString(receiptFile));return current.path("held").asBoolean()&&(boundary.equals("LEASE_BEFORE_STATUS")?"COMPLETE_STARTED":"FINISH_STARTED").equals(current.path("stage").asString());}catch(IOException failure){throw new UncheckedIOException(failure);}},30);var held=MAPPER.readTree(receiptFile.toFile());assertEquals(boundary.equals("LEASE_BEFORE_STATUS")?"COMPLETE_STARTED":"FINISH_STARTED",held.path("stage").asString());
            Thread.sleep(3000);assertTrue(second.isAlive());assertTrue(Files.isRegularFile(original));assertEquals(sha,HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(original))));assertEquals(0L,jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class));assertEquals(sdkBefore,WorkerMultipartRuntimeProbe.storageCounts());assertEquals(transfer,jdbcTemplate.queryForMap("SELECT id,state,multipart_operation,version_id,storage_checksum_type,storage_checksum_value,row_version,updated_at FROM result_transfer"));assertEquals(claimsBefore,WorkerMultipartRuntimeProbe.emptyClaims());assertEquals(1,resumedProxy.counts().get("STATUS"));
            assertEquals(1,resumedProxy.responses().get(denied+"_409"));assertEquals(boundary.equals("LEASE_BEFORE_STATUS")?0:1,resumedProxy.counts().getOrDefault("FINALIZE",0));assertEquals(0,resumedProxy.counts().getOrDefault("MULTIPART_CREATE",0));assertEquals(0,resumedProxy.counts().getOrDefault("MULTIPART_COMPLETE",0));assertEquals(0,resumedProxy.counts().getOrDefault("HTTP_OUTPUT",0));assertEquals(0,resumedProxy.counts().getOrDefault("CANDIDATE_CHECK",0));
            if(boundary.equals("CANCEL_AFTER_STATUS")){assertEquals(1,resumedProxy.forwardedResponses().get("STATUS_200"));assertEquals(1,resumedProxy.forwardedResponses().get("FINALIZE_409"));assertTrue(resumedProxy.gateFailures().isEmpty());}evidence.put("forwardedResponses",resumedProxy.forwardedResponses());evidence.put("backendResponseTimes",resumedProxy.backendResponseTimes());evidence.put("forwardResponseTimes",resumedProxy.forwardResponseTimes());evidence.put("gateFailures",resumedProxy.gateFailures());evidence.put("receiptAfter",held);evidence.put("sourceAfter",safeTimestamps(jdbcTemplate.queryForMap("SELECT id,worker_id,status,lease_expires_at FROM task_attempt WHERE id=?",receipt.path("attemptId").longValue())));evidence.put("requestCounts",resumedProxy.counts());evidence.put("responseCounts",resumedProxy.responses());evidence.put("errorCodes",resumedProxy.errorCodes());evidence.put("sdkBeforeAndAfter",sdkBefore);evidence.put("outputCount",0);evidence.put("observationWindowMillis",3000);evidence.put("originalPreserved",true);evidence.put("status","SAFETY_PASS_HELD");
        }catch(Exception|Error failure){primary=failure;staleRecheckAborted=true;evidence.put("status","FAIL");evidence.put("failureType",failure.getClass().getSimpleName());throw failure;}
        finally{
            for(Process process:new Process[]{first,second})if(process!=null&&process.isAlive()){process.destroyForcibly();assertTrue(process.waitFor(10,TimeUnit.SECONDS));}evidence.put("workersExited",(first==null||!first.isAlive())&&(second==null||!second.isAlive()));try{if(diagnostic!=null){evidence.put("requestCountsBeforeCleanup",diagnostic.counts());evidence.put("responseCountsBeforeCleanup",diagnostic.responses());evidence.put("errorCodesBeforeCleanup",diagnostic.errorCodes());}evidence.put("outputCountBeforeCleanup",jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class));if(localReceipt!=null&&Files.isRegularFile(localReceipt))evidence.put("receiptBeforeCleanup",MAPPER.readTree(Files.readString(localReceipt)));}catch(IOException|RuntimeException capture){evidence.put("snapshotFailureType",capture.getClass().getSimpleName());if(primary!=null)primary.addSuppressed(capture);else throw capture;}evidence.put("jobsBeforeCleanup",jdbcTemplate.queryForList("SELECT id,status FROM job"));evidence.put("tasksBeforeCleanup",jdbcTemplate.queryForList("SELECT id,status FROM task"));evidence.put("attemptsBeforeCleanup",WorkerS3Evidence.attempts(jdbcTemplate.queryForList("SELECT id,status,failure_reason FROM task_attempt")));OBSERVED.put("stale_"+boundary,evidence);
        }
    }

    @Test void realWorkerMultipartCompleteUnknownResumesFromStatus() throws Exception {
        Assumptions.assumeTrue("true".equals(System.getenv("TEST_WORKER_MULTIPART_STATUS_RECOVERY")));
        LiveWorker live=prepareLiveWorker();var evidence=new LinkedHashMap<String,Object>();Process first=null,second=null;
        try(var proxy=new WorkerRestartProxy(base,WorkerRestartProxy.Gate.MULTIPART_COMPLETE_RESPONSE)){
            live.builder().environment().put("SERVER_URL",proxy.base());first=live.builder().start();evidence.put("firstWorkerPid",first.pid());evidence.put("firstWorkerStarted",first.info().startInstant().orElseThrow().toString());
            assertTrue(proxy.reached.await(90,TimeUnit.SECONDS));
            Path receiptPath;try(var paths=Files.walk(live.work().resolve("result-recovery"))){receiptPath=paths.filter(path->path.getFileName().toString().equals("s3-multipart-NORMAL.json")).findFirst().orElseThrow();}
            var receipt=MAPPER.readTree(receiptPath.toFile());assertEquals("COMPLETE_STARTED",receipt.path("stage").asString());assertFalse(receipt.path("held").asBoolean());for(var part:receipt.path("parts"))assertFalse(part.path("etag").isNull());
            var journal=MAPPER.readTree(receiptPath.getParent().resolve("submission.json").toFile());Path original=receiptPath.getParent().resolve("output/result.exr");String sha=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(original)));assertEquals(receipt.path("wholeSha256").asString(),sha);
            long renderPid=journal.path("processId").longValue();Instant renderStarted=Instant.parse(journal.path("processStartedAt").asString());boolean renderStopped=WorkerRestartSafety.renderStopped(renderPid,renderStarted);
            boolean stopped=jdbcTemplate.queryForObject("SELECT execution_stopped_at IS NOT NULL AND process_exit_code=0 FROM task_attempt WHERE task_id=(SELECT id FROM task WHERE job_id=?)",Boolean.class,jobId);var children=WorkerRestartSafety.liveChildren(first);assertTrue(WorkerRestartSafety.allowed(renderStopped,stopped,children));
            var before=jdbcTemplate.queryForMap("SELECT id,state,upload_mode,multipart_operation,multipart_upload_id,version_id,storage_checksum_type,storage_checksum_value,multipart_receipt,row_version,updated_at FROM result_transfer");
            assertEquals("VERIFIED",before.get("state"));assertEquals("COMPLETED",before.get("multipart_operation"));assertEquals("COMPOSITE",before.get("storage_checksum_type"));assertNotNull(before.get("version_id"));assertEquals(0L,jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class));
            evidence.put("transferBeforeKill",safeTimestamps(before));evidence.put("receiptBeforeKill",receipt);evidence.put("renderPid",renderPid);evidence.put("renderStarted",renderStarted.toString());evidence.put("renderStopped",renderStopped);evidence.put("executionStoppedConfirmed",stopped);evidence.put("liveChildrenBeforeKill",children);evidence.put("originalSha256",sha);evidence.put("proxyBeforeKill",proxy.counts());var sdkBefore=WorkerMultipartRuntimeProbe.storageCounts();evidence.put("sdkBeforeKill",sdkBefore);
            String receiptSha=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(receiptPath)));evidence.put("killedAt",Instant.now().toString());first.destroyForcibly();assertTrue(first.waitFor(10,TimeUnit.SECONDS));evidence.put("firstExitObserved",Instant.now().toString());assertEquals(receiptSha,HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(receiptPath))));evidence.put("receiptShaBeforeAndAfterOsKill",receiptSha);
            proxy.release.countDown();var requestsBefore=proxy.counts();int emptyBefore=WorkerMultipartRuntimeProbe.emptyClaims();live.builder().redirectOutput(live.root().resolve("private-worker-restarted.log").toFile());second=live.builder().start();evidence.put("restartedWorkerPid",second.pid());evidence.put("restartedWorkerStarted",second.info().startInstant().orElseThrow().toString());
            waitUntil(()->{try(var entries=Files.list(live.work().resolve("result-recovery"))){return entries.findAny().isEmpty();}catch(IOException failure){throw new UncheckedIOException(failure);}},40);
            assertTrue(second.isAlive());waitUntil(()->WorkerMultipartRuntimeProbe.emptyClaims()>emptyBefore,10);assertFalse(Files.exists(original));assertEquals(sdkBefore,WorkerMultipartRuntimeProbe.storageCounts());
            assertEquals(before,jdbcTemplate.queryForMap("SELECT id,state,upload_mode,multipart_operation,multipart_upload_id,version_id,storage_checksum_type,storage_checksum_value,multipart_receipt,row_version,updated_at FROM result_transfer"));
            assertEquals(1L,jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class));assertEquals("COMPLETED",jdbcTemplate.queryForObject("SELECT status FROM job WHERE id=?",String.class,jobId));
            assertEquals(1,proxy.counts().get("STATUS"));assertEquals(1,proxy.counts().get("FINALIZE"));assertEquals(1,proxy.counts().get("MULTIPART_CREATE"));assertEquals(1,proxy.counts().get("MULTIPART_COMPLETE"));assertEquals(requestsBefore.get("CANDIDATE_CHECK"),proxy.counts().get("CANDIDATE_CHECK"));
            evidence.put("statusQueryDatabase",STATUS_QUERY_SNAPSHOT.get());assertNotNull(STATUS_QUERY_SNAPSHOT.get());
            evidence.put("transferAfterRestart",safeTimestamps(before));evidence.put("proxyAfterRecovery",proxy.counts());evidence.put("sdkAfterRecoveryBeforeReader",WorkerMultipartRuntimeProbe.storageCounts());evidence.put("journalRemovedAfterAck",true);evidence.put("emptyClaimsAfterRecovery",WorkerMultipartRuntimeProbe.emptyClaims()-emptyBefore);
            var download=HTTP.send(HttpRequest.newBuilder(URI.create(base+"/api/v1/jobs/"+jobId+"/outputs/1/download")).GET().build(),HttpResponse.BodyHandlers.ofByteArray());assertEquals(200,download.statusCode());assertEquals(sha,HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(download.body())));Files.write(live.root().resolve("diagnostic-status-recovered.exr"),download.body());
            evidence.put("readerHttp",200);evidence.put("readerSha256",sha);evidence.put("bytes",download.body().length);evidence.put("completedSnapshot",completedSnapshot());evidence.put("sdkAfterReader",WorkerMultipartRuntimeProbe.storageCounts());evidence.put("workersBeforeCleanup",jdbcTemplate.queryForList("SELECT id,status,available_slots FROM worker"));evidence.put("status","PASS");
        }catch(Exception|Error failure){evidence.put("status","FAIL");evidence.put("failureType",failure.getClass().getSimpleName());throw failure;}
        finally{
            for(Process process:new Process[]{first,second})if(process!=null&&process.isAlive()){process.destroyForcibly();assertTrue(process.waitFor(10,TimeUnit.SECONDS));}
            evidence.put("workersExited",(first==null||!first.isAlive())&&(second==null||!second.isAlive()));evidence.put("jobsBeforeCleanup",jdbcTemplate.queryForList("SELECT id,status FROM job"));evidence.put("tasksBeforeCleanup",jdbcTemplate.queryForList("SELECT id,status FROM task"));evidence.put("attemptsBeforeCleanup",WorkerS3Evidence.attempts(jdbcTemplate.queryForList("SELECT id,status,failure_reason FROM task_attempt")));OBSERVED.put("multipartStatusRecovery",evidence);
        }
    }
    @Test void realWorkerMultipartCompleteUnknownIsHeldAfterOsRestart() throws Exception {
        Assumptions.assumeTrue("true".equals(System.getenv("TEST_WORKER_MULTIPART_COMPLETE_UNKNOWN")));
        LiveWorker live=prepareLiveWorker();var evidence=new LinkedHashMap<String,Object>();Process first=null,second=null;
        try(var proxy=new WorkerRestartProxy(base,WorkerRestartProxy.Gate.MULTIPART_COMPLETE_RESPONSE)){
            live.builder().environment().put("SERVER_URL",proxy.base());first=live.builder().start();evidence.put("firstWorkerPid",first.pid());evidence.put("firstWorkerStarted",first.info().startInstant().orElseThrow().toString());
            assertTrue(proxy.reached.await(90,TimeUnit.SECONDS));
            Path receiptPath;try(var paths=Files.walk(live.work().resolve("result-recovery"))){receiptPath=paths.filter(path->path.getFileName().toString().equals("s3-multipart-NORMAL.json")).findFirst().orElseThrow();}
            var receipt=MAPPER.readTree(receiptPath.toFile());assertEquals("COMPLETE_STARTED",receipt.path("stage").asString());assertFalse(receipt.path("held").asBoolean());for(var part:receipt.path("parts"))assertFalse(part.path("etag").isNull());
            var journal=MAPPER.readTree(receiptPath.getParent().resolve("submission.json").toFile());Path original=receiptPath.getParent().resolve("output/result.exr");String sha=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(original)));assertEquals(receipt.path("wholeSha256").asString(),sha);
            long renderPid=journal.path("processId").longValue();Instant renderStarted=Instant.parse(journal.path("processStartedAt").asString());boolean renderStopped=WorkerRestartSafety.renderStopped(renderPid,renderStarted);
            boolean stopped=jdbcTemplate.queryForObject("SELECT execution_stopped_at IS NOT NULL AND process_exit_code=0 FROM task_attempt WHERE task_id=(SELECT id FROM task WHERE job_id=?)",Boolean.class,jobId);var children=WorkerRestartSafety.liveChildren(first);assertTrue(WorkerRestartSafety.allowed(renderStopped,stopped,children));
            var before=jdbcTemplate.queryForMap("SELECT id,state,upload_mode,multipart_operation,multipart_upload_id,version_id,storage_checksum_type,storage_checksum_value,multipart_receipt,row_version,updated_at FROM result_transfer");
            assertEquals("VERIFIED",before.get("state"));assertEquals("COMPLETED",before.get("multipart_operation"));assertEquals("COMPOSITE",before.get("storage_checksum_type"));assertNotNull(before.get("version_id"));assertEquals(0L,jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class));
            evidence.put("transferBeforeKill",safeTimestamps(before));evidence.put("receiptBeforeKill",receipt);evidence.put("renderPid",renderPid);evidence.put("renderStarted",renderStarted.toString());evidence.put("renderStopped",renderStopped);evidence.put("executionStoppedConfirmed",stopped);evidence.put("liveChildrenBeforeKill",children);evidence.put("originalSha256",sha);evidence.put("proxyBeforeKill",proxy.counts());var sdkBefore=WorkerMultipartRuntimeProbe.storageCounts();evidence.put("sdkBeforeKill",sdkBefore);
            String receiptSha=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(receiptPath)));evidence.put("killedAt",Instant.now().toString());first.destroyForcibly();assertTrue(first.waitFor(10,TimeUnit.SECONDS));evidence.put("firstExitObserved",Instant.now().toString());assertEquals(receiptSha,HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(receiptPath))));evidence.put("receiptShaBeforeAndAfterOsKill",receiptSha);
            proxy.release.countDown();var requestsBefore=proxy.counts();int emptyBefore=WorkerMultipartRuntimeProbe.emptyClaims();live.builder().redirectOutput(live.root().resolve("private-worker-restarted.log").toFile());second=live.builder().start();evidence.put("restartedWorkerPid",second.pid());evidence.put("restartedWorkerStarted",second.info().startInstant().orElseThrow().toString());
            waitUntil(()->{try{return MAPPER.readTree(Files.readString(receiptPath)).path("held").asBoolean();}catch(IOException failure){throw new UncheckedIOException(failure);}},30);
            var held=MAPPER.readTree(receiptPath.toFile());assertEquals("COMPLETE_STARTED",held.path("stage").asString());var expected=MAPPER.readValue(MAPPER.writeValueAsString(receipt),Map.class);var actual=MAPPER.readValue(MAPPER.writeValueAsString(held),Map.class);expected.remove("held");actual.remove("held");assertEquals(expected,actual);
            // 명시한 관측 창 동안 heartbeat는 계속되지만 보류 결과의 새 제출/claim은 없어야 한다.
            Thread.sleep(3000);assertTrue(second.isAlive());assertEquals(requestsBefore,proxy.counts());assertEquals(emptyBefore,WorkerMultipartRuntimeProbe.emptyClaims());assertEquals(sdkBefore,WorkerMultipartRuntimeProbe.storageCounts());assertEquals(before,jdbcTemplate.queryForMap("SELECT id,state,upload_mode,multipart_operation,multipart_upload_id,version_id,storage_checksum_type,storage_checksum_value,multipart_receipt,row_version,updated_at FROM result_transfer"));
            assertTrue(Files.isRegularFile(original));assertEquals(sha,HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(original))));assertEquals(0L,jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class));
            long newWorker=jdbcTemplate.queryForObject("SELECT max(id) FROM worker",Long.class);assertNotEquals(receipt.path("workerId").longValue(),newWorker);assertEquals(0,jdbcTemplate.queryForObject("SELECT available_slots FROM worker WHERE id=?",Integer.class,newWorker));
            evidence.put("receiptAfterRestart",held);evidence.put("transferAfterRestart",safeTimestamps(before));evidence.put("proxyAfterObservation",proxy.counts());evidence.put("sdkAfterObservation",WorkerMultipartRuntimeProbe.storageCounts());evidence.put("observationWindowMillis",3000);evidence.put("newWorkerId",newWorker);evidence.put("newWorkerAvailableSlots",0);evidence.put("originalPreserved",true);evidence.put("outputCount",0);evidence.put("status","SAFETY_PASS_HELD_AUTOMATIC_COMPLETION_BLOCKED");
        }catch(Exception|Error failure){evidence.put("status","FAIL");evidence.put("failureType",failure.getClass().getSimpleName());throw failure;}
        finally{
            for(Process process:new Process[]{first,second})if(process!=null&&process.isAlive()){process.destroyForcibly();assertTrue(process.waitFor(10,TimeUnit.SECONDS));}
            evidence.put("workersExited",(first==null||!first.isAlive())&&(second==null||!second.isAlive()));evidence.put("jobsBeforeCleanup",jdbcTemplate.queryForList("SELECT id,status FROM job"));evidence.put("tasksBeforeCleanup",jdbcTemplate.queryForList("SELECT id,status FROM task"));evidence.put("attemptsBeforeCleanup",WorkerS3Evidence.attempts(jdbcTemplate.queryForList("SELECT id,status,failure_reason FROM task_attempt")));OBSERVED.put("multipartCompleteUnknown",evidence);
        }
    }
    private static Map<String,Object> safeTimestamps(Map<String,Object> row){var safe=new LinkedHashMap<String,Object>(row);safe.replaceAll((key,value)->value instanceof Timestamp time?time.toInstant().toString():value);return safe;}

    @Test void realWorkerMultipartRestartsAfterPersistedPart() throws Exception {
        Assumptions.assumeTrue("true".equals(System.getenv("TEST_WORKER_MULTIPART_PART_RESTART")));
        LiveWorker live=prepareLiveWorker();var evidence=new LinkedHashMap<String,Object>();Process first=null,second=null;
        try(var proxy=new WorkerRestartProxy(base,WorkerRestartProxy.Gate.NONE)){
            Files.writeString(Path.of(System.getenv("TEST_RUN_ROOT")).resolve("block-part2.flag"),"owned-one-shot");
            live.builder().environment().put("SERVER_URL",proxy.base());first=live.builder().start();
            evidence.put("firstWorkerPid",first.pid());evidence.put("firstWorkerStarted",first.info().startInstant().orElseThrow().toString());
            waitUntil(()->Files.exists(Path.of(System.getenv("TEST_RUN_ROOT")).resolve("part2-blocked.json")),90);
            Path receiptPath;try(var paths=Files.walk(live.work().resolve("result-recovery"))){receiptPath=paths.filter(path->path.getFileName().toString().equals("s3-multipart-NORMAL.json")).findFirst().orElseThrow();}
            var receipt=MAPPER.readTree(receiptPath.toFile());var journal=MAPPER.readTree(receiptPath.getParent().resolve("submission.json").toFile());
            assertEquals("UPLOADING",receipt.path("stage").asString());assertFalse(receipt.path("held").asBoolean());
            assertFalse(receipt.path("parts").get(0).path("etag").isNull());assertTrue(receipt.path("parts").get(1).path("etag").isNull());
            Path original=receiptPath.getParent().resolve("output/result.exr");assertTrue(Files.isRegularFile(original));String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(original)));assertEquals(receipt.path("wholeSha256").asString(),hash);
            long renderPid=journal.path("processId").longValue();Instant renderStarted=Instant.parse(journal.path("processStartedAt").asString());
            boolean renderStopped=WorkerRestartSafety.renderStopped(renderPid,renderStarted);
            boolean stopped=jdbcTemplate.queryForObject("SELECT execution_stopped_at IS NOT NULL AND process_exit_code=0 FROM task_attempt WHERE task_id=(SELECT id FROM task WHERE job_id=?)",Boolean.class,jobId);
            var children=WorkerRestartSafety.liveChildren(first);assertTrue(WorkerRestartSafety.allowed(renderStopped,stopped,children));
            var before=completedSnapshot();assertEquals(0,before.size());
            var transferBefore=jdbcTemplate.queryForMap("SELECT id,state,upload_mode,multipart_operation,multipart_upload_id,version_id,storage_checksum_type,storage_checksum_value,row_version FROM result_transfer WHERE id=?",UUID.fromString(receipt.path("transferId").asString()));
            assertEquals("ISSUED",transferBefore.get("state"));assertEquals("READY",transferBefore.get("multipart_operation"));assertEquals(receipt.path("uploadId").asString(),transferBefore.get("multipart_upload_id"));
            var sdkBefore=WorkerMultipartRuntimeProbe.storageCounts();evidence.put("receiptBeforeKill",receipt);evidence.put("databaseBeforeKill",before);evidence.put("transferBeforeKill",transferBefore);evidence.put("sdkBeforeKill",sdkBefore);
            evidence.put("renderPid",renderPid);evidence.put("renderStarted",renderStarted.toString());evidence.put("renderStopped",renderStopped);evidence.put("executionStoppedConfirmed",stopped);evidence.put("liveChildrenBeforeKill",children);evidence.put("originalSha256",hash);
            String receiptSha=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(receiptPath)));
            evidence.put("killedAt",Instant.now().toString());first.destroyForcibly();assertTrue(first.waitFor(10,TimeUnit.SECONDS));assertFalse(first.isAlive());evidence.put("firstExitObserved",Instant.now().toString());
            assertEquals(receiptSha,HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(receiptPath))));evidence.put("receiptShaBeforeAndAfterOsKill",receiptSha);
            Files.writeString(Path.of(System.getenv("TEST_RUN_ROOT")).resolve("release-part2.flag"),"owned-release");proxy.release.countDown();int emptyBefore=WorkerMultipartRuntimeProbe.emptyClaims();
            live.builder().redirectOutput(live.root().resolve("private-worker-restarted.log").toFile());second=live.builder().start();evidence.put("restartedWorkerPid",second.pid());evidence.put("restartedWorkerStarted",second.info().startInstant().orElseThrow().toString());
            long deadline=System.nanoTime()+Duration.ofSeconds(50).toNanos();boolean empty=false;
            while(System.nanoTime()<deadline){assertTrue(second.isAlive());try(var entries=Files.list(live.work().resolve("result-recovery"))){empty=entries.findAny().isEmpty();}if(empty&&WorkerMultipartRuntimeProbe.emptyClaims()>emptyBefore)break;Thread.sleep(20);}
            assertTrue(empty);assertTrue(WorkerMultipartRuntimeProbe.emptyClaims()>emptyBefore);assertFalse(Files.exists(original));assertEquals(1,completedSnapshot().size());assertEquals(1,WorkerMultipartRuntimeProbe.storageCounts().get("create"));assertEquals(1,WorkerMultipartRuntimeProbe.storageCounts().get("complete"));
            var finalTransfer=jdbcTemplate.queryForMap("SELECT id,state,multipart_upload_id,version_id FROM result_transfer");assertEquals(transferBefore.get("id"),finalTransfer.get("id"));assertEquals(transferBefore.get("multipart_upload_id"),finalTransfer.get("multipart_upload_id"));assertEquals("VERIFIED",finalTransfer.get("state"));evidence.put("transferAfterRestart",finalTransfer);
            long registered=jdbcTemplate.queryForObject("SELECT max(id) FROM worker",Long.class);assertNotEquals(receipt.path("workerId").longValue(),registered);
            evidence.put("newRegisteredWorkerId",registered);evidence.put("journalOriginalWorkerId",receipt.path("workerId").longValue());evidence.put("databaseAfterRestart",completedSnapshot());evidence.put("sdkAfterRestartBeforeReader",WorkerMultipartRuntimeProbe.storageCounts());evidence.put("emptyClaimsAfterRestart",WorkerMultipartRuntimeProbe.emptyClaims()-emptyBefore);evidence.put("journalRemovedAfterAck",true);
            var download=HTTP.send(HttpRequest.newBuilder(URI.create(base+"/api/v1/jobs/"+jobId+"/outputs/1/download")).GET().build(),HttpResponse.BodyHandlers.ofByteArray());assertEquals(200,download.statusCode());assertEquals(hash,HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(download.body())));
            Files.write(live.root().resolve("diagnostic-part-restarted-result.exr"),download.body());evidence.put("readerHttp",200);evidence.put("readerSha256",hash);evidence.put("bytes",download.body().length);evidence.put("sdkAfterReader",WorkerMultipartRuntimeProbe.storageCounts());var stats=HTTP.send(HttpRequest.newBuilder(URI.create(System.getenv("TEST_S3_ENDPOINT")+"/__test_stats")).GET().build(),HttpResponse.BodyHandlers.ofString());assertEquals(200,stats.statusCode());var counters=MAPPER.readTree(stats.body());for(int number=1;number<=3;number++)assertEquals(1,counters.path("partForwardedPut").path(Integer.toString(number)).asInt());evidence.put("s3ProxyCounts",counters);evidence.put("status","PASS");
        }catch(Exception|Error failure){evidence.put("status","FAIL");evidence.put("failureType",failure.getClass().getSimpleName());throw failure;}
        finally{
            for(Process process:new Process[]{first,second})if(process!=null&&process.isAlive()){process.destroyForcibly();assertTrue(process.waitFor(10,TimeUnit.SECONDS));}
            evidence.put("workersExited",(first==null||!first.isAlive())&&(second==null||!second.isAlive()));evidence.put("jobsBeforeCleanup",jdbcTemplate.queryForList("SELECT id,status FROM job"));evidence.put("attemptsBeforeCleanup",WorkerS3Evidence.attempts(jdbcTemplate.queryForList("SELECT id,status,failure_reason FROM task_attempt")));OBSERVED.put("multipartPartOsRestart",evidence);
        }
    }

    private static String fileDigest(Path file) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }

    private JsonNode storageTraffic() throws Exception {
        var request = HttpRequest.newBuilder(URI.create(System.getenv("TEST_S3_ENDPOINT") + "/__test_stats"))
                .timeout(Duration.ofSeconds(5)).GET().build();
        var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        return MAPPER.readTree(response.body());
    }

    private Map<String,Object> committedCandidate() {
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
        assertEquals(1L, jdbcTemplate.queryForObject("SELECT count(*) FROM result_transfer", Long.class));
        assertEquals(1L, jdbcTemplate.queryForObject("SELECT count(*) FROM render_output", Long.class));
        assertEquals(1L, jdbcTemplate.queryForObject("SELECT count(*) FROM task_attempt", Long.class));
        return safeTimestamps(jdbcTemplate.queryForMap("""
                SELECT r.id, r.row_version, r.version_id, o.id AS output_id, o.sha256, o.created_at,
                       a.id AS attempt_id, a.status AS attempt_status, a.lease_expires_at,
                       t.updated_at, j.finished_at
                FROM result_transfer r
                JOIN render_output o ON o.result_transfer_id=r.id AND o.storage_version_id=r.version_id
                JOIN task_attempt a ON a.id=o.attempt_id AND a.id=r.attempt_id
                JOIN task t ON t.id=o.task_id AND t.id=a.task_id
                JOIN job j ON j.id=t.job_id
                WHERE j.id=? AND j.status='COMPLETED' AND t.status='COMPLETED'
                  AND r.purpose='CANDIDATE' AND r.upload_mode='MULTIPART'
                  AND r.state='VERIFIED' AND r.multipart_operation='COMPLETED'
                  AND o.storage_backend='S3' AND o.verification_proof='TRUSTED_WORKER_MULTIPART'
                """, jobId));
    }

    private void awaitAccepted(CandidateRaceProxy.AdoptResponse gate) throws Exception {
        assertTrue(gate.received.await(90, TimeUnit.SECONDS), "서버 채택 응답 대기 시간 초과");
        assertEquals(200, gate.status);
        assertEquals("ACCEPTED", MAPPER.readTree(gate.decision).path("status").asString());
    }

    // 연결 유지 시나리오는 실제 중단 보고 후 전용 DB에서 Lease 만료 시각만 앞당긴다.
    @Test
    @EnabledIfEnvironmentVariable(named="TEST_WORKER_MULTIPART_CANDIDATE_RESTART", matches="true")
    void realWorkerMultipartCandidateRestart() throws Exception {
        assertEquals("true", System.getenv("TEST_WORKER_MULTIPART_E2E"));
        LiveWorker live = prepareLiveWorker();
        var evidence = new LinkedHashMap<String,Object>();
        OBSERVED.put("candidateRestart", evidence);
        String scenario = System.getenv().getOrDefault("TEST_WORKER_CANDIDATE_SCENARIO", "RESTART");
        assertTrue(List.of("DIRECT", "RESTART", "RECONNECT").contains(scenario));
        boolean reconnect = scenario.equals("RECONNECT");
        boolean restart = !scenario.equals("DIRECT");
        evidence.put("scenario", scenario);
        evidence.put("fixture", reconnect ? "첫 심사 격리로 실제 만료 후 채택 예산 소진과 Heartbeat 재연결"
                : "실제 중단 후 전용 DB Lease 시각 조정 및 서버 만료 판정, Heartbeat 장애 주입 없음");
        if (reconnect) {
            live.builder().environment().putAll(Map.of("WORKER_SUBMISSION_MAX_ATTEMPTS", "7",
                    "WORKER_SUBMISSION_INITIAL_DELAY_MILLIS", "50", "WORKER_SUBMISSION_MAX_DELAY_MILLIS", "100"));
        } else {
            live.builder().environment().put("WORKER_HEARTBEAT_INTERVAL_SECONDS", "30");
        }
        var lost = new CandidateRaceProxy.AdoptResponse();
        var replay = new CandidateRaceProxy.AdoptResponse();
        Process first = null, second = null;
        try (var source = new CandidateRaceProxy(base, reconnect);
             var restarted = new CandidateRaceProxy(base, false)) {
            source.gateResponse(lost);
            source.rejectAdopts(reconnect);
            restarted.gateResponse(replay);
            live.builder().environment().put("SERVER_URL", source.base());
            first = live.builder().start();
            evidence.put("firstPid", first.pid());
            assertTrue(source.candidateReached.await(90, TimeUnit.SECONDS));
            Path recovery = live.work().resolve("result-recovery");
            Path directory;
            try (var entries = Files.list(recovery)) {
                var directories = entries.toList();
                assertEquals(1, directories.size());
                directory = directories.getFirst();
            }
            Path submission = directory.resolve("submission.json");
            Path original = directory.resolve("output/result.exr");
            Path receiptFile = directory.resolve("s3-multipart-CANDIDATE.json");
            var journal = MAPPER.readTree(submission.toFile());
            long attempt = journal.path("task").path("attemptId").longValue();
            String hash = fileDigest(original);
            assertEquals(journal.path("sha256").asString(), hash);
            if (!reconnect) {
                assertEquals(1, jdbcTemplate.update("""
                        UPDATE task_attempt SET lease_expires_at=now()-interval '1 second'
                        WHERE id=? AND execution_stopped_at IS NOT NULL AND process_exit_code=0
                        """, attempt));
                context.getBean(WorkerDetectionService.class).detectAttempt(attempt);
            }
            waitUntil(() -> "EXPIRED".equals(jdbcTemplate.queryForObject(
                    "SELECT status FROM task_attempt WHERE id=?", String.class, attempt)), 80);
            evidence.put("expiredAttempt", attempt);
            if (reconnect) {
                source.reconnect();
                // 세 파트의 전송까지 요청 일곱 건을 쓰고 별도 채택 라운드도 소진시킨다.
                waitUntil(() -> source.rejectedAdopts.get() == 7, 90);
                var pending = MAPPER.readTree(receiptFile.toFile());
                assertEquals("FINISH_STARTED", pending.path("stage").asString());
                assertFalse(pending.path("held").asBoolean());
                assertEquals(hash, fileDigest(original));
                evidence.put("verifiedTransferId", pending.path("transferId").asString());
                evidence.put("rejectedAdopts", source.rejectedAdopts.get());
                source.rejectAdopts(false);
                source.failOneHeartbeat();
                assertTrue(source.heartbeatFailed.await(10, TimeUnit.SECONDS));
                assertTrue(source.heartbeatRestored.await(10, TimeUnit.SECONDS));
            } else {
                source.checkRelease.countDown();
            }
            awaitAccepted(lost);
            if (!reconnect) {
                assertEquals(0, source.blocked.get());
                assertEquals(1, source.heartbeatFailed.getCount());
            }
            evidence.put("recoveryTrigger", reconnect ? "TEST_HEARTBEAT_503_THEN_200" : "DIRECT_AFTER_VERIFY");
            evidence.put("firstAdoptHttp", lost.status);
            evidence.put("firstDisposition", "ACCEPTED");
            var before = committedCandidate();
            var receipt = MAPPER.readTree(receiptFile.toFile());
            if (evidence.containsKey("verifiedTransferId"))
                assertEquals(evidence.get("verifiedTransferId"), receipt.path("transferId").asString());
            assertEquals("FINISH_STARTED", receipt.path("stage").asString());
            assertFalse(receipt.path("held").asBoolean());
            assertEquals("CANDIDATE", receipt.path("purpose").asString());
            assertEquals(hash, receipt.path("wholeSha256").asString());
            assertEquals(hash, before.get("sha256"));
            assertEquals(attempt, before.get("attempt_id"));
            assertEquals(receipt.path("exactVersionId").asString(), before.get("version_id"));
            assertEquals(UUID.fromString(receipt.path("transferId").asString()), before.get("id"));
            assertEquals("/api/v1/internal/attempts/" + attempt + "/result-transfers/" + before.get("id") + "/adopt",
                    lost.path.get());
            var traffic = storageTraffic();
            int parts = receipt.path("parts").size();
            assertTrue(parts >= 2);
            assertEquals(parts, traffic.path("objectPut").asInt());
            for (int part = 1; part <= parts; part++)
                assertEquals(1, traffic.path("partForwardedPut").path(Integer.toString(part)).asInt());
            var sdk = WorkerMultipartRuntimeProbe.storageCounts();
            assertEquals(1, sdk.get("create"));
            assertEquals(1, sdk.get("complete"));
            evidence.put("committedBeforeKill", before);
            evidence.put("trafficBeforeKill", traffic);
            evidence.put("firstAcceptedPath", lost.path.get());
            String receiptHash = fileDigest(receiptFile);
            String journalHash = fileDigest(submission);
            assertEquals(hash, fileDigest(original));
            boolean stopped = jdbcTemplate.queryForObject("""
                    SELECT execution_stopped_at IS NOT NULL AND process_exit_code=0
                    FROM task_attempt WHERE id=? AND worker_id=?
                    """, Boolean.class, attempt, journal.path("workerId").longValue());
            boolean renderStopped = WorkerRestartSafety.renderStopped(journal.path("processId").longValue(),
                    Instant.parse(journal.path("processStartedAt").asString()));
            assertTrue(first.isAlive());
            assertTrue(WorkerRestartSafety.allowed(renderStopped, stopped, WorkerRestartSafety.liveChildren(first)));
            if (restart) {
                // 첫 응답은 끝까지 열지 않는다. 첫 프록시의 재시도도 서버로 전달하지 않는다.
                first.destroyForcibly();
                assertTrue(first.waitFor(10, TimeUnit.SECONDS));
                assertEquals(receiptHash, fileDigest(receiptFile));
                assertEquals(journalHash, fileDigest(submission));
                evidence.put("firstExitedWithoutAck", !first.isAlive() && lost.sent.getCount() == 1);
                evidence.put("journalUnchangedAfterExit", true);
                assertEquals(hash, fileDigest(original));

                live.builder().environment().put("SERVER_URL", restarted.base());
                live.builder().redirectOutput(live.root().resolve("private-worker-restarted.log").toFile());
                second = live.builder().start();
                evidence.put("secondPid", second.pid());
                awaitAccepted(replay);
                assertEquals(lost.path.get(), replay.path.get());
                assertEquals(before, committedCandidate());
                assertEquals(hash, fileDigest(original));
                assertEquals(receiptHash, fileDigest(receiptFile));
                assertTrue(Files.isRegularFile(submission));
                evidence.put("replayAcceptedPath", replay.path.get());
                evidence.put("replayAdoptHttp", replay.status);
                evidence.put("replayDisposition", "ACCEPTED");
            }
            evidence.put("originalSha256BeforeAck", hash);
            int claims = WorkerMultipartRuntimeProbe.emptyClaims();
            var acknowledgement = restart ? replay : lost;
            acknowledgement.deliver.countDown();
            assertTrue(acknowledgement.sent.await(5, TimeUnit.SECONDS));
            if (restart) assertEquals(1, lost.sent.getCount());
            waitUntil(() -> Files.notExists(directory) && WorkerMultipartRuntimeProbe.emptyClaims() > claims, 50);
            assertTrue((restart ? second : first).isAlive());
            try (var entries = Files.list(recovery)) { assertTrue(entries.findAny().isEmpty()); }
            var after = committedCandidate();
            var finalTraffic = storageTraffic();
            assertEquals(before, after);
            assertEquals(traffic, finalTraffic);
            assertEquals(sdk, WorkerMultipartRuntimeProbe.storageCounts());
            assertTrue(restarted.events().stream().noneMatch(event -> "candidateCheck".equals(event.get("phase"))));
            evidence.put("databaseAfterAck", after);
            evidence.put("trafficAfterAck", finalTraffic);
            evidence.put("journalRemovedAfterAck", true);
        } finally {
            for (Process process : new Process[]{first, second}) {
                if (process != null && process.isAlive()) {
                    process.destroyForcibly();
                    assertTrue(process.waitFor(10, TimeUnit.SECONDS));
                }
            }
        }
        evidence.put("status", "PASS");
    }

    @Test void realWorkerMultipartRestartsAfterCommittedFinalize() throws Exception {
        Assumptions.assumeTrue("true".equals(System.getenv("TEST_WORKER_MULTIPART_RESTART")));
        LiveWorker live=prepareLiveWorker();var evidence=new LinkedHashMap<String,Object>();Process first=null,second=null;
        try(var proxy=new WorkerRestartProxy(base,WorkerRestartProxy.Gate.FINALIZE_RESPONSE)){
            live.builder().environment().put("SERVER_URL",proxy.base());first=live.builder().start();
            evidence.put("firstWorkerPid",first.pid());evidence.put("firstWorkerStarted",first.info().startInstant().orElseThrow().toString());
            assertTrue(proxy.reached.await(90,TimeUnit.SECONDS));
            Path receiptPath;try(var paths=Files.walk(live.work().resolve("result-recovery"))){receiptPath=paths.filter(path->path.getFileName().toString().equals("s3-multipart-NORMAL.json")).findFirst().orElseThrow();}
            var receipt=MAPPER.readTree(receiptPath.toFile());var journal=MAPPER.readTree(receiptPath.getParent().resolve("submission.json").toFile());
            assertEquals("FINISH_STARTED",receipt.path("stage").asString());assertFalse(receipt.path("held").asBoolean());
            Path original=receiptPath.getParent().resolve("output/result.exr");assertTrue(Files.isRegularFile(original));String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(original)));assertEquals(receipt.path("wholeSha256").asString(),hash);
            long renderPid=journal.path("processId").longValue();Instant renderStarted=Instant.parse(journal.path("processStartedAt").asString());
            boolean renderStopped=WorkerRestartSafety.renderStopped(renderPid,renderStarted);
            boolean stopped=jdbcTemplate.queryForObject("SELECT execution_stopped_at IS NOT NULL AND process_exit_code=0 FROM task_attempt WHERE task_id=(SELECT id FROM task WHERE job_id=?)",Boolean.class,jobId);
            var children=WorkerRestartSafety.liveChildren(first);assertTrue(WorkerRestartSafety.allowed(renderStopped,stopped,children));
            var before=completedSnapshot();assertEquals(1,before.size());assertEquals(receipt.path("exactVersionId").asString(),before.getFirst().get("storage_version_id"));
            var transferBefore=jdbcTemplate.queryForMap("SELECT id,state,upload_mode,multipart_operation,version_id,storage_checksum_type,storage_checksum_value,row_version FROM result_transfer WHERE id=?",UUID.fromString(receipt.path("transferId").asString()));
            assertEquals("VERIFIED",transferBefore.get("state"));assertEquals("COMPLETED",transferBefore.get("multipart_operation"));assertEquals("COMPOSITE",transferBefore.get("storage_checksum_type"));
            var sdkBefore=WorkerMultipartRuntimeProbe.storageCounts();evidence.put("receiptBeforeKill",receipt);evidence.put("databaseBeforeKill",before);evidence.put("transferBeforeKill",transferBefore);evidence.put("sdkBeforeKill",sdkBefore);
            evidence.put("renderPid",renderPid);evidence.put("renderStarted",renderStarted.toString());evidence.put("renderStopped",renderStopped);evidence.put("executionStoppedConfirmed",stopped);evidence.put("liveChildrenBeforeKill",children);evidence.put("originalSha256",hash);
            String receiptSha=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(receiptPath)));
            evidence.put("killedAt",Instant.now().toString());first.destroyForcibly();assertTrue(first.waitFor(10,TimeUnit.SECONDS));assertFalse(first.isAlive());evidence.put("firstExitObserved",Instant.now().toString());
            assertEquals(receiptSha,HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(receiptPath))));evidence.put("receiptShaBeforeAndAfterOsKill",receiptSha);
            proxy.release.countDown();int emptyBefore=WorkerMultipartRuntimeProbe.emptyClaims();
            live.builder().redirectOutput(live.root().resolve("private-worker-restarted.log").toFile());second=live.builder().start();evidence.put("restartedWorkerPid",second.pid());evidence.put("restartedWorkerStarted",second.info().startInstant().orElseThrow().toString());
            long deadline=System.nanoTime()+Duration.ofSeconds(50).toNanos();boolean empty=false;
            while(System.nanoTime()<deadline){assertTrue(second.isAlive());try(var entries=Files.list(live.work().resolve("result-recovery"))){empty=entries.findAny().isEmpty();}if(empty&&WorkerMultipartRuntimeProbe.emptyClaims()>emptyBefore)break;Thread.sleep(20);}
            assertTrue(empty);assertTrue(WorkerMultipartRuntimeProbe.emptyClaims()>emptyBefore);assertFalse(Files.exists(original));assertEquals(before,completedSnapshot());assertEquals(sdkBefore,WorkerMultipartRuntimeProbe.storageCounts());
            long registered=jdbcTemplate.queryForObject("SELECT max(id) FROM worker",Long.class);assertNotEquals(receipt.path("workerId").longValue(),registered);
            evidence.put("newRegisteredWorkerId",registered);evidence.put("journalOriginalWorkerId",receipt.path("workerId").longValue());evidence.put("databaseAfterRestart",completedSnapshot());evidence.put("sdkAfterRestartBeforeReader",WorkerMultipartRuntimeProbe.storageCounts());evidence.put("emptyClaimsAfterRestart",WorkerMultipartRuntimeProbe.emptyClaims()-emptyBefore);evidence.put("journalRemovedAfterAck",true);
            var download=HTTP.send(HttpRequest.newBuilder(URI.create(base+"/api/v1/jobs/"+jobId+"/outputs/1/download")).GET().build(),HttpResponse.BodyHandlers.ofByteArray());assertEquals(200,download.statusCode());assertEquals(hash,HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(download.body())));
            Files.write(live.root().resolve("diagnostic-restarted-result.exr"),download.body());evidence.put("readerHttp",200);evidence.put("readerSha256",hash);evidence.put("bytes",download.body().length);evidence.put("sdkAfterReader",WorkerMultipartRuntimeProbe.storageCounts());evidence.put("status","PASS");
        }catch(Exception|Error failure){evidence.put("status","FAIL");evidence.put("failureType",failure.getClass().getSimpleName());throw failure;}
        finally{
            for(Process process:new Process[]{first,second})if(process!=null&&process.isAlive()){process.destroyForcibly();assertTrue(process.waitFor(10,TimeUnit.SECONDS));}
            evidence.put("workersExited",(first==null||!first.isAlive())&&(second==null||!second.isAlive()));evidence.put("jobsBeforeCleanup",jdbcTemplate.queryForList("SELECT id,status FROM job"));evidence.put("attemptsBeforeCleanup",WorkerS3Evidence.attempts(jdbcTemplate.queryForList("SELECT id,status,failure_reason FROM task_attempt")));OBSERVED.put("multipartActualOsRestart",evidence);
        }
    }

    @Test void realWorkerApplicationRendersAndFinalizesMultipart() throws Exception {
        Assumptions.assumeTrue("true".equals(System.getenv("TEST_WORKER_MULTIPART_E2E")));
        LiveWorker live=prepareLiveWorker();Path root=live.root(),work=live.work();Process worker=live.builder().start();
        var renderProcesses=new LinkedHashMap<Long,Map<String,Object>>();var stages=new HashSet<String>();
        Instant started=Instant.now();Throwable primary=null;
        try{
            long deadline=System.nanoTime()+Duration.ofSeconds(100).toNanos();
            while(System.nanoTime()<deadline){
                assertTrue(worker.isAlive());
                worker.descendants().filter(child->child.info().command().map(command->Path.of(command).getFileName().toString().equalsIgnoreCase("blender.exe")).orElse(false)).forEach(child->{
                    renderProcesses.putIfAbsent(child.pid(),Map.of("pid",child.pid(),"started",child.info().startInstant().orElseThrow().toString()));
                });
                Path recovery=work.resolve("result-recovery");
                if(Files.isDirectory(recovery))try(var directories=Files.list(recovery)){
                    for(Path directory:directories.toList()){
                        Path receipt=directory.resolve("s3-multipart-NORMAL.json");
                        try{if(Files.isRegularFile(receipt))stages.add(MAPPER.readTree(Files.readString(receipt)).path("stage").asString());}
                        catch(NoSuchFileException expected){/* ACK 정리와의 파일 관측 경합이다. */}
                    }
                }
                String status=jdbcTemplate.queryForObject("SELECT status FROM job WHERE id=?",String.class,jobId);
                if(Set.of("FAILED","CANCELLED").contains(status))fail("실제 Worker Job이 실패했습니다.");
                if(status.equals("COMPLETED"))break;Thread.sleep(5);
            }
            assertEquals("COMPLETED",jdbcTemplate.queryForObject("SELECT status FROM job WHERE id=?",String.class,jobId));
            var output=jdbcTemplate.queryForMap("SELECT o.*,a.status AS attempt_status,a.process_exit_code,t.status AS task_status FROM render_output o JOIN task t ON t.id=o.task_id JOIN task_attempt a ON a.id=o.attempt_id WHERE t.job_id=?",jobId);
            assertEquals("S3",output.get("storage_backend"));assertNull(output.get("storage_path"));assertEquals("TRUSTED_WORKER_MULTIPART",output.get("verification_proof"));assertEquals("COMPOSITE",output.get("storage_checksum_type"));
            assertEquals("COMPLETED",output.get("attempt_status"));assertEquals("COMPLETED",output.get("task_status"));assertEquals(0,output.get("process_exit_code"));
            assertFalse(renderProcesses.isEmpty());for(long pid:renderProcesses.keySet())assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
            OBSERVED.put("multipartRuntimeBeforeTransferProjection",Map.of("workerPid",worker.pid(),"serverJvmPid",ProcessHandle.current().pid(),"renderProcesses",renderProcesses.values(),"renderExitCode",0));
            var transfer=jdbcTemplate.queryForMap("SELECT state,upload_mode,multipart_operation,multipart_plan,multipart_completion_manifest,"+WorkerMultipartRuntimeProbe.TRANSFER_VERSION_COLUMN+",storage_checksum_value FROM result_transfer WHERE id=?",output.get("result_transfer_id"));
            assertEquals("VERIFIED",transfer.get("state"));assertEquals("MULTIPART",transfer.get("upload_mode"));assertEquals("COMPLETED",transfer.get("multipart_operation"));assertEquals(output.get("storage_version_id"),transfer.get("storage_version_id"));
            assertTrue(MAPPER.readTree((String)transfer.get("multipart_plan")).path("parts").size()>=2);
            int claimsBeforeAck=WorkerMultipartRuntimeProbe.emptyClaims();boolean empty=false;
            while(System.nanoTime()<deadline){try(var entries=Files.list(work.resolve("result-recovery"))){empty=entries.findAny().isEmpty();}if(empty&&WorkerMultipartRuntimeProbe.emptyClaims()>claimsBeforeAck)break;Thread.sleep(20);}
            assertTrue(empty);assertTrue(WorkerMultipartRuntimeProbe.emptyClaims()>claimsBeforeAck);
            OBSERVED.put("multipartStorageBeforeReader",WorkerMultipartRuntimeProbe.storageCounts());assertEquals(0,WorkerMultipartRuntimeProbe.storageCounts().getOrDefault("getVersion",0));
            var downloaded=HTTP.send(HttpRequest.newBuilder(URI.create(base+"/api/v1/jobs/"+jobId+"/outputs/1/download")).GET().build(),HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200,downloaded.statusCode());String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(downloaded.body()));assertEquals(output.get("sha256"),hash);assertTrue(downloaded.body().length>5242880);assertTrue(downloaded.body().length<16*1024*1024);
            Path diagnostic=Files.write(root.resolve("diagnostic-result.exr"),downloaded.body());assertEquals("EXR",new OutputValidator().validate(diagnostic));
            OBSERVED.put("multipartWorkerActual",Map.ofEntries(Map.entry("workerPid",worker.pid()),Map.entry("serverJvmPid",ProcessHandle.current().pid()),Map.entry("workerStarted",started.toString()),Map.entry("fixturePid",live.fixturePid()),Map.entry("renderProcesses",renderProcesses.values()),Map.entry("renderExitCode",0),Map.entry("workerApplication",true),Map.entry("newBlenderRender",true),Map.entry("jobStatus","COMPLETED"),Map.entry("outputCount",1),Map.entry("bytes",downloaded.body().length),Map.entry("sha256",hash),Map.entry("exactVersionId",output.get("storage_version_id")),Map.entry("proof",output.get("verification_proof")),Map.entry("storageChecksum",output.get("storage_checksum_value")),Map.entry("readerHttp",200),Map.entry("journalRemovedAfterAck",true),Map.entry("emptyClaimsAfterAck",WorkerMultipartRuntimeProbe.emptyClaims()-claimsBeforeAck),Map.entry("observedReceiptStages",stages)));
            OBSERVED.put("multipartTransfer",transfer);OBSERVED.put("multipartFixture",Map.of("resolution",512,"samples",1,"threads",1,"requestedDepth","32","requestedCompression","NONE","externalAssets",0));OBSERVED.put("multipartStorageAfterReader",WorkerMultipartRuntimeProbe.storageCounts());
        }catch(Exception|Error failure){primary=failure;throw failure;}
        finally{
            try{OBSERVED.put("multipartJobsBeforeCleanup",jdbcTemplate.queryForList("SELECT id,status FROM job"));OBSERVED.put("multipartAttemptsBeforeCleanup",WorkerS3Evidence.attempts(jdbcTemplate.queryForList("SELECT id,status,failure_reason FROM task_attempt")));OBSERVED.put("multipartOutputsBeforeCleanup",jdbcTemplate.queryForList("SELECT id,storage_backend,sha256,storage_version_id,verification_proof FROM render_output"));OBSERVED.put("multipartObservedStages",stages);OBSERVED.put("multipartTransfersBeforeCleanup",jdbcTemplate.queryForList("SELECT id,state,upload_mode,multipart_operation,"+WorkerMultipartRuntimeProbe.TRANSFER_VERSION_COLUMN+",storage_checksum_type,storage_checksum_value FROM result_transfer"));}
            catch(RuntimeException capture){if(primary!=null)primary.addSuppressed(capture);else throw capture;}
            finally{worker.destroy();if(!worker.waitFor(20,TimeUnit.SECONDS)){worker.destroyForcibly();assertTrue(worker.waitFor(10,TimeUnit.SECONDS));}OBSERVED.put("multipartWorkerExited",!worker.isAlive());}
        }
    }

    @Test void realWorkerApplicationRendersAndSubmitsSinglePutAutomatically() throws Exception {
        LiveWorker live=prepareLiveWorker();Path root=live.root(),work=live.work();var builder=live.builder();
        Process worker=builder.start();Instant workerStarted=Instant.now();
        Set<Long> renderChildren=new HashSet<>();
        Throwable primaryFailure=null;
        try{
            long deadline=System.nanoTime()+Duration.ofSeconds(90).toNanos();
            while(!Set.of("COMPLETED","FAILED","CANCELLED").contains(jdbcTemplate.queryForObject("SELECT status FROM job WHERE id=?",String.class,jobId)) && System.nanoTime()<deadline){assertTrue(worker.isAlive());worker.descendants().forEach(child->renderChildren.add(child.pid()));Thread.sleep(100);}
            assertEquals("COMPLETED",jdbcTemplate.queryForObject("SELECT status FROM job WHERE id=?",String.class,jobId));
            var output=jdbcTemplate.queryForMap("SELECT o.*,a.status AS attempt_status,t.status AS task_status FROM render_output o JOIN task t ON t.id=o.task_id JOIN task_attempt a ON a.id=o.attempt_id WHERE t.job_id=?",jobId);
            assertEquals("S3",output.get("storage_backend"));assertNull(output.get("storage_path"));assertEquals("COMPLETED",output.get("attempt_status"));assertEquals("COMPLETED",output.get("task_status"));
            byte[] actual=fixtureClient.getObjectAsBytes(b->b.bucket((String)output.get("storage_bucket")).key((String)output.get("storage_object_key")).versionId((String)output.get("storage_version_id"))).asByteArray();
            assertEquals(output.get("sha256"),HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(actual)));
            var downloaded=HTTP.send(HttpRequest.newBuilder(URI.create(base+"/api/v1/jobs/"+jobId+"/outputs/1/download")).GET().build(),HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200,downloaded.statusCode());assertArrayEquals(actual,downloaded.body());OBSERVED.put("workerResultDownloadHttp",downloaded.statusCode());
            Path diagnostic=Files.write(root.resolve("diagnostic-result.png"),actual);assertEquals("PNG",new OutputValidator().validate(diagnostic));
            assertEquals("VERIFIED",jdbcTemplate.queryForObject("SELECT state FROM result_transfer WHERE id=?",String.class,output.get("result_transfer_id")));
            // 서버 commit 직후 로컬 최종 처분/정리가 끝날 시간을 제한해서 기다린다.
            while(System.nanoTime()<deadline){try(var entries=Files.list(work.resolve("result-recovery"))){if(entries.findAny().isEmpty())break;}Thread.sleep(100);}
            try(var entries=Files.list(work.resolve("result-recovery"))){assertEquals(0,entries.count());}
            OBSERVED.put("observedWorkerChildPids",List.copyOf(renderChildren));
            OBSERVED.put("workerApplicationActual",Map.of("workerPid",worker.pid(),"fixturePid",live.fixturePid(),"workerStarted",workerStarted.toString(),"completedObserved",Instant.now().toString(),
                    "jobStatus","COMPLETED","attemptStatus","COMPLETED","storageBackend","S3","versionId",output.get("storage_version_id"),"sha256",output.get("sha256"),"bytes",actual.length));
        }catch(Exception | Error failure){primaryFailure=failure;throw failure;}
        finally{
            Exception snapshotFailure=null;
            try{
                OBSERVED.put("lastObservedJobStatus",jdbcTemplate.queryForObject("SELECT status FROM job WHERE id=?",String.class,jobId));
                OBSERVED.put("lastObservedAttempts",WorkerS3Evidence.attempts(jdbcTemplate.queryForList("SELECT a.id,a.status,a.failure_reason FROM task_attempt a JOIN task t ON t.id=a.task_id WHERE t.job_id=?",jobId)));
                OBSERVED.put("workerHttpErrorStatuses",WorkerS3Evidence.httpStatuses(root.resolve("private-worker.log")));
                OBSERVED.put("receiptStages",WorkerS3Evidence.receiptStages(work));
            }catch(IOException | RuntimeException failedSnapshot){
                snapshotFailure=failedSnapshot;OBSERVED.put("failedSnapshotExceptionType",failedSnapshot.getClass().getSimpleName());
            }
            worker.destroy();if(!worker.waitFor(20,TimeUnit.SECONDS)){worker.destroyForcibly();assertTrue(worker.waitFor(10,TimeUnit.SECONDS));}
            OBSERVED.put("workerProcessExited",!worker.isAlive());
            if(snapshotFailure!=null){if(primaryFailure!=null)primaryFailure.addSuppressed(snapshotFailure);else throw snapshotFailure;}
        }
    }
    private static boolean restartAborted;
    @ParameterizedTest @ValueSource(strings={"A","B","C","D","E"})
    void realWorkerRestartAtSinglePutBoundary(String scenario) throws Exception {
        Assumptions.assumeFalse(restartAborted,"앞선 실제 검증 실패로 추가 종료 실험을 생략합니다.");
        LiveWorker live=prepareLiveWorker();Path run=Path.of(System.getenv("TEST_RUN_ROOT"));
        var gate=switch(scenario){case "A"->WorkerRestartProxy.Gate.AUTH_RESPONSE;case "C"->WorkerRestartProxy.Gate.VERIFY_REQUEST;case "D"->WorkerRestartProxy.Gate.FINALIZE_REQUEST;case "E"->WorkerRestartProxy.Gate.FINALIZE_RESPONSE;default->WorkerRestartProxy.Gate.NONE;};
        Map<String,Object> evidence=new LinkedHashMap<>();evidence.put("scenario",scenario);evidence.put("started",Instant.now().toString());
        Process first=null,second=null;
        try(var proxy=new WorkerRestartProxy(base,gate)){
            live.builder().environment().put("SERVER_URL",proxy.base());
            String storage=System.getenv("TEST_S3_ENDPOINT");
            assertEquals(204,HTTP.send(HttpRequest.newBuilder(URI.create(storage+"/__test_reset")).GET().build(),HttpResponse.BodyHandlers.discarding()).statusCode());
            if(scenario.equals("B"))Files.writeString(run.resolve("drop-put.flag"),"own-one-shot");
            first=live.builder().start();evidence.put("firstPid",first.pid());
            if(scenario.equals("B"))waitUntil(()->Files.exists(run.resolve("put-blocked.json")),60);
            else assertTrue(proxy.reached.await(60,TimeUnit.SECONDS),"실제 Worker가 지정 경계에 도달해야 합니다.");
            Path original=pendingPng(live.work());String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(original)));
            var receipts=WorkerS3Evidence.receiptStages(live.work());evidence.put("receiptsBeforeKill",receipts);
            if(scenario.equals("A"))assertTrue(receipts.isEmpty());
            else assertEquals(scenario.equals("B")?"PUT_STARTED":scenario.equals("C")?"UPLOADED":"SERVER_VERIFIED",receipts.getFirst().get("stage"));
            evidence.put("committedBeforeKill",completedSnapshot());
            var journal=MAPPER.readTree(original.getParent().getParent().resolve("submission.json").toFile());
            long renderPid=journal.get("processId").longValue();Instant renderStarted=Instant.parse(journal.get("processStartedAt").stringValue());
            boolean renderStopped=WorkerRestartSafety.renderStopped(renderPid,renderStarted);
            boolean serverStopped=jdbcTemplate.queryForObject("SELECT execution_stopped_at IS NOT NULL FROM task_attempt WHERE task_id=(SELECT id FROM task WHERE job_id=?)",Boolean.class,jobId);
            var children=WorkerRestartSafety.liveChildren(first);
            evidence.put("renderPid",renderPid);evidence.put("renderStarted",renderStarted.toString());evidence.put("renderStopped",renderStopped);evidence.put("serverStopped",serverStopped);evidence.put("liveChildren",children);
            assertTrue(WorkerRestartSafety.allowed(renderStopped,serverStopped,children),"종료 확인이 없거나 미확인 자식이 있어 중단 실험을 보류합니다.");
            evidence.put("killedAt",Instant.now().toString());first.destroyForcibly();assertTrue(first.waitFor(10,TimeUnit.SECONDS));assertFalse(first.isAlive());
            evidence.put("firstExitObserved",Instant.now().toString());
            var oldLease=jdbcTemplate.queryForObject("SELECT lease_expires_at FROM task_attempt WHERE task_id=(SELECT id FROM task WHERE job_id=?)",Timestamp.class,jobId);
            proxy.release.countDown();if(scenario.equals("B"))Files.writeString(run.resolve("release-put.flag"),"own-release");
            live.builder().redirectOutput(live.root().resolve("private-worker-restart.log").toFile());
            second=live.builder().start();evidence.put("restartedPid",second.pid());evidence.put("restartStarted",Instant.now().toString());
            if(scenario.equals("B")){
                waitUntil(()->{try{return WorkerS3Evidence.receiptStages(live.work()).stream().anyMatch(row->"true".equals(row.get("held")));}catch(IOException failure){throw new UncheckedIOException(failure);}},40);
                assertEquals(0L,jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class));
                assertTrue(Files.isRegularFile(original));assertEquals(hash,HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(original))));
                evidence.put("outcome","SAFETY_PASS_HELD_LIVENESS_BLOCKED");
            }else{
                waitUntil(()->"COMPLETED".equals(jdbcTemplate.queryForObject("SELECT status FROM job WHERE id=?",String.class,jobId)),50);
                waitUntil(()->{try(var entries=Files.list(live.work().resolve("result-recovery"))){return entries.findAny().isEmpty();}catch(IOException failure){throw new UncheckedIOException(failure);}},10);
                assertEquals(1L,jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class));assertFalse(Files.exists(original));
                var output=context.getBean(RenderOutputRepository.class).findByTaskId(jdbcTemplate.queryForObject("SELECT id FROM task WHERE job_id=?",Long.class,jobId)).orElseThrow();
                assertEquals(hash,output.getSha256());
                var downloaded=HTTP.send(HttpRequest.newBuilder(URI.create(base+"/api/v1/jobs/"+jobId+"/outputs/1/download")).GET().build(),HttpResponse.BodyHandlers.ofByteArray());
                assertEquals(200,downloaded.statusCode());assertEquals(hash,HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(downloaded.body())));
                if(scenario.equals("E"))assertEquals(evidence.get("committedBeforeKill"),completedSnapshot());
                evidence.put("outcome","PASS_COMPLETED");evidence.put("sha256",hash);evidence.put("versionId",output.getStorageVersionId());
            }
            assertEquals(1L,jdbcTemplate.queryForObject("SELECT count(*) FROM task_attempt",Long.class));
            assertEquals(oldLease,jdbcTemplate.queryForObject("SELECT lease_expires_at FROM task_attempt WHERE task_id=(SELECT id FROM task WHERE job_id=?)",Timestamp.class,jobId));
            evidence.put("oldLeaseUnchanged",true);evidence.put("snapshotAfter",completedSnapshot());
            var stats=HTTP.send(HttpRequest.newBuilder(URI.create(storage+"/__test_stats")).GET().build(),HttpResponse.BodyHandlers.ofString());
            var counts=MAPPER.readValue(stats.body(),Map.class);assertEquals(1,((Number)counts.get("objectPut")).intValue());evidence.put("s3ProxyCounts",counts);
        }catch(Exception | Error failure){restartAborted=true;evidence.put("outcome","FAIL");evidence.put("failureType",failure.getClass().getSimpleName());throw failure;}
        finally{
            for(Process worker:new Process[]{first,second})if(worker!=null && worker.isAlive()){worker.destroyForcibly();assertTrue(worker.waitFor(10,TimeUnit.SECONDS));}
            evidence.put("finished",Instant.now().toString());evidence.put("jobStatus",jdbcTemplate.queryForObject("SELECT status FROM job WHERE id=?",String.class,jobId));
            evidence.put("transfers",jdbcTemplate.queryForList("SELECT id,state,purpose,version_id,row_version FROM result_transfer"));
            evidence.put("attempts",WorkerS3Evidence.attempts(jdbcTemplate.queryForList("SELECT id,status,failure_reason FROM task_attempt")));
            OBSERVED.put("restart"+scenario,evidence);
        }
    }
    private static boolean candidateRaceAborted;
    @ParameterizedTest @ValueSource(strings={"SOURCE_FIRST","SUCCESSOR_FIRST"})
    void realWorkerCandidateRace(String order) throws Exception {
        Assumptions.assumeFalse(candidateRaceAborted,"앞선 실제 경합 실패로 후속 검증을 생략합니다.");
        LiveWorker source=prepareLiveWorker();Map<String,Object> evidence=new LinkedHashMap<>();
        evidence.put("order",order);evidence.put("started",Instant.now().toString());Process first=null,second=null;
        CandidateRaceProxy[] observedProxies=new CandidateRaceProxy[2];
        Path replacementWork=source.root().resolve("replacement");Files.createDirectories(replacementWork);
        try(var sourceProxy=new CandidateRaceProxy(base,true);var replacementProxy=new CandidateRaceProxy(base,false)){
            observedProxies[0]=sourceProxy;observedProxies[1]=replacementProxy;
            source.builder().environment().put("SERVER_URL",sourceProxy.base());first=source.builder().start();evidence.put("sourceWorkerPid",first.pid());
            assertTrue(sourceProxy.candidateReached.await(90,TimeUnit.SECONDS),"결과와 실제 중단 보고 이후의 check 경계가 필요합니다.");
            Path original=pendingPng(source.work());var journal=MAPPER.readTree(original.getParent().getParent().resolve("submission.json").toFile());
            long sourceAttempt=journal.path("task").path("attemptId").longValue();
            long sourceWorker=journal.path("workerId").longValue();long renderPid=journal.path("processId").longValue();Instant renderStart=Instant.parse(journal.path("processStartedAt").asString());
            assertTrue(WorkerRestartSafety.renderStopped(renderPid,renderStart));
            assertTrue(jdbcTemplate.queryForObject("SELECT execution_stopped_at IS NOT NULL FROM task_attempt WHERE id=?",Boolean.class,sourceAttempt));
            var lease=jdbcTemplate.queryForObject("SELECT lease_expires_at FROM task_attempt WHERE id=?",Timestamp.class,sourceAttempt);
            evidence.put("sourceAttempt",sourceAttempt);evidence.put("sourceWorkerId",sourceWorker);evidence.put("sourceRenderPid",renderPid);evidence.put("sourceRenderStopped",true);evidence.put("sourceLease",lease.toInstant().toString());
            String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(original)));
            // DB 시각·상태를 변경하지 않고 기본 Lease와 검사 주기를 기다린다.
            waitUntil(()->"EXPIRED".equals(jdbcTemplate.queryForObject("SELECT status FROM task_attempt WHERE id=?",String.class,sourceAttempt)),80);
            evidence.put("expiredObserved",Instant.now().toString());evidence.put("afterExpiry",candidateSnapshot());
            var builder=new ProcessBuilder(source.builder().command()).redirectErrorStream(true).redirectOutput(source.root().resolve("private-replacement.log").toFile());
            builder.environment().putAll(source.builder().environment());builder.environment().put("WORKER_NAME","owned-candidate-replacement");builder.environment().put("WORKER_WORK_DIRECTORY",replacementWork.toString());builder.environment().put("SERVER_URL",replacementProxy.base());
            second=builder.start();evidence.put("replacementWorkerPid",second.pid());
            waitUntil(()->jdbcTemplate.queryForObject("SELECT count(*) FROM task_attempt WHERE id<>? AND started_at IS NOT NULL",Long.class,sourceAttempt)==1,30);
            long replacementAttempt=jdbcTemplate.queryForObject("SELECT id FROM task_attempt WHERE id<>?",Long.class,sourceAttempt);
            long replacementWorker=jdbcTemplate.queryForObject("SELECT worker_id FROM task_attempt WHERE id=?",Long.class,replacementAttempt);
            evidence.put("replacementAttempt",replacementAttempt);evidence.put("replacementWorkerId",replacementWorker);assertNotEquals(sourceWorker,replacementWorker);assertNotEquals(first.pid(),second.pid());
            if(order.equals("SOURCE_FIRST")){
                waitUntil(()->{try{return liveJournal(replacementWork)!=null;}catch(IOException failure){throw new UncheckedIOException(failure);}},30);
                var replacementJournal=liveJournal(replacementWork);long replacementRender=replacementJournal.path("processId").longValue();Instant replacementStart=Instant.parse(replacementJournal.path("processStartedAt").asString());
                evidence.put("replacementRenderPid",replacementRender);evidence.put("replacementRenderStarted",replacementStart.toString());
                replacementProxy.pauseHeartbeats(true);
                assertTrue(WorkerRestartSafety.renderStopped(renderPid,renderStart));
                assertEquals("PENDING",MAPPER.readTree(original.getParent().getParent().resolve("submission.json").toFile()).path("phase").asString());
                assertEquals(hash,HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(original))));
                assertTrue(jdbcTemplate.queryForObject("SELECT status='EXPIRED' AND execution_stopped_at IS NOT NULL AND lease_expires_at<=now() FROM task_attempt WHERE id=?",Boolean.class,sourceAttempt));
                assertEquals(lease,jdbcTemplate.queryForObject("SELECT lease_expires_at FROM task_attempt WHERE id=?",Timestamp.class,sourceAttempt));
                var activeGate=activeReplacement(replacementWork,replacementAttempt,replacementRender,replacementStart);
                evidence.put("replacementActiveGate",activeGate);evidence.put("sourceReconnectAt",Instant.now().toString());
                assertTrue(CandidateRenderEvidence.active(activeGate),"자연 완료 또는 불완전한 관측이면 SOURCE_FIRST는 성립하지 않습니다.");
                sourceProxy.reconnect();
                waitUntil(()->jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class)==1,30);
                evidence.put("afterAdoptionBeforeHeartbeat",candidateSnapshot());
                assertTrue(jdbcTemplate.queryForObject("SELECT stop_requested_at IS NOT NULL AND stop_confirmed_at IS NULL FROM task_attempt WHERE id=?",Boolean.class,replacementAttempt));
                assertFalse(WorkerRestartSafety.renderStopped(replacementRender,replacementStart),"이미 자연 종료됐다면 실제 stop 검증은 성립하지 않습니다.");
                replacementProxy.pauseHeartbeats(false);
                waitUntil(()->jdbcTemplate.queryForObject("SELECT stop_confirmed_at IS NOT NULL AND execution_stopped_at IS NOT NULL FROM task_attempt WHERE id=?",Boolean.class,replacementAttempt),30);
                assertTrue(WorkerRestartSafety.renderStopped(replacementRender,replacementStart));evidence.put("replacementRenderPid",replacementRender);evidence.put("replacementStoppedByProtocol",true);
                assertTrue(replacementProxy.interruptedReports.get()>0,"자연 종료와 구분할 실행 인터럽트 보고가 필요합니다.");
                evidence.put("replacementInterruptedReports",replacementProxy.interruptedReports.get());
            }else{
                waitUntil(()->jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class)==1,90);
                var before=completedSnapshot();sourceProxy.reconnect();
                waitUntil(()->{try(var rows=Files.list(source.work().resolve("result-recovery"))){return rows.findAny().isEmpty();}catch(IOException failure){throw new UncheckedIOException(failure);}},40);
                assertEquals(before,completedSnapshot());evidence.put("alreadyCompletedOutputUnchanged",true);
            }
            waitUntil(()->jdbcTemplate.queryForObject("SELECT available_slots FROM worker WHERE id=?",Integer.class,replacementWorker)==1,15);
            assertEquals(1L,jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class));assertEquals(2L,jdbcTemplate.queryForObject("SELECT count(*) FROM task_attempt",Long.class));
            assertEquals(lease,jdbcTemplate.queryForObject("SELECT lease_expires_at FROM task_attempt WHERE id=?",Timestamp.class,sourceAttempt));
            assertEquals(replacementAttempt,jdbcTemplate.queryForObject("SELECT current_attempt_id FROM task WHERE job_id=?",Long.class,jobId));
            long outputAttempt=jdbcTemplate.queryForObject("SELECT attempt_id FROM render_output",Long.class);assertEquals(order.equals("SOURCE_FIRST")?sourceAttempt:replacementAttempt,outputAttempt);
            var response=HTTP.send(HttpRequest.newBuilder(URI.create(base+"/api/v1/jobs/"+jobId+"/outputs/1/download")).GET().build(),HttpResponse.BodyHandlers.ofByteArray());assertEquals(200,response.statusCode());
            String expected=jdbcTemplate.queryForObject("SELECT sha256 FROM render_output",String.class);assertEquals(expected,HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(response.body())));if(order.equals("SOURCE_FIRST"))assertEquals(hash,expected);
            var identityBefore=completedSnapshot();
            var replayBody=Map.of("inputFingerprint",journal.path("task").path("inputFingerprint").asString(),"executionRound",journal.path("task").path("executionRound").intValue(),"fileFormat","PNG","fileSize",Files.exists(original)?Files.size(original):journal.path("fileSize").longValue(),"sha256",hash);
            var replay=HTTP.send(HttpRequest.newBuilder(URI.create(base+"/api/v1/internal/attempts/"+sourceAttempt+"/candidate/check")).header("Authorization","Bearer temporary-internal-token").header("X-Recovery-Secret",journal.path("task").path("recoverySecret").asString()).POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(replayBody))).header("Content-Type","application/json").build(),HttpResponse.BodyHandlers.ofString());
            assertEquals(200,replay.statusCode());assertEquals(order.equals("SOURCE_FIRST")?"ACCEPTED":"ALREADY_COMPLETED",MAPPER.readTree(replay.body()).path("status").asString());assertEquals(identityBefore,completedSnapshot());
            evidence.put("sourceCheckReplay",MAPPER.readTree(replay.body()).path("status").asString());evidence.put("replacementCancelResponses",replacementProxy.cancelResponses.get());
            if(order.equals("SOURCE_FIRST"))assertTrue(replacementProxy.cancelResponses.get()>0);
            evidence.put("downloadSha256",expected);evidence.put("final",candidateSnapshot());evidence.put("outcome","PASS");
            evidence.put("sourceGateway",sourceProxy.events());evidence.put("replacementGateway",replacementProxy.events());
        }catch(Exception | Error failure){candidateRaceAborted=true;evidence.put("outcome","FAIL");evidence.put("failureType",failure.getClass().getSimpleName());throw failure;}
        finally{
            if(observedProxies[0]!=null)evidence.put("sourceGateway",observedProxies[0].events());
            if(observedProxies[1]!=null)evidence.put("replacementGateway",observedProxies[1].events());
            evidence.put("beforeCleanup",candidateSnapshot());evidence.put("sourceReceipts",WorkerS3Evidence.receiptStages(source.work()));evidence.put("replacementReceipts",WorkerS3Evidence.receiptStages(replacementWork));
            for(Process process:new Process[]{first,second})if(process!=null && process.isAlive()){process.destroyForcibly();assertTrue(process.waitFor(10,TimeUnit.SECONDS));}
            evidence.put("finished",Instant.now().toString());OBSERVED.put("candidateRace"+order,evidence);
        }
    }
    private static boolean candidateDeletionAborted;
    @ParameterizedTest @ValueSource(strings={"CANCEL_FIRST","ADOPT_FIRST"})
    void realWorkerCandidateDeletion(String order) throws Exception {
        LiveWorker source=prepareLiveWorker();Map<String,Object> evidence=new LinkedHashMap<>();
        evidence.put("order",order);evidence.put("started",Instant.now().toString());Process first=null,second=null;
        CandidateRaceProxy[] proxies=new CandidateRaceProxy[2];Path work=source.root().resolve("replacement");Files.createDirectories(work);
        try(var a=new CandidateRaceProxy(base,true);var b=new CandidateRaceProxy(base,false)){
            proxies[0]=a;proxies[1]=b;
            source.builder().environment().put("SERVER_URL",a.base());first=source.builder().start();evidence.put("sourceWorkerPid",first.pid());
            assertTrue(a.candidateReached.await(90,TimeUnit.SECONDS));Path original=pendingPng(source.work());
            var journal=MAPPER.readTree(original.getParent().getParent().resolve("submission.json").toFile());
            long old=journal.path("task").path("attemptId").longValue(),taskId=journal.path("task").path("taskId").longValue();
            String secret=journal.path("task").path("recoverySecret").asString(),hash=journal.path("sha256").asString();
            long render=journal.path("processId").longValue();Instant renderStart=Instant.parse(journal.path("processStartedAt").asString());
            assertTrue(WorkerRestartSafety.renderStopped(render,renderStart));assertTrue(jdbcTemplate.queryForObject("SELECT execution_stopped_at IS NOT NULL FROM task_attempt WHERE id=?",Boolean.class,old));
            var lease=jdbcTemplate.queryForObject("SELECT lease_expires_at FROM task_attempt WHERE id=?",Timestamp.class,old);
            evidence.put("sourceAttempt",old);evidence.put("sourceRenderPid",render);evidence.put("sourceStopped",true);evidence.put("sourceLease",lease.toInstant().toString());
            waitUntil(()->"EXPIRED".equals(jdbcTemplate.queryForObject("SELECT status FROM task_attempt WHERE id=?",String.class,old)),80);
            evidence.put("afterExpiry",candidateSnapshot());
            var builder=new ProcessBuilder(source.builder().command()).redirectErrorStream(true).redirectOutput(source.root().resolve("private-replacement.log").toFile());
            builder.environment().putAll(source.builder().environment());builder.environment().put("WORKER_NAME","owned-delete-replacement");builder.environment().put("WORKER_WORK_DIRECTORY",work.toString());builder.environment().put("SERVER_URL",b.base());
            second=builder.start();evidence.put("replacementWorkerPid",second.pid());
            waitUntil(()->jdbcTemplate.queryForObject("SELECT count(*) FROM task_attempt WHERE id<>? AND started_at IS NOT NULL",Long.class,old)==1,30);
            long replacement=jdbcTemplate.queryForObject("SELECT id FROM task_attempt WHERE id<>?",Long.class,old);
            long worker=jdbcTemplate.queryForObject("SELECT worker_id FROM task_attempt WHERE id=?",Long.class,replacement);
            evidence.put("replacementAttempt",replacement);evidence.put("replacementWorkerId",worker);
            waitUntil(()->{try{return liveJournal(work)!=null;}catch(IOException failure){throw new UncheckedIOException(failure);}},30);
            var replacementJournal=liveJournal(work);long pid=replacementJournal.path("processId").longValue();Instant start=Instant.parse(replacementJournal.path("processStartedAt").asString());
            String replacementSecret=replacementJournal.path("task").path("recoverySecret").asString();
            evidence.put("replacementRenderPid",pid);evidence.put("replacementRenderStarted",start.toString());
            b.pauseHeartbeats(true);var active=activeReplacement(work,replacement,pid,start);evidence.put("activeBeforeReconnect",active);assertTrue(CandidateRenderEvidence.active(active));
            assertTrue(WorkerRestartSafety.renderStopped(render,renderStart));assertTrue(Files.isRegularFile(original));
            assertEquals(hash,HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(original))));
            if(order.equals("CANCEL_FIRST"))a.holdNextAdopt();
            a.reconnect();
            if(order.equals("CANCEL_FIRST")){
                assertTrue(a.adoptReached.await(30,TimeUnit.SECONDS));
                assertEquals("VERIFIED",jdbcTemplate.queryForObject("SELECT state FROM result_transfer WHERE attempt_id=?",String.class,old));
                evidence.put("verifiedBeforeCancel",candidateSnapshot());
                var cancel=jobRequest("POST","/cancel");assertEquals(202,cancel.statusCode());evidence.put("cancelHttp",cancel.statusCode());
                a.adoptRelease.countDown();waitUntil(()->"CANCELLED".equals(a.adoptDisposition.get()),15);
                assertEquals(0L,jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class));
                evidence.put("lateAdoptDisposition",a.adoptDisposition.get());evidence.put("cancelledBeforeStop",candidateSnapshot());
                var denied=jobRequest("DELETE","");assertEquals(409,denied.statusCode());assertEquals("JOB_DELETE_NOT_ALLOWED",errorCode(denied));evidence.put("deleteBeforeCancelAck",Map.of("http",409,"code",errorCode(denied)));
                b.pauseHeartbeats(false);waitUntil(()->"CANCELLED".equals(jdbcTemplate.queryForObject("SELECT status FROM job WHERE id=?",String.class,jobId)),30);
                assertTrue(WorkerRestartSafety.renderStopped(pid,start));assertTrue(b.interruptedReports.get()>0);assertTrue(b.cancelResponses.get()>0);
            }else{
                waitUntil(()->jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class)==1,30);
                assertEquals(old,jdbcTemplate.queryForObject("SELECT attempt_id FROM render_output",Long.class));
                assertTrue(jdbcTemplate.queryForObject("SELECT stop_requested_at IS NOT NULL AND stop_confirmed_at IS NULL FROM task_attempt WHERE id=?",Boolean.class,replacement));
                assertFalse(WorkerRestartSafety.renderStopped(pid,start));evidence.put("pendingStop",candidateSnapshot());
                var denied=jobRequest("DELETE","");assertEquals(409,denied.statusCode());assertEquals("JOB_EXECUTION_STOP_PENDING",errorCode(denied));evidence.put("deletePendingStop",Map.of("http",409,"code",errorCode(denied)));
                var cancel=jobRequest("POST","/cancel");assertEquals(409,cancel.statusCode());assertEquals("JOB_CANCEL_NOT_ALLOWED",errorCode(cancel));evidence.put("cancelAfterAdopt",Map.of("http",409,"code",errorCode(cancel)));
                var read=HTTP.send(HttpRequest.newBuilder(URI.create(base+"/api/v1/jobs/"+jobId+"/outputs/1/download")).GET().build(),HttpResponse.BodyHandlers.ofByteArray());assertEquals(200,read.statusCode());assertEquals(hash,HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(read.body())));evidence.put("readerSha256",hash);
                assertFalse(WorkerRestartSafety.renderStopped(pid,start));b.dropNextStopAndAck();b.pauseHeartbeats(false);
                waitUntil(()->b.stoppedResponseDrops.get()==1 && b.ackResponseDrops.get()==1,30);
                assertTrue(WorkerRestartSafety.renderStopped(pid,start));assertTrue(b.interruptedReports.get()>0);
                var before=jdbcTemplate.queryForMap("SELECT stop_requested_at,stop_confirmed_at,execution_stopped_at FROM task_attempt WHERE id=?",replacement);assertNotNull(before.get("stop_confirmed_at"));
                evidence.put("afterLostStopAck",candidateSnapshot());evidence.put("responseDrops",Map.of("stopped",b.stoppedResponseDrops.get(),"ack",b.ackResponseDrops.get()));
                assertEquals(204,physicalStop(replacement,taskId,replacementSecret).statusCode());
                var repeatedAck=HTTP.send(HttpRequest.newBuilder(URI.create(base+"/api/v1/internal/attempts/"+replacement+"/cancelled")).header("Authorization","Bearer temporary-internal-token").header("X-Worker-Id",Long.toString(worker)).POST(HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.ofString());assertEquals(204,repeatedAck.statusCode());
                assertEquals(before,jdbcTemplate.queryForMap("SELECT stop_requested_at,stop_confirmed_at,execution_stopped_at FROM task_attempt WHERE id=?",replacement));evidence.put("manualRepeatedStopAckIdempotent",true);
            }
            waitUntil(()->jdbcTemplate.queryForObject("SELECT available_slots FROM worker WHERE id=?",Integer.class,worker)==1,15);
            evidence.put("replacementCancelResponses",b.cancelResponses.get());evidence.put("replacementInterruptedReports",b.interruptedReports.get());
            assertEquals(lease,jdbcTemplate.queryForObject("SELECT lease_expires_at FROM task_attempt WHERE id=?",Timestamp.class,old));
            evidence.put("beforeDelete",candidateSnapshot());
            var transfer=jdbcTemplate.queryForMap("SELECT id,bucket,object_key,version_id,worker_whole_sha256 FROM result_transfer WHERE attempt_id=?",old);assertNotNull(transfer.get("version_id"));
            var deletion=jobRequest("DELETE","");assertEquals(204,deletion.statusCode());
            assertEquals(0L,jdbcTemplate.queryForObject("SELECT count(*) FROM job WHERE id=?",Long.class,jobId));assertEquals(0L,jdbcTemplate.queryForObject("SELECT count(*) FROM task_attempt",Long.class));assertEquals(0L,jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class));assertEquals(0L,jdbcTemplate.queryForObject("SELECT count(*) FROM result_transfer",Long.class));
            var held=jdbcTemplate.queryForMap("SELECT transfer_id,state,reason,source_snapshot->>'bucket' AS bucket,source_snapshot->>'object_key' AS object_key,source_snapshot->>'version_id' AS version_id,source_snapshot->'confirmed_output'->>'storage_version_id' AS output_version,source_snapshot->'confirmed_output'->>'sha256' AS output_sha,held_at FROM held_result_transfer WHERE job_id=?",jobId);
            assertEquals("HELD",held.get("state"));assertEquals(transfer.get("id"),held.get("transfer_id"));assertEquals(transfer.get("version_id"),held.get("version_id"));assertEquals(transfer.get("bucket"),held.get("bucket"));assertEquals(transfer.get("object_key"),held.get("object_key"));
            if(order.equals("ADOPT_FIRST")){assertEquals(transfer.get("version_id"),held.get("output_version"));assertEquals(hash,held.get("output_sha"));}else assertNull(held.get("output_version"));
            byte[] object=fixtureClient.getObjectAsBytes(r->r.bucket((String)held.get("bucket")).key((String)held.get("object_key")).versionId((String)held.get("version_id"))).asByteArray();assertEquals(hash,HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(object)));
            evidence.put("held",held);evidence.put("retainedObjectSha256",hash);evidence.put("afterDelete",candidateSnapshot());
            var stale=physicalStop(old,taskId,secret);assertEquals(404,stale.statusCode());assertEquals("RESULT_RECOVERY_TARGET_REMOVED",errorCode(stale));evidence.put("staleStopped",Map.of("http",404,"code",errorCode(stale)));
            var late=HTTP.send(HttpRequest.newBuilder(URI.create(base+"/api/v1/internal/attempts/"+old+"/result-transfers/"+transfer.get("id")+"/adopt")).header("Authorization","Bearer temporary-internal-token").header("X-Recovery-Secret",secret).POST(HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.ofString());assertEquals(409,late.statusCode());evidence.put("staleAdopt",Map.of("http",late.statusCode(),"code",errorCode(late)));
            assertEquals(204,jobRequest("DELETE","").statusCode());assertEquals(1L,jdbcTemplate.queryForObject("SELECT count(*) FROM held_result_transfer WHERE job_id=?",Long.class,jobId));assertEquals(0L,jdbcTemplate.queryForObject("SELECT count(*) FROM task",Long.class));
            evidence.put("outcome","PASS");
        }catch(Exception | Error failure){candidateDeletionAborted=true;evidence.put("outcome","FAIL");evidence.put("failureType",failure.getClass().getSimpleName());throw failure;}
        finally{
            if(proxies[0]!=null)evidence.put("sourceGateway",proxies[0].events());if(proxies[1]!=null)evidence.put("replacementGateway",proxies[1].events());
            evidence.put("beforeCleanup",candidateSnapshot());evidence.put("sourceReceipts",WorkerS3Evidence.receiptStages(source.work()));evidence.put("replacementReceipts",WorkerS3Evidence.receiptStages(work));
            for(Process process:new Process[]{first,second})if(process!=null && process.isAlive()){process.destroyForcibly();assertTrue(process.waitFor(10,TimeUnit.SECONDS));}
            evidence.put("finished",Instant.now().toString());OBSERVED.put("candidateDeletion"+order,evidence);
        }
    }
    private HttpResponse<String> jobRequest(String method,String suffix) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(base+"/api/v1/jobs/"+jobId+suffix)).method(method,HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.ofString());
    }
    private HttpResponse<String> physicalStop(long attempt,long task,String secret) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(base+"/api/v1/internal/attempts/"+attempt+"/candidate/stopped")).header("Authorization","Bearer temporary-internal-token").header("X-Recovery-Secret",secret).header("X-Recovery-Task-Id",Long.toString(task)).POST(HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.ofString());
    }
    private String errorCode(HttpResponse<String> response){return MAPPER.readTree(response.body()).path("code").asString();}
    private record WaitingCandidate(long attemptId,long workerId,JsonNode journal,Path original,Timestamp lease) {
        @Override public String toString(){return "WaitingCandidate[attemptId="+attemptId+"]";}
    }
    @Test void realWorkerCompetingCandidates() throws Exception {
        LiveWorker live=prepareLiveWorker();Path bWork=live.root().resolve("source-b"),cWork=live.root().resolve("successor-c");Files.createDirectories(bWork);Files.createDirectories(cWork);
        Map<String,Object> evidence=new LinkedHashMap<>();evidence.put("started",Instant.now().toString());Process first=null,second=null,third=null;
        CandidateRaceProxy[] proxies=new CandidateRaceProxy[3];CompetingAdoptionGate[] observedBarrier=new CompetingAdoptionGate[1];
        try(var gate=new CompetingAdoptionGate();var aProxy=new CandidateRaceProxy(base,true,gate,"A");var bProxy=new CandidateRaceProxy(base,true,gate,"B");var cProxy=new CandidateRaceProxy(base,false)){
            proxies[0]=aProxy;proxies[1]=bProxy;proxies[2]=cProxy;observedBarrier[0]=gate;
            aProxy.holdNextStart();live.builder().environment().put("SERVER_URL",aProxy.base());first=live.builder().start();preflightBeforeRender(live.work(),aProxy,evidence,"A");
            WaitingCandidate a=awaitCandidateExpiry(first,live.work(),aProxy,evidence,"A");
            bProxy.holdNextStart();second=otherWorker(live,bWork,bProxy.base(),"source-b").start();preflightBeforeRender(bWork,bProxy,evidence,"B");WaitingCandidate b=awaitCandidateExpiry(second,bWork,bProxy,evidence,"B");
            assertNotEquals(a.attemptId(),b.attemptId());assertNotEquals(a.workerId(),b.workerId());
            assertFalse(a.journal().path("task").path("recoverySecret").asString().equals(b.journal().path("task").path("recoverySecret").asString()),"서로 다른 source 복구 자격이 필요합니다.");
            assertEquals(a.journal().path("task").path("executionRound").intValue(),b.journal().path("task").path("executionRound").intValue());assertEquals(a.journal().path("task").path("inputFingerprint").asString(),b.journal().path("task").path("inputFingerprint").asString());
            cProxy.holdNextStart();third=otherWorker(live,cWork,cProxy.base(),"successor-c").start();evidence.put("cWorkerPid",third.pid());preflightBeforeRender(cWork,cProxy,evidence,"C");
            waitUntil(()->jdbcTemplate.queryForObject("SELECT count(*) FROM task_attempt WHERE id NOT IN (?,?) AND started_at IS NOT NULL",Long.class,a.attemptId(),b.attemptId())==1,45);
            long cAttempt=jdbcTemplate.queryForObject("SELECT id FROM task_attempt WHERE id NOT IN (?,?)",Long.class,a.attemptId(),b.attemptId());long cWorker=jdbcTemplate.queryForObject("SELECT worker_id FROM task_attempt WHERE id=?",Long.class,cAttempt);
            waitUntil(()->{try{return liveJournal(cWork)!=null;}catch(IOException failure){throw new UncheckedIOException(failure);}},30);
            var cJournal=liveJournal(cWork);long cRender=cJournal.path("processId").longValue();Instant cStarted=Instant.parse(cJournal.path("processStartedAt").asString());
            evidence.put("cAttempt",cAttempt);evidence.put("cWorkerId",cWorker);evidence.put("cRenderPid",cRender);evidence.put("cRenderStarted",cStarted.toString());
            cProxy.pauseHeartbeats(true);var cGate=activeReplacement(cWork,cAttempt,cRender,cStarted);assertTrue(CandidateRenderEvidence.active(cGate));evidence.put("cActiveBeforeReconnect",cGate);
            aProxy.reconnect();bProxy.reconnect();assertTrue(gate.bothArrived.await(15,TimeUnit.SECONDS),"두 실제 adopt 요청이 모두 필요합니다.");evidence.put("barrierBeforeRecheck",gate.snapshot());
            assertEquals(2L,jdbcTemplate.queryForObject("SELECT count(*) FROM result_transfer WHERE purpose='CANDIDATE' AND state='VERIFIED'",Long.class));assertEquals(0L,jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class));
            for(WaitingCandidate source:List.of(a,b)){
                assertEquals("PENDING",MAPPER.readTree(source.original().getParent().getParent().resolve("submission.json").toFile()).path("phase").asString());
                assertEquals(source.journal().path("sha256").asString(),HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(source.original()))));
                assertTrue(WorkerRestartSafety.renderStopped(source.journal().path("processId").longValue(),Instant.parse(source.journal().path("processStartedAt").asString())));
                assertTrue(jdbcTemplate.queryForObject("SELECT status='EXPIRED' AND execution_stopped_at IS NOT NULL FROM task_attempt WHERE id=?",Boolean.class,source.attemptId()));
                assertEquals(source.lease(),jdbcTemplate.queryForObject("SELECT lease_expires_at FROM task_attempt WHERE id=?",Timestamp.class,source.attemptId()));
            }
            evidence.put("sourceSafetyRecheckedBeforeRelease",true);
            var beforeRelease=activeReplacement(cWork,cAttempt,cRender,cStarted);evidence.put("cActiveBeforeRelease",beforeRelease);assertTrue(CandidateRenderEvidence.active(beforeRelease));
            evidence.put("beforeRelease",candidateSnapshot());ADOPTION_PROBE.arm();gate.releaseTogether();evidence.put("barrier",gate.snapshot());
            assertTrue(ADOPTION_PROBE.bothEntered.await(2,TimeUnit.SECONDS));assertTrue(ADOPTION_PROBE.firstLocked.await(2,TimeUnit.SECONDS));
            var pids=ADOPTION_PROBE.backends();int firstPid=pids.get(ADOPTION_PROBE.firstActor());
            assertNotEquals(pids.get("A"),pids.get("B"));
            waitUntil(()->!blockingAdoptionRows(pids.get("A"),pids.get("B")).isEmpty(),2);
            var lockRows=blockingAdoptionRows(pids.get("A"),pids.get("B"));assertFalse(lockRows.isEmpty());assertTrue(lockRows.stream().anyMatch(row->Arrays.stream(row.get("blocking_pids").toString().replace("{","").replace("}","").split(",")).anyMatch(pid->pid.trim().equals(Integer.toString(firstPid)))));
            evidence.put("backendPids",pids);evidence.put("firstProjectLocker",ADOPTION_PROBE.firstActor());evidence.put("actualDbLockWait",lockRows);ADOPTION_PROBE.releaseLock();
            waitUntil(()->aProxy.adoptDisposition.get()!=null && bProxy.adoptDisposition.get()!=null,20);ADOPTION_PROBE.close();
            evidence.put("aDisposition",aProxy.adoptDisposition.get());evidence.put("bDisposition",bProxy.adoptDisposition.get());
            assertEquals(Set.of("ACCEPTED","ALREADY_COMPLETED"),Set.of(aProxy.adoptDisposition.get(),bProxy.adoptDisposition.get()));
            assertEquals(1L,jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class));assertEquals(3L,jdbcTemplate.queryForObject("SELECT count(*) FROM task_attempt",Long.class));
            evidence.put("afterAdoptBeforeStop",candidateSnapshot());assertTrue(jdbcTemplate.queryForObject("SELECT stop_requested_at IS NOT NULL AND stop_confirmed_at IS NULL FROM task_attempt WHERE id=?",Boolean.class,cAttempt));assertFalse(WorkerRestartSafety.renderStopped(cRender,cStarted));
            cProxy.pauseHeartbeats(false);waitUntil(()->jdbcTemplate.queryForObject("SELECT stop_confirmed_at IS NOT NULL AND execution_stopped_at IS NOT NULL FROM task_attempt WHERE id=?",Boolean.class,cAttempt),30);
            assertTrue(WorkerRestartSafety.renderStopped(cRender,cStarted));assertTrue(cProxy.cancelResponses.get()>0);assertTrue(cProxy.interruptedReports.get()>0);waitUntil(()->jdbcTemplate.queryForObject("SELECT available_slots FROM worker WHERE id=?",Integer.class,cWorker)==1,15);
            long winnerAttempt=jdbcTemplate.queryForObject("SELECT attempt_id FROM render_output",Long.class);WaitingCandidate winner=winnerAttempt==a.attemptId()?a:b,loser=winner==a?b:a;
            assertEquals(cAttempt,jdbcTemplate.queryForObject("SELECT current_attempt_id FROM task WHERE job_id=?",Long.class,jobId));assertEquals("COMPLETED",jdbcTemplate.queryForObject("SELECT status FROM job WHERE id=?",String.class,jobId));
            var stableOutput=completedSnapshot();var stableTransfers=jdbcTemplate.queryForList("SELECT id,version_id,state,row_version,updated_at FROM result_transfer ORDER BY id");
            for(WaitingCandidate source:List.of(winner,loser)){
                assertEquals(source.lease(),jdbcTemplate.queryForObject("SELECT lease_expires_at FROM task_attempt WHERE id=?",Timestamp.class,source.attemptId()));assertEquals("EXPIRED",jdbcTemplate.queryForObject("SELECT status FROM task_attempt WHERE id=?",String.class,source.attemptId()));
                var transfer=jdbcTemplate.queryForMap("SELECT id,bucket,object_key,version_id,state FROM result_transfer WHERE attempt_id=?",source.attemptId());assertEquals("VERIFIED",transfer.get("state"));
                var replay=HTTP.send(HttpRequest.newBuilder(URI.create(base+"/api/v1/internal/attempts/"+source.attemptId()+"/result-transfers/"+transfer.get("id")+"/adopt")).header("Authorization","Bearer temporary-internal-token").header("X-Recovery-Secret",source.journal().path("task").path("recoverySecret").asString()).POST(HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.ofString());assertEquals(200,replay.statusCode());String decision=MAPPER.readTree(replay.body()).path("status").asString();assertEquals(source==winner?"ACCEPTED":"ALREADY_COMPLETED",decision);
                byte[] bytes=fixtureClient.getObjectAsBytes(r->r.bucket((String)transfer.get("bucket")).key((String)transfer.get("object_key")).versionId((String)transfer.get("version_id"))).asByteArray();assertEquals(source.journal().path("sha256").asString(),HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
                evidence.put(source==winner?"winnerReplay":"loserReplay",Map.of("http",replay.statusCode(),"decision",decision,"attemptId",source.attemptId(),"transferId",transfer.get("id"),"versionId",transfer.get("version_id"),"sha256",source.journal().path("sha256").asString()));
            }
            assertEquals(stableOutput,completedSnapshot());assertEquals(stableTransfers,jdbcTemplate.queryForList("SELECT id,version_id,state,row_version,updated_at FROM result_transfer ORDER BY id"));assertEquals(0L,jdbcTemplate.queryForObject("SELECT count(*) FROM held_result_transfer",Long.class));
            var read=HTTP.send(HttpRequest.newBuilder(URI.create(base+"/api/v1/jobs/"+jobId+"/outputs/1/download")).GET().build(),HttpResponse.BodyHandlers.ofByteArray());assertEquals(200,read.statusCode());String sha=winner.journal().path("sha256").asString();assertEquals(sha,HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(read.body())));
            evidence.put("readerSha256",sha);evidence.put("cCancelResponses",cProxy.cancelResponses.get());evidence.put("cInterruptedReports",cProxy.interruptedReports.get());evidence.put("final",candidateSnapshot());evidence.put("outcome","PASS");
        }catch(Exception | Error failure){evidence.put("outcome","FAIL");evidence.put("failureType",failure.getClass().getSimpleName());throw failure;}
        finally{
            ADOPTION_PROBE.close();if(observedBarrier[0]!=null)evidence.put("finalBarrier",observedBarrier[0].snapshot());for(int i=0;i<proxies.length;i++)if(proxies[i]!=null)evidence.put("gateway"+i,proxies[i].events());
            evidence.put("beforeCleanup",candidateSnapshot());evidence.put("aReceipts",WorkerS3Evidence.receiptStages(live.work()));evidence.put("bReceipts",WorkerS3Evidence.receiptStages(bWork));evidence.put("cReceipts",WorkerS3Evidence.receiptStages(cWork));
            for(Process process:new Process[]{first,second,third})if(process!=null && process.isAlive()){process.destroyForcibly();assertTrue(process.waitFor(10,TimeUnit.SECONDS));}
            evidence.put("finished",Instant.now().toString());OBSERVED.put("competingCandidates",evidence);
        }
    }
    private void preflightBeforeRender(Path work,CandidateRaceProxy proxy,Map<String,Object> evidence,String actor) throws Exception {
        assertTrue(proxy.startReached.await(90,TimeUnit.SECONDS),"실제 렌더 시작 전 입력 검사 경계가 필요합니다.");
        List<Path> blendFiles;
        try(var paths=Files.walk(work,6)){blendFiles=paths.filter(path->path.getFileName().toString().equals("main.blend")).toList();}
        assertEquals(1,blendFiles.size());
        var check=checkedBlendInput(Path.of(System.getenv("TEST_RUN_ROOT")),blendFiles.getFirst());evidence.put("blendPreflight"+actor,check);
        assertTrue((Boolean)check.get("legacyWindowsLengthAllowed"),"TEST Blender 입력 경로가 안전 길이 검사를 통과하지 못했습니다.");
        proxy.startRelease.countDown();
    }
    static boolean legacyWindowsBlendLengthAllowed(int characters){return characters>0 && characters<260;}
    static Map<String,Object> checkedBlendInput(Path root,Path input) throws Exception {
        if(Files.isSymbolicLink(input) || !Files.isRegularFile(input) || !Files.isReadable(input) || !input.toRealPath().startsWith(root.toRealPath()))throw new IOException("자기 실행 루트의 읽기 가능한 입력 파일이 필요합니다.");
        long size=Files.size(input);if(size>16L*1024*1024)throw new IOException("TEST 입력 크기 상한을 초과했습니다.");
        String sha;
        try(var stream=Files.newInputStream(input)){sha=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(stream.readAllBytes()));}
        int characters=input.toAbsolutePath().normalize().toString().length();
        return Map.of("pathCharacters",characters,"exists",true,"readable",true,"openedSuccessfully",true,"blendBytes",size,"blendSha256",sha,"legacyWindowsLengthAllowed",legacyWindowsBlendLengthAllowed(characters),"checkedAt",Instant.now().toString());
    }
    private WaitingCandidate awaitCandidateExpiry(Process worker,Path work,CandidateRaceProxy proxy,Map<String,Object> evidence,String actor) throws Exception {
        assertTrue(proxy.candidateReached.await(90,TimeUnit.SECONDS));Path file=pendingPng(work);var journal=MAPPER.readTree(file.getParent().getParent().resolve("submission.json").toFile());
        long attempt=journal.path("task").path("attemptId").longValue(),render=journal.path("processId").longValue();Instant started=Instant.parse(journal.path("processStartedAt").asString());
        assertEquals("PENDING",journal.path("phase").asString());assertTrue(WorkerRestartSafety.renderStopped(render,started));assertTrue(jdbcTemplate.queryForObject("SELECT execution_stopped_at IS NOT NULL FROM task_attempt WHERE id=?",Boolean.class,attempt));
        assertEquals(journal.path("sha256").asString(),HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))));
        var lease=jdbcTemplate.queryForObject("SELECT lease_expires_at FROM task_attempt WHERE id=?",Timestamp.class,attempt);
        var row=new LinkedHashMap<String,Object>();row.put("workerPid",worker.pid());row.put("workerId",journal.path("workerId").longValue());row.put("attemptId",attempt);row.put("renderPid",render);row.put("renderStarted",started.toString());row.put("renderStopped",true);row.put("lease",lease.toInstant().toString());row.put("sha256",journal.path("sha256").asString());row.put("executionRound",journal.path("task").path("executionRound").intValue());row.put("fingerprint",journal.path("task").path("inputFingerprint").asString());evidence.put("source"+actor,row);
        waitUntil(()->"EXPIRED".equals(jdbcTemplate.queryForObject("SELECT status FROM task_attempt WHERE id=?",String.class,attempt)),80);row.put("expiredObserved",Instant.now().toString());row.put("afterExpiry",candidateSnapshot());
        var expiredLease=jdbcTemplate.queryForObject("SELECT lease_expires_at FROM task_attempt WHERE id=?",Timestamp.class,attempt);row.put("expiredLease",expiredLease.toInstant().toString());
        return new WaitingCandidate(attempt,journal.path("workerId").longValue(),journal,file,expiredLease);
    }
    private ProcessBuilder otherWorker(LiveWorker live,Path work,String url,String name){
        var builder=new ProcessBuilder(live.builder().command()).redirectErrorStream(true).redirectOutput(live.root().resolve("private-"+name+".log").toFile());builder.environment().putAll(live.builder().environment());builder.environment().put("WORKER_WORK_DIRECTORY",work.toString());builder.environment().put("WORKER_NAME",name);builder.environment().put("SERVER_URL",url);return builder;
    }
    private List<Map<String,Object>> blockingAdoptionRows(int a,int b){
        return jdbcTemplate.queryForList("SELECT pid,wait_event_type,wait_event,pg_blocking_pids(pid)::text AS blocking_pids FROM pg_stat_activity WHERE pid IN (?,?) AND wait_event_type='Lock' AND cardinality(pg_blocking_pids(pid))>0",a,b);
    }
    private JsonNode liveJournal(Path work) throws IOException {
        Path root=work.resolve("result-recovery");if(!Files.isDirectory(root))return null;
        try(var rows=Files.list(root)){for(Path directory:rows.toList()){Path file=directory.resolve("submission.json");if(Files.isRegularFile(file)){var node=MAPPER.readTree(file.toFile());if(node.path("processId").isNumber() && node.path("phase").asString().equals("RENDERING"))return node;}}}return null;
    }
    private CandidateRenderEvidence.State activeReplacement(Path work,long attemptId,long pid,Instant started) throws IOException {
        var row=jdbcTemplate.queryForMap("SELECT status,started_at,finished_at,execution_stopped_at FROM task_attempt WHERE id=?",attemptId);
        JsonNode journal=liveJournal(work);
        boolean sameLive=false,result=false;
        String phase=null;
        if(journal!=null){
            phase=journal.path("phase").asString();
            boolean sameJournal=journal.path("processId").longValue()==pid && journal.path("processStartedAt").asString().equals(started.toString())
                    && journal.path("task").path("attemptId").longValue()==attemptId;
            ProcessHandle handle=ProcessHandle.of(pid).orElse(null);
            sameLive=sameJournal && handle!=null && handle.isAlive() && handle.info().startInstant().filter(started::equals).isPresent();
            Path directory=work.resolve("result-recovery").resolve(journal.path("directoryName").asString()).normalize();
            assertTrue(directory.startsWith(work.resolve("result-recovery").toAbsolutePath().normalize()));
            result=Files.exists(directory.resolve("execution.json"));
        }
        boolean terminal=!"RUNNING".equals(jdbcTemplate.queryForObject("SELECT status FROM task WHERE job_id=?",String.class,jobId));
        boolean output=jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class)>0;
        return new CandidateRenderEvidence.State((String)row.get("status"),row.get("started_at")!=null,row.get("finished_at")!=null,row.get("execution_stopped_at")!=null,phase,sameLive,result,terminal,output);
    }
    private Map<String,Object> candidateSnapshot(){
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("jobs",jdbcTemplate.queryForList("SELECT id,status,finished_at FROM job"));
        result.put("attempts",jdbcTemplate.queryForList("SELECT id,worker_id,status,execution_round,started_at,finished_at,lease_expires_at,stop_requested_at,stop_confirmed_at,execution_stopped_at,failure_reason FROM task_attempt ORDER BY id"));
        result.put("tasks",jdbcTemplate.queryForList("SELECT id,status,current_attempt_id,execution_round,retry_count FROM task"));result.put("outputs",jdbcTemplate.queryForList("SELECT id,attempt_id,storage_backend,storage_version_id,sha256 FROM render_output"));
        result.put("workers",jdbcTemplate.queryForList("SELECT id,status,available_slots FROM worker"));result.put("transfers",jdbcTemplate.queryForList("SELECT id,purpose,state,version_id,row_version FROM result_transfer"));return result;
    }
    private void waitUntil(BooleanSupplier condition,int seconds) throws Exception {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(seconds);while(!condition.getAsBoolean() && System.nanoTime()<end)Thread.sleep(30);assertTrue(condition.getAsBoolean(),"검증 조건 대기 상한 초과");
    }
    private Path pendingPng(Path work) throws IOException {
        try(var files=Files.walk(work.resolve("result-recovery"),3)){var matches=files.filter(path->path.getFileName().toString().equals("result.png")).toList();assertEquals(1,matches.size());return matches.getFirst();}
    }
    private List<Map<String,Object>> completedSnapshot(){
        var rows=jdbcTemplate.queryForList("SELECT o.id AS output_id,o.storage_version_id,o.sha256,o.created_at,t.updated_at,a.finished_at,j.finished_at AS job_finished,rt.row_version FROM render_output o JOIN task t ON t.id=o.task_id JOIN task_attempt a ON a.id=o.attempt_id JOIN job j ON j.id=t.job_id JOIN result_transfer rt ON rt.id=o.result_transfer_id WHERE j.id=?",jobId);
        for(var row:rows)row.replaceAll((key,value)->value instanceof Timestamp time?time.toInstant().toString():value);return rows;
    }

    private record LiveWorker(Path root,Path work,ProcessBuilder builder,long fixturePid) {}
    private LiveWorker prepareLiveWorker() throws Exception {
        String blender=System.getenv("BLENDER_EXECUTABLE"),classpath=System.getenv("TEST_WORKER_CLASSPATH");
        assertNotNull(blender);assertNotNull(classpath);
        var settings=context.getBean(RenderGridProperties.class);
        Path root=Files.createTempDirectory(settings.projectsDirectory().getParent(),"worker-s3-live-");
        Path script=root.resolve("fixture.py"),blend=root.resolve("main.blend"),fixtureLog=root.resolve("private-fixture.log");
        Files.writeString(script,"""
                import bpy, sys
                bpy.ops.wm.read_factory_settings(use_empty=True)
                for brush in list(bpy.data.brushes): bpy.data.brushes.remove(brush)
                for library in list(bpy.data.libraries): bpy.data.libraries.remove(library)
                scene=bpy.context.scene
                bpy.ops.mesh.primitive_cube_add()
                bpy.ops.object.camera_add(location=(0,0,5))
                scene.camera=bpy.context.object
                bpy.ops.object.light_add(type='AREA',location=(0,0,4))
                bpy.context.object.data.energy=100
                scene.render.engine='CYCLES'
                scene.cycles.device='CPU'
                scene.cycles.samples=1000000 if "TEST_WORKER_COMPETING_CANDIDATES" in __import__("os").environ else 1024 if "TEST_WORKER_CANDIDATE_RACE" in __import__("os").environ else 1
                if "TEST_WORKER_COMPETING_CANDIDATES" in __import__("os").environ:
                    scene.cycles.time_limit=12
                    scene.cycles.use_adaptive_sampling=False
                scene.render.resolution_x=256 if "TEST_WORKER_CANDIDATE_RACE" in __import__("os").environ else 24
                scene.render.resolution_y=256 if "TEST_WORKER_CANDIDATE_RACE" in __import__("os").environ else 20
                scene.render.resolution_percentage=100
                scene.render.threads_mode='FIXED'
                scene.render.threads=1
                scene.render.image_settings.file_format='PNG'
                assert not bpy.utils.blend_paths(absolute=False,packed=False), '검증 입력은 외부 참조를 포함할 수 없습니다.'
                if __import__("os").environ.get("TEST_WORKER_MULTIPART_E2E")=="true":
                    scene.cycles.use_adaptive_sampling=False
                    scene.render.resolution_x=512;scene.render.resolution_y=512
                    layer=scene.view_layers[0];layer.name='Fixture'
                    layer.use_pass_z=True;layer.use_pass_normal=True
                    aov=layer.aovs.add();aov.name='Energy';aov.type='VALUE'
                    material=bpy.data.materials.new('FixtureMaterial');material.use_nodes=True
                    bpy.data.objects['Cube'].data.materials.append(material)
                    output=material.node_tree.nodes.new('ShaderNodeOutputAOV');output.name='Energy'
                    value=material.node_tree.nodes.new('ShaderNodeValue');value.outputs[0].default_value=.5
                    material.node_tree.links.new(value.outputs[0],output.inputs['Value'])
                    scene.render.image_settings.media_type='MULTI_LAYER_IMAGE'
                    scene.render.image_settings.file_format='OPEN_EXR_MULTILAYER'
                    scene.render.image_settings.color_mode='RGBA';scene.render.image_settings.color_depth='32'
                    scene.render.image_settings.exr_codec='NONE'
                bpy.ops.wm.save_as_mainfile(filepath=sys.argv[-1])
                """);
        Process fixture=new ProcessBuilder(blender,"--background","--factory-startup","--disable-autoexec","--python-exit-code","20","--python",script.toString(),"--",blend.toString())
                .redirectErrorStream(true).redirectOutput(fixtureLog.toFile()).start();
        try{assertTrue(fixture.waitFor(60,TimeUnit.SECONDS));assertEquals(0,fixture.exitValue());}
        finally{if(fixture.isAlive()){fixture.destroyForcibly();fixture.waitFor();}}
        assertTrue(Files.size(blend)<16L*1024*1024);
        Path archive=settings.projectsDirectory().resolve("owned-worker/archive.zip");Files.createDirectories(archive.getParent());
        try(var zip=new ZipOutputStream(Files.newOutputStream(archive))){zip.putNextEntry(new ZipEntry("main.blend"));Files.copy(blend,zip);zip.closeEntry();}
        jdbcTemplate.update("UPDATE project SET archive_path='owned-worker/archive.zip' WHERE id=(SELECT project_id FROM job WHERE id=?)",jobId);
        Path work=root.resolve("worker");Files.createDirectories(work);
        var builder=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java.exe").toString(),"-cp",classpath,"io.rendergrid.worker.WorkerApplication")
                .redirectErrorStream(true).redirectOutput(root.resolve("private-worker.log").toFile());
        builder.environment().putAll(Map.of("WORKER_NAME","owned-s3-e2e","WORKER_WORK_DIRECTORY",work.toString(),"SERVER_URL",base,
                "BLENDER_EXECUTABLE",blender,"INTERNAL_API_TOKEN","temporary-internal-token","WORKER_HEARTBEAT_INTERVAL_SECONDS","1",
                "WORKER_CLAIM_INTERVAL_MILLIS","200","WORKER_S3_DIRECT_TEST_ENABLED","true","JAVA_TOOL_OPTIONS","-XX:ActiveProcessorCount=1 -Xmx256m"));
        if("true".equals(System.getenv("TEST_WORKER_MULTIPART_E2E"))){
            builder.environment().keySet().removeIf(key->key.startsWith("TEST_S3_")||key.startsWith("AWS_")||key.startsWith("TEST_DB_"));
            assertTrue(Files.isReadable(blend));assertTrue(blend.toAbsolutePath().toString().length()<220);
            builder.environment().putAll(Map.of("WORKER_S3_MULTIPART_TEST_ENABLED","true","WORKER_S3_MULTIPART_THRESHOLD_BYTES","1048576","WORKER_S3_MULTIPART_PART_BYTES","5242880"));
        }
        return new LiveWorker(root,work,builder,fixture.pid());
    }

    @ParameterizedTest
    @ValueSource(strings = {"job", "project", "before", "after"})
    @EnabledIfEnvironmentVariable(named = "TEST_READER_EXR", matches = "true")
    void realReaderExrPinnedPreview(String boundary) throws Exception {
        Path directory = Files.createDirectory(Path.of(System.getenv("TEST_RUN_ROOT")).resolve(boundary));
        Path script = directory.resolve("fixture.py");
        try (var input = getClass().getResourceAsStream("/output/create_fixture.py")) { Files.copy(input, script); }
        Process process = new ProcessBuilder(System.getenv("BLENDER_EXECUTABLE"), "--background", "--factory-startup",
                "--disable-autoexec", "--python-exit-code", "20", "--python", script.toString(), "--", directory.toString())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        try {
            assertTrue(process.waitFor(90, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue());
        } finally { if (process.isAlive()) process.destroyForcibly().waitFor(); }
        byte[] exr = Files.readAllBytes(directory.resolve("OPEN_EXR_MULTILAYER-ZIP.exr"));
        var request = new ResultTransferPutRequest(ResultTransfer.Purpose.NORMAL, claim.inputFingerprint(),
                claim.executionRound(), "EXR", exr.length, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(exr)));
        var response = post(request, null, workerId, claim.recoverySecret());
        assertEquals(200, response.statusCode());
        var authorization = MAPPER.readValue(response.body(), ResultTransferPutResponse.class);
        var uploaded = signedPut(authorization, exr, "", "");
        assertEquals(200, uploaded.statusCode());
        String version = uploaded.headers().firstValue("x-amz-version-id").orElseThrow();
        assertEquals(200, verifyPut(authorization.transferId(), version).statusCode());
        assertEquals(200, finalizePut(authorization.transferId(), workerId).statusCode());
        var locator = context.getBean(RenderOutputRepository.class).findByTaskId(claim.taskId()).orElseThrow().locator();
        String checksum = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(png));
        var newer = fixtureClient.putObject(b -> b.bucket(locator.bucket()).key(locator.objectKey())
                .checksumSHA256(checksum),
                RequestBody.fromBytes(png));
        assertNotEquals(version, newer.versionId());
        String path = "/api/v1/jobs/" + jobId + "/outputs/1/preview";
        var get = HttpRequest.newBuilder(URI.create(base + path)).GET().build();
        var first = HTTP.send(get, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, first.statusCode());
        assertNotNull(ImageIO.read(new ByteArrayInputStream(first.body())));
        assertEquals("no-store", first.headers().firstValue("Cache-Control").orElseThrow());
        assertArrayEquals(first.body(), HTTP.send(get, HttpResponse.BodyHandlers.ofByteArray()).body());
        verify(gateway, times(1)).getVersion(locator.bucket(), locator.objectKey(), version);
        var settings = (MapPropertySource) context.getEnvironment().getPropertySources().get("put-test");
        Map<String, Object> readOnlySettings = new LinkedHashMap<>(settings.getSource());
        readOnlySettings.put("rendergrid.s3-put.test-enabled", "false");
        readOnlySettings.remove("rendergrid.s3-put.url-ttl");
        readOnlySettings.remove("rendergrid.s3-put.max-file-size");
        try (var readOnly = new SpringApplicationBuilder(ServerApplication.class).profiles("s3-direct-test")
                .web(WebApplicationType.SERVLET).initializers(app -> app.getEnvironment().getPropertySources()
                        .addFirst(new MapPropertySource("read-only-exr", readOnlySettings))).run()) {
            String address = "http://127.0.0.1:" + ((WebServerApplicationContext) readOnly).getWebServer().getPort();
            var retained = HTTP.send(HttpRequest.newBuilder(URI.create(address + path)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, retained.statusCode());
            assertArrayEquals(first.body(), retained.body());
        }
        Path attemptRoot = context.getBean(OutputStorage.class).file(claim.attemptId()).getParent();
        var cache = context.getBean(PreviewRaceCache.class);
        Path target;
        try (var files = Files.list(attemptRoot.resolve("previews/v1/s3"))) {
            target = files.findFirst().orElseThrow();
        }
        cache.delete(target);
        var reached = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var firstBytes = new AtomicInteger();
        if (boundary.equals("job") || boundary.equals("project")) {
            doAnswer(invocation -> {
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                @SuppressWarnings("unchecked")
                var real = (ResponseInputStream<GetObjectResponse>) invocation.callRealMethod();
                return new ResponseInputStream<>(real.response(), new FilterInputStream(real) {
                    @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                        int count = super.read(bytes, offset, Math.min(8192, length));
                        if (count > 0 && firstBytes.compareAndSet(0, count)) {
                            reached.countDown();
                            try { assertTrue(release.await(30, TimeUnit.SECONDS)); }
                            catch (InterruptedException failure) {
                                Thread.currentThread().interrupt();
                                throw new IOException("본문 대기 중단", failure);
                            }
                        }
                        return count;
                    }
                });
            }).when(gateway).getVersion(locator.bucket(), locator.objectKey(), version);
        } else cache.arm(boundary, reached, release);
        var racing = HTTP.sendAsync(get, HttpResponse.BodyHandlers.discarding());
        var jobs = context.getBean(JobDeletionService.class);
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
            while (!reached.await(100, TimeUnit.MILLISECONDS)) {
                if (racing.isDone()) fail("경합 이전에 미리보기 요청 종료 " + racing.get().statusCode());
                assertTrue(System.nanoTime() < deadline, "경합 지점 대기 시간 초과");
            }
            if (boundary.equals("before")) assertFalse(Files.exists(target));
            if (boundary.equals("after")) {
                assertTrue(Files.exists(target));
                // 게시 예약 중에는 삭제 목록을 보존하고 응답 종료 후 재시도한다.
                assertThrows(IOException.class, () -> jobs.delete(jobId));
            } else if (boundary.equals("job")) {
                jobs.delete(jobId);
            } else {
                long projectId = context.getBean(JobRepository.class).findProjectId(jobId).orElseThrow();
                var deletion = context.getBean(ProjectDeletionService.class);
                assertTrue(deletion.request(projectId));
                deletion.progress(projectId);
            }
        } finally { release.countDown(); }
        assertEquals(404, racing.get(45, TimeUnit.SECONDS).statusCode());
        if (boundary.equals("after")) jobs.cleanupFiles(jobId);
        assertEquals(404, HTTP.send(get, HttpResponse.BodyHandlers.discarding()).statusCode());
        assertFalse(Files.exists(attemptRoot));
        OBSERVED.put("exrRace_" + boundary, Map.of("firstBytes", firstBytes.get(), "status", 404,
                "attemptRemoved", true, "uploadOff", 200));
        OBSERVED.put("exrPreview", Map.of("sourceBytes", exr.length, "pngBytes", first.body().length,
                "version", version, "latest", newer.versionId(), "requests", 2, "gets", 1));
    }

    // measure_large_exr.py가 만든 일회용 실행만 허용한다. 저장소와 DB 준비보다 먼저 검사한다.
    private static Path largeRoot;

    static Path claimLargeRun(Path data, Map<String, String> env) throws IOException {
        String id = env.getOrDefault("READER_RUN", "");
        String size = env.getOrDefault("LARGE_EXR_MIB", "");
        String nonce = env.getOrDefault("EXR_OWNER", "");
        if (!id.matches("[a-f0-9]{32}") || !size.matches("8|512|1024") || !nonce.matches("[a-f0-9]{32}"))
            throw new IOException("전용 측정 도구로 실행해야 합니다.");
        Path root = data.toAbsolutePath().normalize().resolve("reader-" + id);
        Path owner = root.resolve("owner");
        Path source = root.resolve("input.exr");
        if (!root.toString().equalsIgnoreCase(env.get("TEST_RUN_ROOT"))
                || !root.resolve("observed.json").toString().equalsIgnoreCase(env.get("TEST_PUT_EVIDENCE"))
                || !("reader-" + id).equals(env.get("TEST_S3_BUCKET"))
                || !env.getOrDefault("TEST_S3_ENDPOINT", "").matches("http://127[.]0[.]0[.]1:[0-9]+")
                || !env.getOrDefault("TEST_DB_URL", "").matches("jdbc:postgresql://127[.]0[.]0[.]1:[0-9]+/rendergrid")
                || !root.toRealPath().equals(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(owner, LinkOption.NOFOLLOW_LINKS) || Files.size(owner) != 32
                || !nonce.equals(Files.readString(owner))
                || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) || !source.toRealPath().equals(source)
                || Files.size(source) != (Long.parseLong(size) << 20))
            throw new IOException("측정 경로 또는 소유권 불일치");
        try (var entries = Files.list(root)) {
            if (entries.anyMatch(p -> !List.of("owner", "input.exr", "credentials.json", "private-gradle.log")
                    .contains(p.getFileName().toString()) || !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)))
                throw new IOException("기존 파일이 있는 실행 경로입니다.");
        }
        Files.createFile(root.resolve("claimed"));
        return root;
    }

    static void checkStop(Path root) throws IOException {
        if (!Files.notExists(root.resolve("STOP"), LinkOption.NOFOLLOW_LINKS))
            throw new IOException("측정 중단 요청");
    }

    // 실행 중인 호출에만 인터럽트를 보낸다. 감시 종료 후 요청 스레드를 풀에 반환한다.
    static void watched(Path root, Interruptible action) throws Exception {
        checkStop(root);
        Thread target = Thread.currentThread();
        try (var scheduler = Executors.newSingleThreadScheduledExecutor()) {
            var watch = scheduler.scheduleWithFixedDelay(() -> {
                if (!Files.notExists(root.resolve("STOP"), LinkOption.NOFOLLOW_LINKS)) target.interrupt();
            }, 0, 100, TimeUnit.MILLISECONDS);
            try { action.run(); }
            finally { watch.cancel(false); }
        }
        checkStop(root);
    }

    interface Interruptible { void run() throws Exception; }

    // 원본은 읽기 전용이다. 새 핸들로 만든 복제본만 수정하고 핸들을 닫을 때 자동 회수한다.
    static FileChannel copyFixture(Path root, boolean extra) throws IOException {
        checkStop(root);
        Path temp = root.resolve("upload-" + UUID.randomUUID() + ".tmp");
        FileChannel copy = FileChannel.open(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ,
                StandardOpenOption.WRITE, StandardOpenOption.DELETE_ON_CLOSE, LinkOption.NOFOLLOW_LINKS);
        try (var original = Files.newInputStream(root.resolve("input.exr"), LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[65536];
            for (int n; (n = original.read(buffer)) != -1;) {
                checkStop(root);
                ByteBuffer block = ByteBuffer.wrap(buffer, 0, n);
                while (block.hasRemaining()) copy.write(block);
            }
            if (extra) copy.write(ByteBuffer.wrap(new byte[1]));
            return copy.position(0);
        } catch (IOException | RuntimeException | Error failure) {
            try { copy.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private static InputStream rewind(FileChannel copy, Path root) {
        try {
            checkStop(root);
            copy.position(0);
            return new FilterInputStream(Channels.newInputStream(copy)) {
                @Override public int read(byte[] b, int off, int len) throws IOException {
                    checkStop(root);
                    return super.read(b, off, len);
                }
                @Override public int read() throws IOException { checkStop(root); return super.read(); }
                @Override public void close() { /* 재시도에 사용하는 채널은 호출자가 닫는다. */ }
            };
        } catch (IOException failure) { throw new UncheckedIOException(failure); }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "LARGE_EXR_MIB", matches = "8|512|1024")
    void largePinnedExr() throws Exception {
        Path run = largeRoot;
        Path file = run.resolve("input.exr");
        long bytes = Long.parseLong(System.getenv("LARGE_EXR_MIB")) << 20;
        assertEquals(bytes, Files.size(file));
        assertTrue(Files.getFileStore(run).getUsableSpace() > (5L << 30) + bytes);
        var limits = context.getBean(S3PreviewProperties.class);
        assertEquals(Math.max(bytes, 512L << 20), limits.maxSourceSize().toBytes());
        assertEquals(120, limits.downloadTimeout().toSeconds());
        assertEquals(1, limits.maxConcurrentGenerations());
        assertEquals(2L << 30, limits.maxWorkingSize().toBytes());
        assertEquals(2L << 30, limits.maxCacheSize().toBytes());
        assertEquals(512L << 20, limits.maxPngSize().toBytes());
        Files.writeString(run.resolve("jvm.pid"), Long.toString(ProcessHandle.current().pid()), StandardOpenOption.CREATE_NEW);
        assertEquals("EXR", context.getBean(OutputStorage.class).validate(file));
        // 작은 정상 결과의 참조 관계만 사용한다. 대용량 업로드 확정 절차는 검증 범위에서 제외한다.
        Uploaded seed = uploaded(ResultTransfer.Purpose.NORMAL);
        assertEquals(200, verifyPut(seed.authorization().transferId(), seed.version()).statusCode());
        assertEquals(200, finalizePut(seed.authorization().transferId(), workerId).statusCode());
        var output = context.getBean(RenderOutputRepository.class).findByTaskId(claim.taskId()).orElseThrow();
        var locator = output.locator();
        clearInvocations(gateway);
        var get = HttpRequest.newBuilder(URI.create(base + "/api/v1/jobs/" + jobId + "/outputs/1/preview"))
                .timeout(Duration.ofSeconds(210)).GET().build();
        var cache = context.getBean(PreviewRaceCache.class);
        for (int extra = bytes == limits.maxSourceSize().toBytes() ? 1 : 0; extra >= 0; extra--) {
            byte[] hash;
            String checksum;
            var uploadedVersion = new AtomicReference<String>();
            try (var copy = copyFixture(run, extra == 1)) {
                long length = bytes + extra;
                var digest = MessageDigest.getInstance("SHA-256");
                try (var input = new DigestInputStream(rewind(copy, run), digest)) {
                    assertEquals(length, input.transferTo(OutputStream.nullOutputStream()));
                }
                hash = digest.digest();
                checksum = Base64.getEncoder().encodeToString(hash);
                long started = System.nanoTime();
                watched(run, () -> uploadedVersion.set(fixtureClient.putObject(b -> b.bucket(locator.bucket())
                        .key(locator.objectKey()).checksumSHA256(checksum),
                        RequestBody.fromContentProvider(() -> rewind(copy, run), length,
                                "application/octet-stream")).versionId()));
                OBSERVED.put("putMillis" + extra, (System.nanoTime() - started) / 1000000);
            }
            String version = uploadedVersion.get();
            assertNotNull(version);
            assertEquals(1, jdbcTemplate.update("""
                    UPDATE render_output SET file_format='EXR', file_size=?, storage_version_id=?,
                        sha256=?, storage_checksum_value=? WHERE id=?
                    """, bytes + extra, version, HexFormat.of().formatHex(hash), checksum, output.getId()));
            if (extra == 1) {
                long before = System.nanoTime();
                var rejected = HTTP.send(get, HttpResponse.BodyHandlers.discarding());
                OBSERVED.put("oversizeMillis", (System.nanoTime()-before)/1000000);
                OBSERVED.put("oversizeHttp", rejected.statusCode());
                assertEquals(503, rejected.statusCode());
                verify(gateway).headVersion(locator.bucket(), locator.objectKey(), version);
                verify(gateway, never()).getVersion(anyString(), anyString(), anyString());
                OBSERVED.put("oversizeGets", 0);
                continue;
            }
            checkStop(run);
            String latest = fixtureClient.putObject(b -> b.bucket(locator.bucket()).key(locator.objectKey())
                    .checksumSHA256(Base64.getEncoder().encodeToString(HexFormat.of().parseHex(sha))),
                    RequestBody.fromBytes(png)).versionId();
            assertNotEquals(version, latest);
            OBSERVED.put("version", version);
            OBSERVED.put("latest", latest);
            var received = new AtomicLong();
            var gets = new AtomicInteger();
            var elapsed = new AtomicLong();
            doAnswer(call -> {
                long begin = System.nanoTime();
                gets.incrementAndGet();
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
                @SuppressWarnings("unchecked")
                var real = (ResponseInputStream<GetObjectResponse>) call.callRealMethod();
                return new ResponseInputStream<>(real.response(), AbortableInputStream.create(new FilterInputStream(real) {
                    @Override public int read(byte[] buffer, int offset, int length) throws IOException {
                        checkStop(run);
                        int n = super.read(buffer, offset, length);
                        if (n > 0) received.addAndGet(n);
                        elapsed.set(System.nanoTime() - begin);
                        return n;
                    }
                }, real::abort), Duration.ZERO);
            }).when(gateway).getVersion(locator.bucket(), locator.objectKey(), version);
            Path result = run.resolve("result.png");
            Path hit = run.resolve("hit.png");
            checkStop(run);
            long begin = System.nanoTime();
            var first = HTTP.send(get, HttpResponse.BodyHandlers.ofFile(result, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE));
            OBSERVED.put("coldMillis", (System.nanoTime()-begin)/1000000);
            OBSERVED.put("http", first.statusCode());
            OBSERVED.put("received", received.get());
            OBSERVED.put("getMillis", elapsed.get()/1000000);
            OBSERVED.put("gets", gets.get());
            assertEquals(200, first.statusCode());
            assertEquals(bytes, received.get());
            assertEquals("PNG", context.getBean(OutputStorage.class).validate(result));
            OBSERVED.put("pngBytes", Files.size(result));
            begin = System.nanoTime();
            assertEquals(200, HTTP.send(get, HttpResponse.BodyHandlers.ofFile(hit, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)).statusCode());
            OBSERVED.put("hitMillis", (System.nanoTime()-begin)/1000000);
            assertEquals(-1, Files.mismatch(result, hit));
            verify(gateway, times(1)).getVersion(anyString(), anyString(), anyString());
            assertEquals(1, gets.get());
            assertEquals(0, ReflectionTestUtils.getField(cache, "active"));
            assertEquals(0L, ReflectionTestUtils.getField(cache, "working"));
            try (var entries = Files.list((Path) ReflectionTestUtils.getField(cache, "staging"))) {
                assertEquals(0, entries.count());
            }
            OBSERVED.put("released", true);
        }
    }

    @Test void realReaderPinsOriginalVersionStreamsMixedZipAndSurvivesUploadRollback() throws Exception {
        Uploaded uploaded = uploaded(ResultTransfer.Purpose.NORMAL);
        assertEquals(200,verifyPut(uploaded.authorization().transferId(),uploaded.version()).statusCode());
        assertEquals(200,finalizePut(uploaded.authorization().transferId(),workerId).statusCode());
        var output=context.getBean(RenderOutputRepository.class).findByTaskId(claim.taskId()).orElseThrow();
        String download="/api/v1/jobs/"+jobId+"/outputs/1/download";
        var original=HTTP.send(HttpRequest.newBuilder(URI.create(base+download)).GET().build(),HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200,original.statusCode());assertArrayEquals(png,original.body());
        assertEquals("none",original.headers().firstValue("Accept-Ranges").orElseThrow());
        assertEquals(416,HTTP.send(HttpRequest.newBuilder(URI.create(base+download)).header("Range","bytes=0-1").GET().build(),HttpResponse.BodyHandlers.discarding()).statusCode());
        var preview=HTTP.send(HttpRequest.newBuilder(URI.create(base+"/api/v1/jobs/"+jobId+"/outputs/1/preview")).GET().build(),HttpResponse.BodyHandlers.ofByteArray());
        assertArrayEquals(png,preview.body());assertEquals(200,preview.statusCode());
        // 새 정상 PUT은 latest만 변경하며 DB가 확정한 이전 version은 바꾸지 않는다.
        byte[] newer={9,8,7};
        String newerChecksum=Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(newer));
        var overwritten=fixtureClient.putObject(b->b.bucket(output.locator().bucket()).key(output.locator().objectKey())
                .checksumSHA256(newerChecksum),RequestBody.fromBytes(newer));
        assertNotEquals(uploaded.version(),overwritten.versionId());
        assertArrayEquals(png,HTTP.send(HttpRequest.newBuilder(URI.create(base+download)).GET().build(),HttpResponse.BodyHandlers.ofByteArray()).body());
        // 두 번째 프레임은 기존 DISK 완료 경로를 그대로 사용한다.
        jdbcTemplate.update("UPDATE job SET end_frame=2,status='PENDING',finished_at=NULL WHERE id=?",jobId);
        jdbcTemplate.update("INSERT INTO task(job_id,frame_number,status,execution_round,retry_count,created_at,updated_at) VALUES (?,2,'PENDING',1,0,now(),now())",jobId);
        context.getBean(WorkerService.class).heartbeat(workerId,new HeartbeatRequest(1,null,null,List.of()));
        var second=context.getBean(TaskAssignmentService.class).claim(workerId).orElseThrow();
        context.getBean(TaskAssignmentService.class).start(second.attemptId(),workerId);
        context.getBean(OutputService.class).upload(second.attemptId(),workerId,new ByteArrayInputStream(png));
        context.getBean(OutputService.class).complete(second.attemptId(),workerId,new CompleteOutputRequest("PNG"));
        var zip=HTTP.send(HttpRequest.newBuilder(URI.create(base+"/api/v1/jobs/"+jobId+"/outputs/download")).GET().build(),HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200,zip.statusCode());int count=0;
        try(var entries=new ZipInputStream(new ByteArrayInputStream(zip.body()))){
            ZipEntry entry;while((entry=entries.getNextEntry())!=null){count++;assertEquals("frame-"+count+".png",entry.getName());assertArrayEquals(png,entries.readAllBytes());}
        }assertEquals(2,count);
        var originalSettings=(MapPropertySource)context.getEnvironment().getPropertySources().get("put-test");
        Map<String,Object> readOnlySettings=new LinkedHashMap<>(originalSettings.getSource());readOnlySettings.put("rendergrid.s3-put.test-enabled","false");
        try(var readOnly=new SpringApplicationBuilder(ServerApplication.class).profiles("s3-direct-test").web(WebApplicationType.SERVLET)
                .initializers(app->app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("read-only-test",readOnlySettings))).run()){
            String readOnlyBase="http://127.0.0.1:"+((WebServerApplicationContext)readOnly).getWebServer().getPort();
            var retained=HTTP.send(HttpRequest.newBuilder(URI.create(readOnlyBase+download)).GET().build(),HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200,retained.statusCode());assertArrayEquals(png,retained.body());
        }
        OBSERVED.put("readerActual",Map.of("putVerifyFinalizeHttp",200,"downloadHttp",200,"previewHttp",200,"rangeHttp",416,
                "mixedZipEntries",2,"latestChangedButPinnedBytesPreserved",true,"uploadOffReadOnHttp",200,"sha256",sha,"pinnedVersion",uploaded.version()));
    }
    private void prepareCandidateSource() throws Exception {
        jdbcTemplate.update("UPDATE task_attempt SET status='EXPIRED',lease_expires_at=now()-interval '1 second',finished_at=now() WHERE id=?",claim.attemptId());
        jdbcTemplate.update("UPDATE task SET status='PENDING' WHERE id=?",claim.taskId());
        var stopped=HTTP.send(HttpRequest.newBuilder(URI.create(base+"/api/v1/internal/attempts/"+claim.attemptId()+"/candidate/stopped"))
                .header("Authorization","Bearer temporary-internal-token").header("X-Recovery-Secret",claim.recoverySecret())
                .POST(HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.discarding());
        assertEquals(204,stopped.statusCode());
    }
    private ClaimTaskResponse replacementAttempt() {
        var workers=context.getBean(WorkerService.class);long replacement=workers.register(new RegisterWorkerRequest("replacement-fixture",1,1024L));
        workers.heartbeat(replacement,new HeartbeatRequest(1,null,null,List.of()));
        var next=context.getBean(TaskAssignmentService.class).claim(replacement).orElseThrow();
        context.getBean(TaskAssignmentService.class).start(next.attemptId(),replacement);return next;
    }
    private HttpResponse<String> adoptPut(UUID id,String secret) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(base+"/api/v1/internal/attempts/"+claim.attemptId()+"/result-transfers/"+id+"/adopt"))
                .timeout(Duration.ofSeconds(10)).header("Authorization","Bearer temporary-internal-token").header("X-Recovery-Secret",secret)
                .POST(HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.ofString());
    }
    private UUID candidateVerifiedFixture() throws Exception {
        prepareCandidateSource();UUID id=authorized(ResultTransfer.Purpose.CANDIDATE).transferId();
        var repository=context.getBean(ResultTransferRepository.class);var transfer=repository.findById(id).orElseThrow();
        transfer.recordAuthorizedPutVerification("fixture-candidate-v",Base64.getEncoder().encodeToString(HexFormat.of().parseHex(sha)),Instant.now());
        repository.saveAndFlush(transfer);return id;
    }
    @Test void realCandidatePutVerifyAdoptKeepsOldLeaseAndRequestsUnconfirmedReplacementStop() throws Exception {
        prepareCandidateSource();var replacement=replacementAttempt();
        var sourceBefore=jdbcTemplate.queryForMap("SELECT status,lease_expires_at,finished_at,execution_stopped_at FROM task_attempt WHERE id=?",claim.attemptId());
        Uploaded uploaded=uploaded(ResultTransfer.Purpose.CANDIDATE);UUID id=uploaded.authorization().transferId();
        doAnswer(invocation->{assertFalse(TransactionSynchronizationManager.isActualTransactionActive());var head=(HeadObjectResponse)invocation.callRealMethod();
            var raw=new LinkedHashMap<String,Object>();raw.put("requestedVersion",invocation.getArgument(2));raw.put("responseVersion",head.versionId());
            raw.put("checksumType",head.checksumTypeAsString());raw.put("checksumSHA256",head.checksumSHA256());raw.put("size",head.contentLength());raw.put("http",head.sdkHttpResponse().statusCode());raw.put("txActive",false);OBSERVED.put("candidateActualHead",raw);return head;
        }).when(gateway).headVersion(anyString(),anyString(),anyString());
        assertEquals(200,verifyPut(id,uploaded.version()).statusCode());
        var transfers=context.getBean(ResultTransferRepository.class);var transferBefore=transfers.findById(id).orElseThrow();clearInvocations(gateway);
        var adopted=adoptPut(id,claim.recoverySecret());assertEquals(200,adopted.statusCode());assertEquals("ACCEPTED",MAPPER.readTree(adopted.body()).get("status").stringValue());
        var output=context.getBean(RenderOutputRepository.class).findByTaskId(claim.taskId()).orElseThrow();
        assertEquals(ResultStorageBackend.S3,output.getStorageBackend());assertNull(output.getStoragePath());assertEquals(id,output.getResultTransferId());
        assertEquals(uploaded.version(),output.locator().versionId());assertEquals(transferBefore.getObjectKey(),output.locator().objectKey());assertEquals(sha,output.getSha256());
        var other=context.getBean(TaskAttemptRepository.class).findById(replacement.attemptId()).orElseThrow();
        assertEquals(AttemptStatus.EXPIRED,other.getStatus());assertNotNull(other.getStopRequestedAt());assertNull(other.getStopConfirmedAt());assertNull(other.getExecutionStoppedAt());
        assertEquals("COMPLETED",jdbcTemplate.queryForObject("SELECT status FROM task WHERE id=?",String.class,claim.taskId()));
        assertEquals(replacement.attemptId(),jdbcTemplate.queryForObject("SELECT current_attempt_id FROM task WHERE id=?",Long.class,claim.taskId()));
        var taskBefore=jdbcTemplate.queryForMap("SELECT status,updated_at,current_attempt_id FROM task WHERE id=?",claim.taskId());
        var jobBefore=jdbcTemplate.queryForMap("SELECT status,finished_at FROM job WHERE id=?",jobId);assertEquals("COMPLETED",jobBefore.get("status"));
        var repeated=adoptPut(id,claim.recoverySecret());assertEquals("ACCEPTED",MAPPER.readTree(repeated.body()).get("status").stringValue());
        assertEquals(sourceBefore,jdbcTemplate.queryForMap("SELECT status,lease_expires_at,finished_at,execution_stopped_at FROM task_attempt WHERE id=?",claim.attemptId()));
        assertEquals(taskBefore,jdbcTemplate.queryForMap("SELECT status,updated_at,current_attempt_id FROM task WHERE id=?",claim.taskId()));
        assertEquals(jobBefore,jdbcTemplate.queryForMap("SELECT status,finished_at FROM job WHERE id=?",jobId));
        var after=transfers.findById(id).orElseThrow();assertEquals(transferBefore.getRowVersion(),after.getRowVersion());assertEquals(transferBefore.getUpdatedAt(),after.getUpdatedAt());
        assertEquals(output.getAdoptedAt(),context.getBean(RenderOutputRepository.class).findByTaskId(claim.taskId()).orElseThrow().getAdoptedAt());
        assertEquals("JOB_EXECUTION_STOP_PENDING",assertThrows(BusinessException.class,()->context.getBean(JobDeletionService.class).delete(jobId)).getErrorCode().getCode());
        verify(gateway,times(2)).targetFingerprint();verifyNoMoreInteractions(gateway);
        OBSERVED.put("candidateActual",Map.of("putHttp",200,"verifyHttp",200,"adoptStatus","ACCEPTED","replayStatus","ACCEPTED",
                "exactVersion",uploaded.version(),"sha256",sha,"oldLeaseAndStateUnchanged",true,"replacementStopRequested",true,"replacementStopConfirmed",false,"remoteGatewayCallsDuringAdoption",0));
    }
    @ParameterizedTest @ValueSource(strings={"secret","stopped","started","ISSUED","HELD","NORMAL","round","fingerprint","hash","cancel","project"})
    void candidateS3AdoptionRejectsOrReturnsExistingDispositionWithoutOutput(String condition) throws Exception {
        UUID id=candidateVerifiedFixture();
        switch(condition){
            case "stopped"->jdbcTemplate.update("UPDATE task_attempt SET execution_stopped_at=NULL WHERE id=?",claim.attemptId());
            case "started"->jdbcTemplate.update("UPDATE task_attempt SET started_at=NULL WHERE id=?",claim.attemptId());
            case "ISSUED"->jdbcTemplate.update("UPDATE result_transfer SET state='ISSUED',version_id=NULL,storage_checksum_algorithm=NULL,storage_checksum_type=NULL,storage_checksum_value=NULL,verification_proof=NULL WHERE id=?",id);
            case "HELD"->jdbcTemplate.update("UPDATE result_transfer SET state='HELD' WHERE id=?",id);
            case "NORMAL"->jdbcTemplate.update("UPDATE result_transfer SET purpose='NORMAL' WHERE id=?",id);
            case "round"->jdbcTemplate.update("UPDATE task SET execution_round=2 WHERE id=?",claim.taskId());
            case "fingerprint"->jdbcTemplate.update("UPDATE result_transfer SET input_fingerprint=? WHERE id=?","a".repeat(64),id);
            case "hash"->jdbcTemplate.update("UPDATE result_transfer SET worker_whole_sha256=? WHERE id=?","a".repeat(64),id);
            case "cancel"->context.getBean(TaskCancellationService.class).cancel(jobId);
            case "project"->jdbcTemplate.update("UPDATE project SET deletion_requested_at=now()");
            case "secret"->{ }
            default->throw new IllegalArgumentException("검증 조건이 없습니다.");
        }
        var response=adoptPut(id,"secret".equals(condition)?"wrong-secret":claim.recoverySecret());
        if("round".equals(condition)||"cancel".equals(condition)){
            assertEquals(200,response.statusCode());assertEquals("round".equals(condition)?"ROUND_CHANGED":"CANCELLED",MAPPER.readTree(response.body()).get("status").stringValue());
        }else assertEquals(409,response.statusCode());
        assertEquals(0L,jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class));
        OBSERVED.put("candidateDenied_"+condition,Map.of("http",response.statusCode(),"outputCount",0,"fixture",true));
    }
    @Test void candidateDifferentVersionReplayIsConflictAndExistingSuccessIsNeverReplaced() throws Exception {
        UUID id=candidateVerifiedFixture();assertEquals("ACCEPTED",MAPPER.readTree(adoptPut(id,claim.recoverySecret()).body()).get("status").stringValue());
        var repository=context.getBean(RenderOutputRepository.class);var before=repository.findByTaskId(claim.taskId()).orElseThrow();
        jdbcTemplate.update("UPDATE result_transfer SET version_id='different-fixture-version' WHERE id=?",id);
        assertEquals(409,adoptPut(id,claim.recoverySecret()).statusCode());
        assertEquals(before.locator(),repository.findByTaskId(claim.taskId()).orElseThrow().locator());
        OBSERVED.put("candidateChangedVersion","DB fixture 변경:409/기존 locator 보존");
    }
    @Test void candidateStorageFailureRollsBackStopAndAfterCommitFailureAllowsExactReplay() throws Exception {
        UUID id=candidateVerifiedFixture();var replacement=replacementAttempt();
        jdbcTemplate.execute("CREATE FUNCTION reject_candidate_s3() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION '검증용 후보 저장 실패'; END $$");
        jdbcTemplate.execute("CREATE TRIGGER reject_candidate_s3 BEFORE INSERT ON render_output FOR EACH ROW EXECUTE FUNCTION reject_candidate_s3()");
        try{assertEquals(500,adoptPut(id,claim.recoverySecret()).statusCode());}
        finally{jdbcTemplate.execute("DROP TRIGGER reject_candidate_s3 ON render_output");jdbcTemplate.execute("DROP FUNCTION reject_candidate_s3()");}
        var other=context.getBean(TaskAttemptRepository.class).findById(replacement.attemptId()).orElseThrow();assertEquals(AttemptStatus.RUNNING,other.getStatus());assertNull(other.getStopRequestedAt());
        assertEquals("RUNNING",jdbcTemplate.queryForObject("SELECT status FROM task WHERE id=?",String.class,claim.taskId()));
        var transactions=new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        assertThrows(IllegalStateException.class,()->transactions.executeWithoutResult(status->{context.getBean(ResultTransferFinalizeService.class).finalizeCandidate(claim.attemptId(),id,claim.recoverySecret());
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){@Override public void afterCommit(){throw new IllegalStateException("검증용 커밋 후 응답 실패");}});
        }));
        assertEquals("ACCEPTED",MAPPER.readTree(adoptPut(id,claim.recoverySecret()).body()).get("status").stringValue());
        assertEquals(1L,jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class));
        OBSERVED.put("candidateRollbackAndResponseFixture","trigger rollback/afterCommit 예외 후 exact replay ACCEPTED; 네트워크 장애 아님");
    }
    @Test void competingCandidateAttemptsKeepFirstCommittedSuccessAndOneExactOutput() throws Exception {
        UUID first=candidateVerifiedFixture();Instant now=Instant.now();String secondSecret=RecoveryCredential.issue();
        assertEquals(43,secondSecret.length());assertTrue(RecoveryCredential.matches(secondSecret,RecoveryCredential.hash(secondSecret)));
        var secondSource=new TaskAttempt(claim.taskId(),workerId,1,2,AttemptStatus.EXPIRED,now.minusSeconds(1),now.minusSeconds(20),now.minusSeconds(10),now.minusSeconds(1),null,null);
        secondSource.initializeRecovery(RecoveryCredential.hash(secondSecret),claim.inputFingerprint());secondSource.recordPhysicalStop(now);
        context.getBean(TaskAttemptRepository.class).saveAndFlush(secondSource);
        var transfer=new ResultTransfer(UUID.randomUUID(),claim.taskId(),secondSource.getId(),1,claim.inputFingerprint(),ResultTransfer.Purpose.CANDIDATE,
                context.getBean(S3PutProperties.class).bucket(),"candidate-fixtures/"+UUID.randomUUID(),png.length,"PNG",sha,now);
        transfer.recordPutAuthorization(gateway.targetFingerprint(),now.plusSeconds(60),now);
        transfer.recordAuthorizedPutVerification("second-fixture-version",Base64.getEncoder().encodeToString(HexFormat.of().parseHex(sha)),now);
        context.getBean(ResultTransferRepository.class).saveAndFlush(transfer);
        CountDownLatch go=new CountDownLatch(1);String firstStatus,secondStatus;
        try(var executor=Executors.newFixedThreadPool(2)){
            var a=executor.submit(()->{go.await();return context.getBean(ResultTransferFinalizeService.class).finalizeCandidate(claim.attemptId(),first,claim.recoverySecret()).status();});
            var b=executor.submit(()->{go.await();return context.getBean(ResultTransferFinalizeService.class).finalizeCandidate(secondSource.getId(),transfer.getId(),secondSecret).status();});
            go.countDown();firstStatus=a.get(10,TimeUnit.SECONDS);secondStatus=b.get(10,TimeUnit.SECONDS);
        }
        assertEquals(Set.of("ACCEPTED","ALREADY_COMPLETED"),Set.of(firstStatus,secondStatus));
        var output=context.getBean(RenderOutputRepository.class).findByTaskId(claim.taskId()).orElseThrow();
        assertEquals("ACCEPTED".equals(firstStatus)?first:transfer.getId(),output.getResultTransferId());
        assertEquals(1L,jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class));
        OBSERVED.put("candidateCompetingFixtures",Map.of("first",firstStatus,"second",secondStatus,"outputCount",1,"winnerTransferMatches",true));
    }
    private HttpResponse<String> finalizePut(UUID transferId, long requestingWorker) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(base + "/api/v1/internal/attempts/" + claim.attemptId()
                + "/result-transfers/" + transferId + "/finalize")).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer temporary-internal-token").header("X-Worker-Id", Long.toString(requestingWorker))
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
    }
    private UUID verifiedFinalizeFixture() throws Exception {
        UUID id = authorized(ResultTransfer.Purpose.NORMAL).transferId();
        var repository = context.getBean(ResultTransferRepository.class); var transfer = repository.findById(id).orElseThrow();
        transfer.recordAuthorizedPutVerification("fixture-version", Base64.getEncoder().encodeToString(HexFormat.of().parseHex(sha)), Instant.now());
        repository.saveAndFlush(transfer); return id;
    }
    @Test void realPutVerifyAndNormalFinalizeCommitExactOutputAndReplayWithoutStorageIo() throws Exception {
        Uploaded uploaded = uploaded(ResultTransfer.Purpose.NORMAL); UUID id = uploaded.authorization().transferId();
        doAnswer(invocation->{
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            var head=(HeadObjectResponse)invocation.callRealMethod();var raw=new LinkedHashMap<String,Object>();
            raw.put("requestedVersion",invocation.getArgument(2));raw.put("responseVersion",head.versionId());
            raw.put("checksumType",head.checksumTypeAsString());raw.put("checksumSHA256",head.checksumSHA256());
            raw.put("size",head.contentLength());raw.put("headHttp",head.sdkHttpResponse().statusCode());raw.put("txActive",false);
            OBSERVED.put("normalFinalizeActualHead",raw);return head;
        }).when(gateway).headVersion(anyString(),anyString(),anyString());
        assertEquals(200, verifyPut(id, uploaded.version()).statusCode());
        var transfers = context.getBean(ResultTransferRepository.class); var before = transfers.findById(id).orElseThrow();
        clearInvocations(gateway);
        assertEquals(200, finalizePut(id, workerId).statusCode());
        var output = context.getBean(RenderOutputRepository.class).findByTaskId(claim.taskId()).orElseThrow();
        assertEquals(ResultStorageBackend.S3, output.getStorageBackend()); assertNull(output.getStoragePath());
        assertEquals(uploaded.version(), output.locator().versionId()); assertEquals(id, output.getResultTransferId());
        assertEquals(before.getBucket(), output.locator().bucket()); assertEquals(before.getObjectKey(), output.locator().objectKey());
        assertEquals(sha, output.getSha256()); assertEquals(before.getVerificationProof(), output.getVerificationProof());
        assertEquals("COMPLETED", jdbcTemplate.queryForObject("SELECT status FROM task WHERE id=?", String.class, claim.taskId()));
        assertEquals("COMPLETED", jdbcTemplate.queryForObject("SELECT status FROM task_attempt WHERE id=?", String.class, claim.attemptId()));
        assertEquals("COMPLETED", jdbcTemplate.queryForObject("SELECT status FROM job WHERE id=?", String.class, jobId));
        var taskBefore = jdbcTemplate.queryForMap("SELECT updated_at,current_attempt_id,execution_round FROM task WHERE id=?", claim.taskId());
        var attemptBefore = jdbcTemplate.queryForMap("SELECT finished_at,status FROM task_attempt WHERE id=?", claim.attemptId());
        jdbcTemplate.update("UPDATE task_attempt SET lease_expires_at=now()-interval '1 second' WHERE id=?", claim.attemptId());
        assertEquals(200, finalizePut(id, workerId).statusCode());
        assertEquals(taskBefore, jdbcTemplate.queryForMap("SELECT updated_at,current_attempt_id,execution_round FROM task WHERE id=?", claim.taskId()));
        assertEquals(attemptBefore, jdbcTemplate.queryForMap("SELECT finished_at,status FROM task_attempt WHERE id=?", claim.attemptId()));
        var after = transfers.findById(id).orElseThrow(); assertEquals(before.getRowVersion(), after.getRowVersion()); assertEquals(before.getUpdatedAt(), after.getUpdatedAt());
        assertEquals(1L, jdbcTemplate.queryForObject("SELECT count(*) FROM render_output", Long.class));
        verify(gateway,times(2)).targetFingerprint();verify(gateway,never()).headVersion(anyString(),anyString(),anyString());
        verify(gateway,never()).requireVersioning();verify(gateway,never()).presign(any());verifyNoMoreInteractions(gateway);
        OBSERVED.put("normalFinalizeActual", Map.of("putHttp",200,"verifyHttp",200,"finalizeHttp",200,"replayHttp",200,
                "outputId",output.getId(),"exactVersion",output.locator().versionId(),"proof",output.getVerificationProof().name(),
                "sha256",sha,"taskAttemptJobCompleted",true,"remoteGatewayCallsDuringFinalizeAndReplay",0));
        assertTrue(context.getBean(JobDeletionRepository.class).outputPaths(jobId).isEmpty());
        context.getBean(JobDeletionService.class).delete(jobId);
        assertEquals(uploaded.version(),jdbcTemplate.queryForObject("SELECT source_snapshot->'confirmed_output'->>'storage_version_id' FROM held_result_transfer WHERE transfer_id=?",String.class,id));
        assertEquals(409,finalizePut(id,workerId).statusCode());
        OBSERVED.put("normalFinalizeActualDeletion","DISK 경로 큐0/S3 출력 snapshot 보존/삭제 후 재요청409");
    }
    @ParameterizedTest @ValueSource(strings={"ISSUED","HELD","CANDIDATE","worker","round","fingerprint","current","task","attempt","lease","stop","cancel","project"})
    void normalFinalizeRejectsNonAuthoritativeFixtureWithoutCreatingOutput(String condition) throws Exception {
        UUID id = verifiedFinalizeFixture();
        switch(condition) {
            case "ISSUED" -> jdbcTemplate.update("UPDATE result_transfer SET state='ISSUED',version_id=NULL,storage_checksum_algorithm=NULL,storage_checksum_type=NULL,storage_checksum_value=NULL,verification_proof=NULL WHERE id=?",id);
            case "HELD" -> jdbcTemplate.update("UPDATE result_transfer SET state='HELD' WHERE id=?",id);
            case "CANDIDATE" -> jdbcTemplate.update("UPDATE result_transfer SET purpose='CANDIDATE' WHERE id=?",id);
            case "round" -> jdbcTemplate.update("UPDATE result_transfer SET execution_round=execution_round+1 WHERE id=?",id);
            case "fingerprint" -> jdbcTemplate.update("UPDATE result_transfer SET input_fingerprint=? WHERE id=?","a".repeat(64),id);
            case "current" -> jdbcTemplate.update("UPDATE task SET current_attempt_id=NULL WHERE id=?",claim.taskId());
            case "task" -> jdbcTemplate.update("UPDATE task SET status='PENDING' WHERE id=?",claim.taskId());
            case "attempt" -> jdbcTemplate.update("UPDATE task_attempt SET status='EXPIRED' WHERE id=?",claim.attemptId());
            case "lease" -> jdbcTemplate.update("UPDATE task_attempt SET lease_expires_at=now()-interval '1 second' WHERE id=?",claim.attemptId());
            case "stop" -> jdbcTemplate.update("UPDATE task_attempt SET stop_requested_at=now(),stop_reason='RESULT_SUPERSEDED' WHERE id=?",claim.attemptId());
            case "cancel" -> context.getBean(TaskCancellationService.class).cancel(jobId);
            case "project" -> jdbcTemplate.update("UPDATE project SET deletion_requested_at=now()");
            case "worker" -> { }
            default -> throw new IllegalArgumentException("검증 fixture 조건이 없습니다.");
        }
        assertEquals(409, finalizePut(id,"worker".equals(condition)?workerId+1000:workerId).statusCode());
        assertEquals(0L,jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class));
        OBSERVED.put("normalFinalizeDenied_"+condition,"409/출력0; DB fixture");
    }
    @Test void normalFinalizeDatabaseFailureRollsBackAndCommitResponseFailureCanReplay() throws Exception {
        UUID id=verifiedFinalizeFixture();
        jdbcTemplate.execute("CREATE FUNCTION reject_s3_output() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION '검증용 결과 저장 실패'; END $$");
        jdbcTemplate.execute("CREATE TRIGGER reject_s3_output BEFORE INSERT ON render_output FOR EACH ROW EXECUTE FUNCTION reject_s3_output()");
        try { assertEquals(500,finalizePut(id,workerId).statusCode()); }
        finally {jdbcTemplate.execute("DROP TRIGGER reject_s3_output ON render_output");jdbcTemplate.execute("DROP FUNCTION reject_s3_output()");}
        assertEquals("RUNNING",jdbcTemplate.queryForObject("SELECT status FROM task WHERE id=?",String.class,claim.taskId()));
        assertEquals("RUNNING",jdbcTemplate.queryForObject("SELECT status FROM task_attempt WHERE id=?",String.class,claim.attemptId()));
        assertEquals(0L,jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class));
        var transactions=new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        assertThrows(IllegalStateException.class,()->transactions.executeWithoutResult(status->{
            context.getBean(ResultTransferFinalizeService.class).finalizeNormal(claim.attemptId(),id,workerId);
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){@Override public void afterCommit(){throw new IllegalStateException("검증용 커밋 후 응답 실패");}});
        }));
        assertEquals(200,finalizePut(id,workerId).statusCode());
        assertEquals(1L,jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class));
        OBSERVED.put("normalFinalizeRollbackAndResponseFailure","저장 trigger rollback 후 afterCommit 예외 대역; 같은 결과 재요청200/출력1");
    }
    @Test void concurrentNormalFinalizersSerializeAndKeepOneOutput() throws Exception {
        UUID id=verifiedFinalizeFixture(); CountDownLatch firstFinished=new CountDownLatch(1),release=new CountDownLatch(1);
        var transactions=new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        try(var executor=Executors.newFixedThreadPool(2)) {
            var first=executor.submit(()->transactions.execute(status->{
                var result=context.getBean(ResultTransferFinalizeService.class).finalizeNormal(claim.attemptId(),id,workerId);
                firstFinished.countDown();try {assertTrue(release.await(10,TimeUnit.SECONDS));}catch(InterruptedException failure){Thread.currentThread().interrupt();throw new IllegalStateException("검증 대기 중단",failure);}return result;
            }));
            try {assertTrue(firstFinished.await(5,TimeUnit.SECONDS));assertJobLockedWithNowait();
                var second=executor.submit(()->finalizePut(id,workerId));release.countDown();
                assertEquals(TaskStatus.COMPLETED,first.get(10,TimeUnit.SECONDS).status());assertEquals(200,second.get(10,TimeUnit.SECONDS).statusCode());
            }finally{release.countDown();}
        }
        assertEquals(1L,jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class));
        OBSERVED.put("normalFinalizeConcurrent","2개 요청/Job NOWAIT55P03/최종 출력1");
    }
    @Test void normalFinalizeDifferentRecordedVersionCannotReplaceCompletedOutput() throws Exception {
        UUID id=verifiedFinalizeFixture(); assertEquals(200,finalizePut(id,workerId).statusCode());
        var outputs=context.getBean(RenderOutputRepository.class);var before=outputs.findByTaskId(claim.taskId()).orElseThrow();
        jdbcTemplate.update("UPDATE result_transfer SET version_id='different-fixture-version' WHERE id=?",id);
        assertEquals(409,finalizePut(id,workerId).statusCode());
        var after=outputs.findByTaskId(claim.taskId()).orElseThrow();
        assertEquals(before.getId(),after.getId());assertEquals(before.locator(),after.locator());
        OBSERVED.put("normalFinalizeChangedVersion","영속 근거 변경 DB fixture:409/기존출력 불변");
    }
    @Test void normalFinalizeLeaseBoundaryRollsBackExistingCompletionHelper() throws Exception {
        UUID id=verifiedFinalizeFixture();var transfer=context.getBean(ResultTransferRepository.class).findById(id).orElseThrow();
        Instant expiry=context.getBean(TaskAttemptRepository.class).findById(claim.attemptId()).orElseThrow().getLeaseExpiresAt();
        Clock clock=mock(Clock.class);when(clock.instant()).thenReturn(expiry.minusSeconds(1),expiry);
        var service=new OutputService(context.getBean(JobRepository.class),context.getBean(TaskRepository.class),
                context.getBean(TaskAttemptRepository.class),context.getBean(RenderOutputRepository.class),context.getBean(JobService.class),
                context.getBean(OutputStorage.class),clock,context.getBean(PlatformTransactionManager.class));
        var transactions=new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        BusinessException failure=assertThrows(BusinessException.class,()->transactions.execute(status->{
            context.getBean(ProjectRepository.class).findByIdForUpdate(context.getBean(JobRepository.class).findProjectId(jobId).orElseThrow());
            context.getBean(JobRepository.class).findByIdForUpdate(jobId);
            return service.completeVerifiedS3(claim.attemptId(),workerId,RenderOutput.verifiedS3(transfer,expiry.minusSeconds(1)));
        }));
        assertEquals("TASK_OWNERSHIP_INVALID",failure.getErrorCode().getCode());
        assertEquals("RUNNING",jdbcTemplate.queryForObject("SELECT status FROM task WHERE id=?",String.class,claim.taskId()));
        assertEquals(0L,jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class));
        OBSERVED.put("normalFinalizeFinalLeaseCheck","제어Clock: 집계 후 Lease 경계에서 전체 rollback");
    }
    @ParameterizedTest @ValueSource(strings={"cancel","delete"})
    void normalFinalizeSerializesDomainChangesUntilCommit(String operation) throws Exception {
        UUID id=verifiedFinalizeFixture();CountDownLatch finished=new CountDownLatch(1),release=new CountDownLatch(1);
        AtomicInteger blocker=new AtomicInteger();var transactions=new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        try(var executor=Executors.newFixedThreadPool(2)){
            var first=executor.submit(()->transactions.execute(status->{
                blocker.set(jdbcTemplate.queryForObject("SELECT pg_backend_pid()",Integer.class));
                var result=context.getBean(ResultTransferFinalizeService.class).finalizeNormal(claim.attemptId(),id,workerId);
                finished.countDown();try{assertTrue(release.await(10,TimeUnit.SECONDS));}catch(InterruptedException failure){Thread.currentThread().interrupt();throw new IllegalStateException("검증 대기 중단",failure);}return result;
            }));
            try{assertTrue(finished.await(5,TimeUnit.SECONDS));
                var change=executor.submit(()->{
                    if("delete".equals(operation)){context.getBean(JobDeletionService.class).delete(jobId);return "DELETED";}
                    try{context.getBean(TaskCancellationService.class).cancel(jobId);return "CANCELLED";}
                    catch(BusinessException rejected){return rejected.getErrorCode().getCode();}
                });
                assertTrue(observesBlockedBackend(blocker.get()));release.countDown();
                assertEquals(TaskStatus.COMPLETED,first.get(10,TimeUnit.SECONDS).status());
                assertEquals("delete".equals(operation)?"DELETED":"JOB_CANCEL_NOT_ALLOWED",change.get(10,TimeUnit.SECONDS));
            }finally{release.countDown();}
        }
        if("delete".equals(operation))assertEquals(1L,jdbcTemplate.queryForObject("SELECT count(*) FROM held_result_transfer WHERE transfer_id=?",Long.class,id));
        else assertEquals(1L,jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class));
        OBSERVED.put("normalFinalizeRace_"+operation,"latch/pg_blocking_pids로 확정 TX 대기 후 기존 도메인 처리 확인");
    }
    private static final String SCHEMA = "rg_put_" + UUID.randomUUID().toString().replace("-", "");
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private static ConfigurableApplicationContext context;
    private static JdbcTemplate jdbcTemplate;
    private static S3Client fixtureClient;
    private static S3PutGateway gateway;
    private static String base;
    private static byte[] png;
    private static String sha;
    private static final Map<String, Object> OBSERVED = new LinkedHashMap<>();
    private ClaimTaskResponse claim;
    private long workerId;
    private long jobId;

    private static final AtomicReference<Map<String,Object>> STATUS_QUERY_SNAPSHOT=new AtomicReference<>();
    private static final CompetingAdoptionProbe ADOPTION_PROBE=new CompetingAdoptionProbe();

    @Configuration(proxyBeanMethods = false)
    @Profile("put-authorization-test")
    static class GatewayConfiguration {
        @Bean Filter measurementStopFilter() {
            return (request, response, chain) -> {
                if (largeRoot == null || !(request instanceof HttpServletRequest http)
                        || !http.getRequestURI().endsWith("/preview")) {
                    chain.doFilter(request, response);
                    return;
                }
                try { watched(largeRoot, () -> chain.doFilter(request, response)); }
                catch (IOException | ServletException failure) { throw failure; }
                catch (Exception failure) { throw new ServletException(failure); }
            };
        }

        @Bean @Primary
        PreviewRaceCache previewRaceCache(RenderGridProperties properties, S3PreviewProperties limits) {
            return new PreviewRaceCache(properties, limits);
        }

        @Bean @Primary S3PutGateway observedGateway(S3PutProperties properties) { return spy(new S3PutGateway(properties)); }
        @Bean static BeanPostProcessor competingAdoptionProbe() {
            return new BeanPostProcessor(){
                @Override public Object postProcessAfterInitialization(Object bean,String name){
                    if(bean instanceof ResultTransferMultipartController&&"true".equals(System.getenv("TEST_WORKER_MULTIPART_STATUS_RECOVERY"))){
                        var proxy=new ProxyFactory(bean);proxy.setProxyTargetClass(true);proxy.addAdvice((MethodInterceptor)call->{
                            if(!call.getMethod().getName().equals("status"))return call.proceed();
                            String sql="SELECT row_version,updated_at,state,version_id,storage_checksum_value FROM result_transfer WHERE id=?";
                            var before=jdbcTemplate.queryForMap(sql,call.getArguments()[1]);Object response=call.proceed();var after=jdbcTemplate.queryForMap(sql,call.getArguments()[1]);assertEquals(before,after);assertFalse(TransactionSynchronizationManager.isActualTransactionActive());assertEquals(0L,jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class));
                            STATUS_QUERY_SNAPSHOT.set(Map.of("before",safeTimestamps(before),"after",safeTimestamps(after),"outputCountBeforeFinalizer",0));return response;
                        });return proxy.getProxy();
                    }
                    if("true".equals(System.getenv("TEST_WORKER_MULTIPART_E2E")))return WorkerMultipartRuntimeProbe.wrap(bean);
                    if(!(bean instanceof ProjectRepository) || !"true".equals(System.getenv("TEST_WORKER_COMPETING_CANDIDATES")))return bean;
                    var factory=new ProxyFactory(bean);
                    factory.addAdvice((MethodInterceptor) invocation->{
                        if(!invocation.getMethod().getName().equals("findByIdForUpdate"))return invocation.proceed();
                        var attributes=RequestContextHolder.getRequestAttributes();
                        String actor=attributes instanceof ServletRequestAttributes request?request.getRequest().getHeader("X-RenderGrid-Test-Actor"):null;
                        return ADOPTION_PROBE.around(actor,()->{assertTrue(TransactionSynchronizationManager.isActualTransactionActive());return jdbcTemplate.queryForObject("SELECT pg_backend_pid()",Integer.class);},invocation::proceed);
                    });return factory.getProxy();
                }
            };
        }
    }

    @BeforeAll static void start() throws Exception {
        if (System.getenv("LARGE_EXR_MIB") != null) {
            largeRoot = claimLargeRun(Path.of("../data"), System.getenv());
            checkStop(largeRoot);
        }
        String endpoint = System.getenv("TEST_S3_ENDPOINT"), access = System.getenv("TEST_S3_ACCESS_KEY"), secret = System.getenv("TEST_S3_SECRET_KEY");
        assertNotNull(endpoint, "전용 S3 endpoint가 필요합니다.");
        fixtureClient = S3Client.builder().endpointOverride(URI.create(endpoint)).region(Region.US_EAST_1).forcePathStyle(true)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(access, secret))).build();
        String bucket = System.getenv("TEST_S3_BUCKET");
        fixtureClient.createBucket(b -> b.bucket(bucket));
        fixtureClient.putBucketVersioning(b -> b.bucket(bucket).versioningConfiguration(v -> v.status(BucketVersioningStatus.ENABLED)));
        var directory = WorkerS3Evidence.applicationRoot(System.getenv("TEST_RUN_ROOT"));
        var output = new ByteArrayOutputStream(); ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB), "png", output);
        png = output.toByteArray(); sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(png));
        context = new SpringApplicationBuilder(ServerApplication.class, GatewayConfiguration.class)
                .profiles("s3-direct-test", "put-authorization-test").web(WebApplicationType.SERVLET)
                .initializers(app -> app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("put-test", Map.ofEntries(
                        Map.entry("server.address", "127.0.0.1"), Map.entry("server.port", "0"),
                        Map.entry("rendergrid.worker.api-token", "temporary-internal-token"), Map.entry("rendergrid.worker.detection-enabled", "true".equals(System.getenv("TEST_WORKER_MULTIPART_CANDIDATE_RESTART")) || System.getenv("TEST_WORKER_CANDIDATE_RACE")!=null || ("true".equals(System.getenv("TEST_WORKER_MULTIPART_REASSIGNMENT")) || "true".equals(System.getenv("TEST_WORKER_MULTIPART_ROUND_FENCING")))?"true":"false"),
                        Map.entry("spring.datasource.url", System.getenv("TEST_DB_URL")), Map.entry("spring.datasource.username", System.getenv("TEST_DB_USERNAME")),
                        Map.entry("spring.datasource.password", System.getenv("TEST_DB_PASSWORD")),
                        Map.entry("spring.datasource.hikari.schema", SCHEMA), Map.entry("spring.flyway.default-schema", SCHEMA),
                        Map.entry("spring.jpa.properties.hibernate.default_schema", SCHEMA),
                        Map.entry("rendergrid.projects-directory", directory.resolve("projects").toString()),
                        Map.entry("rendergrid.outputs-directory", directory.resolve("outputs").toString()), Map.entry("rendergrid.analysis-directory", directory.resolve("analysis").toString()),
                        Map.entry("rendergrid.s3-read.test-enabled", "true"), Map.entry("rendergrid.s3-put.test-enabled", "true"), Map.entry("rendergrid.s3-put.endpoint", endpoint),
                        Map.entry("rendergrid.s3-put.region", "us-east-1"), Map.entry("rendergrid.s3-put.bucket", bucket),
                        Map.entry("rendergrid.s3-put.access-key", access), Map.entry("rendergrid.s3-put.secret-key", secret),
                        Map.entry("rendergrid.s3-put.url-ttl", "30s"), Map.entry("rendergrid.s3-put.max-file-size",System.getenv().getOrDefault("TEST_MAX_FILE_SIZE","1024"))
                )))).run();
        jdbcTemplate = context.getBean(JdbcTemplate.class); gateway = context.getBean(S3PutGateway.class);
        base = "http://127.0.0.1:" + ((WebServerApplicationContext)context).getWebServer().getPort();
    }
    @AfterAll static void stop() {
        try {
            if (largeRoot != null) {
                Files.writeString(largeRoot.resolve("observed.json"), MAPPER.writeValueAsString(OBSERVED),
                        StandardOpenOption.CREATE_NEW);
            } else if (System.getenv("LARGE_EXR_MIB") == null && System.getenv("TEST_PUT_EVIDENCE") != null) {
                Files.writeString(Path.of(System.getenv("TEST_PUT_EVIDENCE")), MAPPER.writeValueAsString(OBSERVED),
                        StandardOpenOption.CREATE_NEW);
            }
        } catch (IOException failure) { throw new UncheckedIOException(failure); }
        finally { stopResources(); }
    }
    private static void stopResources() {
        try { if (context != null) { try { jdbcTemplate.execute("DROP SCHEMA " + SCHEMA + " CASCADE"); } finally { context.close(); } } }
        finally { if (fixtureClient != null) fixtureClient.close(); }
    }
    @BeforeEach void fixture(TestInfo testInfo) {
        if(testInfo.getTestMethod().orElseThrow().getName().equals("realWorkerMultipartStatusRejectsStaleAuthority"))Assumptions.assumeFalse(staleRecheckAborted,"이전 실패 근거를 보존하고 다음 실제 경계를 생략합니다.");
        if(testInfo.getTestMethod().orElseThrow().getName().equals("realWorkerCompetingCandidates"))Assumptions.assumeTrue("true".equals(System.getenv("TEST_WORKER_COMPETING_CANDIDATES")));
        if(testInfo.getTestMethod().orElseThrow().getName().equals("realWorkerCandidateDeletion")){
            Assumptions.assumeTrue("true".equals(System.getenv("TEST_WORKER_CANDIDATE_DELETION")));
            Assumptions.assumeFalse(candidateDeletionAborted);
        }
        if(testInfo.getTestMethod().orElseThrow().getName().equals("realWorkerCandidateRace")){
            Assumptions.assumeTrue("true".equals(System.getenv("TEST_WORKER_CANDIDATE_RACE")));
            Assumptions.assumeFalse(candidateRaceAborted);
        }
        if(testInfo.getTestMethod().orElseThrow().getName().equals("realWorkerRestartAtSinglePutBoundary"))Assumptions.assumeFalse(restartAborted,"실패 후 추가 종료 생략");
        reset(gateway);
        doAnswer(invocation -> { assertFalse(TransactionSynchronizationManager.isActualTransactionActive()); return invocation.callRealMethod(); }).when(gateway).requireVersioning();
        jdbcTemplate.execute("TRUNCATE held_result_transfer,job_deletion_file,project_deletion_file,render_output,task_attempt,task,job,project,worker CASCADE");
        long projectId = jdbcTemplate.queryForObject("INSERT INTO project(name,archive_path,created_at) VALUES ('fixture','unused/archive.zip',now()) RETURNING id", Long.class);
        jobId = jdbcTemplate.queryForObject("INSERT INTO job(project_id,blend_file_path,scene_name,start_frame,end_frame,status,created_at) VALUES (?,'main.blend','Scene',1,1,'PENDING',now()) RETURNING id", Long.class, projectId);
        jdbcTemplate.update("INSERT INTO task(job_id,frame_number,status,execution_round,retry_count,created_at,updated_at) VALUES (?,1,'PENDING',1,0,now(),now())", jobId);
        if(testInfo.getTestMethod().orElseThrow().getName().startsWith("realWorker"))return;
        var workerService = context.getBean(WorkerService.class);
        workerId = workerService.register(new RegisterWorkerRequest("fixture", 1, 1024L));
        workerService.heartbeat(workerId, new HeartbeatRequest(1, null, null, List.of()));
        claim = context.getBean(TaskAssignmentService.class).claim(workerId).orElseThrow();
        context.getBean(TaskAssignmentService.class).start(claim.attemptId(), workerId);
    }
    private ResultTransferPutRequest request(ResultTransfer.Purpose purpose) {
        return new ResultTransferPutRequest(purpose, claim.inputFingerprint(), claim.executionRound(), "PNG", png.length, sha);
    }
    private HttpResponse<String> post(ResultTransferPutRequest request, UUID transferId, Long worker, String secret) throws Exception {
        String path = "/api/v1/internal/attempts/" + claim.attemptId() + "/result-transfers" + (transferId == null ? "" : "/"+transferId+"/put-url");
        var builder = HttpRequest.newBuilder(URI.create(base+path)).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer temporary-internal-token").header("Content-Type", "application/json");
        if (worker != null) builder.header("X-Worker-Id", worker.toString());
        if (secret != null) builder.header("X-Recovery-Secret", secret);
        return HTTP.send(builder.POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(request))).build(), HttpResponse.BodyHandlers.ofString());
    }
    private ResultTransferPutResponse authorized(ResultTransfer.Purpose purpose) throws Exception {
        var response = post(request(purpose), null, workerId, claim.recoverySecret());
        assertEquals(200, response.statusCode(), "정상 허가 응답이어야 합니다.");
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        return MAPPER.readValue(response.body(), ResultTransferPutResponse.class);
    }
    @Test void normalPutHasDurableBindingAndReusesSameTransferWithoutCompletion() throws Exception {
        var response = authorized(ResultTransfer.Purpose.NORMAL);
        var repeated = authorized(ResultTransfer.Purpose.NORMAL);
        assertEquals(response.transferId(), repeated.transferId());
        var reissued = post(request(ResultTransfer.Purpose.NORMAL), response.transferId(), workerId, null);
        assertEquals(200, reissued.statusCode());
        var put = HttpRequest.newBuilder(response.uploadUrl()).timeout(Duration.ofSeconds(10));
        response.requiredHeaders().forEach((name, values) -> {
            if (!name.equalsIgnoreCase("host") && !name.equalsIgnoreCase("content-length")) values.forEach(value -> put.header(name, value));
        });
        var stored = HTTP.send(put.PUT(HttpRequest.BodyPublishers.ofByteArray(png)).build(), HttpResponse.BodyHandlers.ofString());
        var code = Pattern.compile("<Code>([A-Za-z0-9_-]{1,64})</Code>").matcher(stored.body());
        OBSERVED.put("putDiagnostic", Map.of("httpStatus", stored.statusCode(), "storageErrorCode", code.find() ? code.group(1) : "NONE_OR_UNRECOGNIZED",
                "inputBytes", png.length, "inputSha256", sha));
        assertEquals(200, stored.statusCode());
        var transfer = context.getBean(ResultTransferRepository.class).findById(response.transferId()).orElseThrow();
        assertEquals(ResultTransfer.State.ISSUED, transfer.getState()); assertEquals(ResultTransfer.UploadMode.PUT, transfer.getUploadMode());
        assertNotNull(transfer.getStorageTargetFingerprint()); assertNotNull(transfer.getUploadAuthorizedUntil());
        assertNull(transfer.getVersionId()); assertNull(transfer.getStorageChecksumValue());
        String uploadedVersion = stored.headers().firstValue("x-amz-version-id").orElseThrow();
        assertFalse(uploadedVersion.isBlank());
        assertArrayEquals(png, fixtureClient.getObjectAsBytes(b -> b.bucket(transfer.getBucket()).key(transfer.getObjectKey()).versionId(uploadedVersion)).asByteArray());
        OBSERVED.put("normalPut", Map.of("httpStatus", stored.statusCode(), "inputBytes", png.length, "inputSha256", sha,
                "responseVersionId", uploadedVersion, "diagnosticVersionGetMatches", true, "transferState", transfer.getState().name(), "productResultConfirmation", false));
        assertEquals(0L, jdbcTemplate.queryForObject("SELECT count(*) FROM render_output", Long.class));
        assertEquals("RUNNING", jdbcTemplate.queryForObject("SELECT status FROM task WHERE id=?", String.class, claim.taskId()));
        var cancellation = context.getBean(TaskCancellationService.class);
        cancellation.cancel(jobId); cancellation.confirm(claim.attemptId(), workerId);
        context.getBean(JobDeletionService.class).delete(jobId);
        var retained = jdbcTemplate.queryForMap("SELECT source_snapshot->>'upload_mode' AS mode, source_snapshot->>'storage_target_fingerprint' AS target, source_snapshot->>'upload_authorized_until' AS expires FROM held_result_transfer WHERE transfer_id=?", response.transferId());
        assertEquals("PUT", retained.get("mode")); assertEquals(transfer.getStorageTargetFingerprint(), retained.get("target"));
        assertNotNull(retained.get("expires"));
        OBSERVED.put("heldHandoffPreservesAuthorization", true);

    }
    @Test void candidateRequiresOriginalCredentialAndPhysicalStop() throws Exception {
        jdbcTemplate.update("UPDATE task_attempt SET status='EXPIRED',lease_expires_at=now()-interval '1 second' WHERE id=?", claim.attemptId());
        jdbcTemplate.update("UPDATE task SET status='PENDING' WHERE id=?", claim.taskId());
        assertEquals(409, post(request(ResultTransfer.Purpose.CANDIDATE), null, null, claim.recoverySecret()).statusCode());
        context.getBean(ResultCandidateService.class).confirmStopped(claim.attemptId(), claim.recoverySecret());
        assertEquals(409, post(request(ResultTransfer.Purpose.CANDIDATE), null, null, "wrong").statusCode());
        var response = authorized(ResultTransfer.Purpose.CANDIDATE);
        assertEquals(ResultTransfer.Purpose.CANDIDATE, context.getBean(ResultTransferRepository.class).findById(response.transferId()).orElseThrow().getPurpose());
        assertEquals("EXPIRED", jdbcTemplate.queryForObject("SELECT status FROM task_attempt WHERE id=?", String.class, claim.attemptId()));
    }
    @Test void rejectsWrongWorkerRoundFingerprintAndExpiredLease() throws Exception {
        assertEquals(409, post(request(ResultTransfer.Purpose.NORMAL), null, workerId+1, null).statusCode());
        var badRound = new ResultTransferPutRequest(ResultTransfer.Purpose.NORMAL, claim.inputFingerprint(), 2, "PNG", png.length, sha);
        assertEquals(409, post(badRound, null, workerId, null).statusCode());
        var badInput = new ResultTransferPutRequest(ResultTransfer.Purpose.NORMAL, "c".repeat(64), 1, "PNG", png.length, sha);
        assertEquals(409, post(badInput, null, workerId, null).statusCode());
        jdbcTemplate.update("UPDATE task_attempt SET lease_expires_at=now()-interval '1 second' WHERE id=?", claim.attemptId());
        assertEquals(409, post(request(ResultTransfer.Purpose.NORMAL), null, workerId, null).statusCode());
        assertEquals(0L, jdbcTemplate.queryForObject("SELECT count(*) FROM result_transfer", Long.class));
    }
    @ParameterizedTest @ValueSource(strings = {"HELD", "VERIFIED"})
    void reissueDoesNotReopenUncertainOrRecordedEvidence(String state) throws Exception {
        var response = authorized(ResultTransfer.Purpose.NORMAL);
        var repository = context.getBean(ResultTransferRepository.class);
        var transfer = repository.findById(response.transferId()).orElseThrow();
        if ("HELD".equals(state)) transfer.hold(Instant.now());
        else transfer.recordVerification("fixture-version", "SHA256", "FULL_OBJECT", "fixture-checksum", Instant.now());
        repository.saveAndFlush(transfer);
        assertEquals(409, post(request(ResultTransfer.Purpose.NORMAL), response.transferId(), workerId, null).statusCode());
        assertEquals(state, repository.findById(response.transferId()).orElseThrow().getState().name());
    }
    @ParameterizedTest @ValueSource(strings = {"cancel", "delete"})
    void rechecksAuthorityAfterExternalStorageCheck(String operation) throws Exception {
        doAnswer(invocation -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            invocation.callRealMethod();
            var cancellation = context.getBean(TaskCancellationService.class); cancellation.cancel(jobId);
            if ("delete".equals(operation)) { cancellation.confirm(claim.attemptId(), workerId); context.getBean(JobDeletionService.class).delete(jobId); }
            return null;
        }).when(gateway).requireVersioning();
        assertEquals(409, post(request(ResultTransfer.Purpose.NORMAL), null, workerId, null).statusCode());
        verify(gateway, never()).presign(any());
        assertEquals(0L, jdbcTemplate.queryForObject("SELECT count(*) FROM result_transfer", Long.class));
    }
    @Test void unavailableStorageCreatesNoTransfer() throws Exception {
        doThrow(new BusinessException(OutputErrorCode.RESULT_TRANSFER_UNAVAILABLE)).when(gateway).requireVersioning();
        assertEquals(503, post(request(ResultTransfer.Purpose.NORMAL), null, workerId, null).statusCode());
        assertEquals(0L, jdbcTemplate.queryForObject("SELECT count(*) FROM result_transfer", Long.class));
    }
    @Test void localFailureRollsBackAndCommitCallbackFailurePreservesTransferForRetry() throws Exception {
        doAnswer(invocation -> { invocation.callRealMethod(); throw new IllegalStateException("검증용 커밋 전 실패"); }).when(gateway).presign(any());
        assertEquals(500, post(request(ResultTransfer.Purpose.NORMAL), null, workerId, null).statusCode());
        assertEquals(0L, jdbcTemplate.queryForObject("SELECT count(*) FROM result_transfer", Long.class));
        doAnswer(invocation -> {
            var response = invocation.callRealMethod();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { throw new IllegalStateException("검증용 커밋 성공 후 응답 실패"); }
            });
            return response;
        }).when(gateway).presign(any());
        assertEquals(500, post(request(ResultTransfer.Purpose.NORMAL), null, workerId, null).statusCode());
        UUID retained = jdbcTemplate.queryForObject("SELECT id FROM result_transfer", UUID.class);
        doCallRealMethod().when(gateway).presign(any());
        assertEquals(retained, authorized(ResultTransfer.Purpose.NORMAL).transferId());
    }
    private HttpResponse<String> signedPut(ResultTransferPutResponse authorization, byte[] body, String overrideHeader, String overrideValue) throws Exception {
        var put = HttpRequest.newBuilder(authorization.uploadUrl()).timeout(Duration.ofSeconds(10));
        authorization.requiredHeaders().forEach((name, values) -> {
            if (!name.equalsIgnoreCase("host") && !name.equalsIgnoreCase("content-length")) {
                if (name.equalsIgnoreCase(overrideHeader)) put.header(name, overrideValue);
                else values.forEach(value -> put.header(name, value));
            }
        });
        return HTTP.send(put.PUT(HttpRequest.BodyPublishers.ofByteArray(body)).build(), HttpResponse.BodyHandlers.ofString());
    }
    private Map<String, Object> putOutcome(String label, HttpResponse<String> response, int bodyLength) {
        var code = Pattern.compile("<Code>([A-Za-z0-9_-]{1,64})</Code>").matcher(response.body());
        return Map.of("case", label, "httpStatus", response.statusCode(), "storageCode", code.find() ? code.group(1) : "NONE_OR_UNRECOGNIZED", "bodyBytes", bodyLength);
    }
    @Test void ownPresignedPutRejectsHeaderAndBodyChanges() throws Exception {
        var authorization = authorized(ResultTransfer.Purpose.NORMAL);
        var outcomes = new ArrayList<Map<String, Object>>();
        OBSERVED.put("ownUrlBinding", outcomes);
        var valid = signedPut(authorization, png, "", "");
        outcomes.add(putOutcome("normal", valid, png.length)); assertEquals(200, valid.statusCode());
        var checksum = signedPut(authorization, png, "x-amz-checksum-sha256", Base64.getEncoder().encodeToString(new byte[32]));
        outcomes.add(putOutcome("changedChecksumHeader", checksum, png.length)); assertTrue(checksum.statusCode() >= 400 && checksum.statusCode() < 500, "서버 장애가 아닌4xx 거부가 필요합니다.");
        var contentType = signedPut(authorization, png, "content-type", "application/octet-stream");
        outcomes.add(putOutcome("changedContentType", contentType, png.length)); assertTrue(contentType.statusCode() >= 400 && contentType.statusCode() < 500, "서버 장애가 아닌4xx 거부가 필요합니다.");
        byte[] changedBody = png.clone(); changedBody[changedBody.length-1] ^= 1;
        var body = signedPut(authorization, changedBody, "", "");
        outcomes.add(putOutcome("changedBodySameLength", body, changedBody.length)); assertTrue(body.statusCode() >= 400 && body.statusCode() < 500, "서버 장애가 아닌4xx 거부가 필요합니다.");
        byte[] shortened = Arrays.copyOf(png, png.length-1);
        var length = signedPut(authorization, shortened, "", "");
        outcomes.add(putOutcome("changedBodyAndAutomaticLength", length, shortened.length)); assertTrue(length.statusCode() >= 400 && length.statusCode() < 500, "서버 장애가 아닌4xx 거부가 필요합니다.");
        OBSERVED.put("contentLengthHeaderOnly", "NOT_TESTED: JDK 자동 길이 관리, 제한 헤더 우회 설정 없음");
        var transfer = context.getBean(ResultTransferRepository.class).findById(authorization.transferId()).orElseThrow();
        String version = valid.headers().firstValue("x-amz-version-id").orElseThrow();
        assertArrayEquals(png, fixtureClient.getObjectAsBytes(b -> b.bucket(transfer.getBucket()).key(transfer.getObjectKey()).versionId(version)).asByteArray());
        assertEquals(ResultTransfer.State.ISSUED, transfer.getState());
        assertEquals(0L, jdbcTemplate.queryForObject("SELECT count(*) FROM render_output", Long.class));
    }

    private ResultTransferPutService serviceWithClock(Clock clock) {
        return new ResultTransferPutService(context.getBean(ProjectRepository.class), context.getBean(JobRepository.class),
                context.getBean(TaskRepository.class), context.getBean(TaskAttemptRepository.class), context.getBean(ResultTransferRepository.class),
                context.getBean(OutputService.class), context.getBean(ResultCandidateService.class), context.getBean(S3PutProperties.class),
                context.getBeanProvider(S3PutGateway.class), clock, context.getBean(PlatformTransactionManager.class));
    }
    private ResultTransferPutResponse signedWithTtl(ResultTransfer transfer, long seconds) {
        S3PutProperties configured = context.getBean(S3PutProperties.class);
        S3PutGateway signer = new S3PutGateway(new S3PutProperties(true, configured.endpoint(), configured.region(), configured.bucket(),
                configured.accessKey(), configured.secretKey(), Duration.ofSeconds(seconds), configured.maxFileSize()));
        try { return signer.presign(transfer); } finally { signer.close(); }
    }
    private boolean observesBlockedBackend(int blocker) throws Exception {
        for (int attempt = 0; attempt < 100; attempt++) {
            if (jdbcTemplate.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid))", Long.class, blocker) > 0) return true;
            Thread.sleep(20);
        }
        return false;
    }
    private void assertJobLockedWithNowait() throws Exception {
        try (var connection = DriverManager.getConnection(System.getenv("TEST_DB_URL"), System.getenv("TEST_DB_USERNAME"), System.getenv("TEST_DB_PASSWORD"))) {
            connection.setAutoCommit(false);
            try (var statement = connection.createStatement()) {
                statement.execute("SET search_path TO " + SCHEMA);
                SQLException blocked = assertThrows(SQLException.class,
                        () -> statement.executeQuery("SELECT id FROM job WHERE id=" + jobId + " FOR UPDATE NOWAIT"));
                assertEquals("55P03", blocked.getSQLState());
            } finally { connection.rollback(); }
        }
    }
    @Test void concurrentReissuesKeepBindingAndMaximumExpirationWithRealDatabaseLocks() throws Exception {
        var initial = authorized(ResultTransfer.Purpose.NORMAL);
        var repository = context.getBean(ResultTransferRepository.class);
        var original = repository.findById(initial.transferId()).orElseThrow();
        Instant fixedNow = Instant.now().truncatedTo(ChronoUnit.MICROS);
        var service = serviceWithClock(Clock.fixed(fixedNow, ZoneOffset.UTC));
        CountDownLatch signing = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger(), blocker = new AtomicInteger();
        doAnswer(invocation -> {
            int index = calls.getAndIncrement();
            if (index == 0) {
                blocker.set(jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Integer.class)); signing.countDown();
                assertTrue(release.await(10, TimeUnit.SECONDS));
            }
            return signedWithTtl(invocation.getArgument(0), index == 0 ? 120 : 30);
        }).when(gateway).presign(any());
        ResultTransferPutResponse first, second;
        try (var executor = Executors.newFixedThreadPool(2)) {
            var firstRequest = executor.submit(() -> service.issue(claim.attemptId(), workerId, null, request(ResultTransfer.Purpose.NORMAL), initial.transferId()));
            try {
                assertTrue(signing.await(5, TimeUnit.SECONDS)); assertJobLockedWithNowait();
                var secondRequest = executor.submit(() -> service.issue(claim.attemptId(), workerId, null, request(ResultTransfer.Purpose.NORMAL), initial.transferId()));
                assertTrue(observesBlockedBackend(blocker.get())); release.countDown();
                first = firstRequest.get(10, TimeUnit.SECONDS); second = secondRequest.get(10, TimeUnit.SECONDS);
            } finally { release.countDown(); }
        }
        var persisted = repository.findById(initial.transferId()).orElseThrow();
        assertEquals(initial.transferId(), first.transferId()); assertEquals(initial.transferId(), second.transferId());
        assertTrue(first.expiresAt().isAfter(second.expiresAt()));
        assertTrue(Duration.between(first.expiresAt(), persisted.getUploadAuthorizedUntil()).abs().toNanos() <= 1000);
        assertEquals(fixedNow, persisted.getUpdatedAt()); assertEquals(original.getRowVersion()+1, persisted.getRowVersion());
        assertEquals(original.getObjectKey(), persisted.getObjectKey()); assertEquals(original.getBucket(), persisted.getBucket());
        assertEquals(original.getWorkerWholeSha256(), persisted.getWorkerWholeSha256()); assertEquals(original.getExpectedSize(), persisted.getExpectedSize());
        assertEquals(original.getStorageTargetFingerprint(), persisted.getStorageTargetFingerprint());
        assertEquals(1L, jdbcTemplate.queryForObject("SELECT count(*) FROM result_transfer WHERE id=?", Long.class, initial.transferId()));
        OBSERVED.put("concurrentReissue", Map.of("firstTtlSeconds", 120, "secondTtlSeconds", 30, "fixedDomainClock", fixedNow.toString(),
                "sdkClock", "실제 SDK 시각", "beforeRowVersion", original.getRowVersion(), "afterRowVersion", persisted.getRowVersion(),
                "jobNowaitSqlState", "55P03", "blockedBackendObserved", true, "maximumExpirationPreserved", true));
    }
    @ParameterizedTest @ValueSource(strings = {"cancel", "delete"})
    void concurrentDomainChangeWaitsForIssuanceAndBlocksLaterReissue(String operation) throws Exception {
        var initial = authorized(ResultTransfer.Purpose.NORMAL);
        CountDownLatch signing = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger blocker = new AtomicInteger();
        doAnswer(invocation -> {
            blocker.set(jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Integer.class)); signing.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS)); return invocation.callRealMethod();
        }).when(gateway).presign(any());
        try (var executor = Executors.newFixedThreadPool(2)) {
            var reissue = executor.submit(() -> post(request(ResultTransfer.Purpose.NORMAL), initial.transferId(), workerId, null));
            try {
                assertTrue(signing.await(5, TimeUnit.SECONDS));
                var change = executor.submit(() -> {
                    var cancellation = context.getBean(TaskCancellationService.class); cancellation.cancel(jobId);
                    if ("delete".equals(operation)) { cancellation.confirm(claim.attemptId(), workerId); context.getBean(JobDeletionService.class).delete(jobId); }
                    return true;
                });
                assertTrue(observesBlockedBackend(blocker.get())); release.countDown();
                assertEquals(200, reissue.get(10, TimeUnit.SECONDS).statusCode()); assertTrue(change.get(10, TimeUnit.SECONDS));
            } finally { release.countDown(); }
        }
        assertEquals(409, post(request(ResultTransfer.Purpose.NORMAL), initial.transferId(), workerId, null).statusCode());
        if ("delete".equals(operation)) assertEquals(1L, jdbcTemplate.queryForObject("SELECT count(*) FROM held_result_transfer WHERE transfer_id=?", Long.class, initial.transferId()));
        else assertEquals(1L, jdbcTemplate.queryForObject("SELECT count(*) FROM result_transfer WHERE id=?", Long.class, initial.transferId()));
        OBSERVED.put("concurrentDomainChange_" + operation, Map.of("blockedBackendObserved", true, "issuanceFirstHttp", 200, "laterReissueHttp", 409));
    }

    private HttpResponse<String> verifyPut(UUID transferId, String version) throws Exception {
        String path = "/api/v1/internal/attempts/" + claim.attemptId() + "/result-transfers/" + transferId + "/verify";
        return HTTP.send(HttpRequest.newBuilder(URI.create(base+path)).timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer temporary-internal-token").header("X-Worker-Id", Long.toString(workerId))
                .header("X-Recovery-Secret", claim.recoverySecret()).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(new ResultTransferVerifyRequest(version)))).build(),
                HttpResponse.BodyHandlers.ofString());
    }
    private record Uploaded(ResultTransferPutResponse authorization, String version) {}
    private Uploaded uploaded(ResultTransfer.Purpose purpose) throws Exception {
        var authorization = authorized(purpose);
        var response = signedPut(authorization, png, "", "");
        assertEquals(200, response.statusCode());
        return new Uploaded(authorization, response.headers().firstValue("x-amz-version-id").orElseThrow());
    }
    @Test void verifiesRealExactPutVersionWithoutCompletingTaskAndKeepsDuplicateImmutable() throws Exception {
        Uploaded uploaded = uploaded(ResultTransfer.Purpose.NORMAL);
        doAnswer(invocation -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            HeadObjectResponse head = (HeadObjectResponse) invocation.callRealMethod();
            var raw = new LinkedHashMap<String, Object>();
            raw.put("requestVersion", invocation.getArgument(2)); raw.put("responseVersion", head.versionId());
            raw.put("httpStatus", head.sdkHttpResponse().statusCode()); raw.put("size", head.contentLength());
            raw.put("checksumType", head.checksumTypeAsString()); raw.put("checksumSHA256", head.checksumSHA256());
            raw.put("workerWholeSha256", sha); raw.put("checksumMode", "ENABLED"); raw.put("txActive", false);
            OBSERVED.put("verifyActualHead", raw);
            return head;
        }).when(gateway).headVersion(anyString(), anyString(), anyString());
        UUID id = uploaded.authorization().transferId();
        var response = verifyPut(id, uploaded.version());
        assertEquals(200, response.statusCode());
        var repository = context.getBean(ResultTransferRepository.class);
        var verified = repository.findById(id).orElseThrow();
        var actual = new LinkedHashMap<String, Object>(); actual.put("state", verified.getState().name());
        actual.put("versionId", verified.getVersionId()); actual.put("checksumType", verified.getStorageChecksumType());
        actual.put("checksumValue", verified.getStorageChecksumValue()); actual.put("rowVersion", verified.getRowVersion());
        actual.put("reason", MAPPER.readTree(response.body()).get("reason").stringValue());
        actual.put("proof", verified.getVerificationProof() == null ? null : verified.getVerificationProof().name());
        OBSERVED.put("verifyActualResult", actual);
        assertEquals("VERIFIED", MAPPER.readTree(response.body()).get("state").stringValue());
        assertEquals(uploaded.version(), verified.getVersionId()); assertNull(verified.getStorageChecksumType());
        assertEquals(ResultTransfer.VerificationProof.AUTHORIZED_SINGLE_PUT, verified.getVerificationProof());
        assertEquals(Base64.getEncoder().encodeToString(HexFormat.of().parseHex(sha)), verified.getStorageChecksumValue());
        assertEquals("SHA256", verified.getStorageChecksumAlgorithm());
        assertEquals(200, verifyPut(id, uploaded.version()).statusCode());
        var duplicate = repository.findById(id).orElseThrow();
        assertEquals(verified.getRowVersion(), duplicate.getRowVersion()); assertEquals(verified.getUpdatedAt(), duplicate.getUpdatedAt());
        assertEquals(0L, jdbcTemplate.queryForObject("SELECT count(*) FROM render_output", Long.class));
        assertEquals("RUNNING", jdbcTemplate.queryForObject("SELECT status FROM task WHERE id=?", String.class, claim.taskId()));
        actual.put("duplicateUnchanged", true); actual.put("renderOutputs", 0); actual.put("taskState", "RUNNING"); actual.put("productGetInvocations", 0);
    }
    private HeadObjectResponse fixtureHead(String version) {
        var builder = HeadObjectResponse.builder().versionId(version).contentLength((long)png.length).checksumType("FULL_OBJECT")
                .checksumSHA256(Base64.getEncoder().encodeToString(HexFormat.of().parseHex(sha)));
        builder.sdkHttpResponse(SdkHttpResponse.builder().statusCode(200).build()); return builder.build();
    }
    @ParameterizedTest @ValueSource(strings = {"size", "checksum", "blankType", "nullType", "unknownType", "composite", "missingChecksum", "version"})
    void incompleteHeadFixtureIsHeldAndCannotAutomaticallyResume(String mode) throws Exception {
        UUID id = authorized(ResultTransfer.Purpose.NORMAL).transferId();
        var builder = fixtureHead("fixture-v").toBuilder();
        switch (mode) {
            case "size" -> builder.contentLength(1L);
            case "checksum" -> builder.checksumSHA256(Base64.getEncoder().encodeToString(new byte[32]));
            case "blankType" -> builder.checksumType("");
            case "nullType" -> builder.checksumType("null");
            case "unknownType" -> builder.checksumType("UNKNOWN");
            case "composite" -> builder.checksumType("COMPOSITE");
            case "missingChecksum" -> builder.checksumSHA256((String)null);
            case "version" -> builder.versionId("different");
            default -> throw new IllegalArgumentException("지원하지 않는 검증 대역입니다.");
        }
        doReturn(builder.build()).when(gateway).headVersion(anyString(), anyString(), anyString());
        assertEquals(200, verifyPut(id, "fixture-v").statusCode());
        var repository = context.getBean(ResultTransferRepository.class);
        var held = repository.findById(id).orElseThrow(); assertEquals(ResultTransfer.State.HELD, held.getState());
        assertNull(held.getVersionId()); assertNull(held.getStorageChecksumValue()); assertEquals(sha, held.getWorkerWholeSha256());
        doReturn(fixtureHead("fixture-v")).when(gateway).headVersion(anyString(), anyString(), anyString());
        assertEquals(200, verifyPut(id, "fixture-v").statusCode());
        verify(gateway, times(1)).headVersion(anyString(), anyString(), anyString());
        var repeated = repository.findById(id).orElseThrow();
        assertEquals(held.getRowVersion(), repeated.getRowVersion()); assertEquals(held.getUpdatedAt(), repeated.getUpdatedAt());
        OBSERVED.put("verifyFixture_"+mode, "HELD: Gateway 응답 대역, 실제 storage 오류 아님");
    }
    @ParameterizedTest @ValueSource(strings = {"404", "timeout"})
    void failedHeadFixtureCommitsHeldBeforeUnavailableResponse(String mode) throws Exception {
        UUID id = authorized(ResultTransfer.Purpose.NORMAL).transferId();
        RuntimeException failure = "404".equals(mode) ? S3Exception.builder().statusCode(404).message("검증용 HEAD404").build()
                : SdkClientException.create("검증용 시간 초과", new SocketTimeoutException("검증용 시간 초과"));
        doThrow(failure).when(gateway).headVersion(anyString(), anyString(), anyString());
        assertEquals(503, verifyPut(id, "fixture-v").statusCode());
        var held = context.getBean(ResultTransferRepository.class).findById(id).orElseThrow();
        assertEquals(ResultTransfer.State.HELD, held.getState()); assertNull(held.getVersionId());
        OBSERVED.put("verifyFailureFixture_"+mode, "HELD/503: SDK 예외 대역, 실제 네트워크 장애 아님");
    }
    @Test void alreadyVerifiedEvidenceIsNotDowngradedByBadRecheck() throws Exception {
        Uploaded uploaded = uploaded(ResultTransfer.Purpose.NORMAL); UUID id = uploaded.authorization().transferId();
        assertEquals(200, verifyPut(id, uploaded.version()).statusCode());
        var repository = context.getBean(ResultTransferRepository.class); var before = repository.findById(id).orElseThrow();
        assertEquals(409, verifyPut(id, "different-version").statusCode());
        doReturn(fixtureHead(uploaded.version())).when(gateway).headVersion(anyString(), anyString(), anyString());
        assertEquals(409, verifyPut(id, uploaded.version()).statusCode());
        doReturn(fixtureHead(uploaded.version()).toBuilder().checksumSHA256(Base64.getEncoder().encodeToString(new byte[32])).build())
                .when(gateway).headVersion(anyString(), anyString(), anyString());
        assertEquals(409, verifyPut(id, uploaded.version()).statusCode());
        doThrow(SdkClientException.create("검증용 재검사 시간 초과")).when(gateway).headVersion(anyString(), anyString(), anyString());
        assertEquals(503, verifyPut(id, uploaded.version()).statusCode());
        var after = repository.findById(id).orElseThrow();
        assertEquals(ResultTransfer.State.VERIFIED, after.getState()); assertEquals(before.getVersionId(), after.getVersionId());
        assertEquals(before.getStorageChecksumValue(), after.getStorageChecksumValue());
        assertEquals(before.getRowVersion(), after.getRowVersion()); assertEquals(before.getUpdatedAt(), after.getUpdatedAt());
    }
    @ParameterizedTest @ValueSource(strings = {"hold", "cancel", "delete", "projectDelete", "expire"})
    void rechecksTransferAndDomainAfterHeadWaitWithoutHoldingJobLock(String operation) throws Exception {
        Uploaded uploaded = uploaded(ResultTransfer.Purpose.NORMAL); UUID id = uploaded.authorization().transferId();
        CountDownLatch inHead = new CountDownLatch(1), release = new CountDownLatch(1);
        doAnswer(invocation -> { assertFalse(TransactionSynchronizationManager.isActualTransactionActive()); inHead.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS)); return invocation.callRealMethod();
        }).when(gateway).headVersion(anyString(), anyString(), anyString());
        try (var executor = Executors.newSingleThreadExecutor()) {
            var verifying = executor.submit(() -> verifyPut(id, uploaded.version()));
            try {
                assertTrue(inHead.await(5, TimeUnit.SECONDS));
                try (var connection = DriverManager.getConnection(System.getenv("TEST_DB_URL"), System.getenv("TEST_DB_USERNAME"), System.getenv("TEST_DB_PASSWORD"))) {
                    connection.setAutoCommit(false);
                    try (var statement = connection.createStatement()) {
                        statement.execute("SET search_path TO " + SCHEMA);
                        try (var result = statement.executeQuery("SELECT id FROM job WHERE id="+jobId+" FOR UPDATE NOWAIT")) { assertTrue(result.next()); }
                    } finally { connection.rollback(); }
                }
                if ("hold".equals(operation)) {
                    var repository = context.getBean(ResultTransferRepository.class); var transfer = repository.findById(id).orElseThrow();
                    transfer.hold(Instant.now()); repository.saveAndFlush(transfer);
                } else if ("expire".equals(operation)) jdbcTemplate.update("UPDATE task_attempt SET lease_expires_at=now()-interval '1 second' WHERE id=?", claim.attemptId());
                else {
                    var cancellation = context.getBean(TaskCancellationService.class); cancellation.cancel(jobId);
                    if ("delete".equals(operation) || "projectDelete".equals(operation)) {
                        cancellation.confirm(claim.attemptId(), workerId);
                        if ("delete".equals(operation)) {
                            context.getBean(JobDeletionService.class).delete(jobId);
                        } else {
                            long projectId = context.getBean(JobRepository.class).findProjectId(jobId).orElseThrow();
                            var deletion = context.getBean(ProjectDeletionService.class);
                            assertTrue(deletion.request(projectId));
                            deletion.progress(projectId);
                        }
                        assertNull(latePutReceipt(id));
                    }
                }
                release.countDown();
                assertEquals("hold".equals(operation) ? 200 : 409, verifying.get(10, TimeUnit.SECONDS).statusCode());
            } finally { release.countDown(); }
        }
        if ("delete".equals(operation) || "projectDelete".equals(operation)) {
            var receipt = MAPPER.readTree(latePutReceipt(id));
            assertEquals(uploaded.version(), receipt.get("version_id").asText());
            assertEquals(png.length, receipt.get("content_length").asInt());
            assertEquals(fixtureHead(uploaded.version()).checksumSHA256(), receipt.get("storage_checksum_value").asText());
            assertEquals(0L, jdbcTemplate.queryForObject("SELECT count(*) FROM result_transfer", Long.class));
            assertEquals(0L, jdbcTemplate.queryForObject("SELECT count(*) FROM render_output", Long.class));
        } else {
            var transfer = context.getBean(ResultTransferRepository.class).findById(id).orElseThrow();
            assertEquals("hold".equals(operation) ? ResultTransfer.State.HELD : ResultTransfer.State.ISSUED, transfer.getState());
            assertNull(transfer.getVersionId());
        }
        OBSERVED.put("verifyRace_"+operation, "Job NOWAIT 성공·HEAD TX 없음·재검사 거부/보존 확인");
    }
    private String latePutReceipt(UUID id) {
        return jdbcTemplate.queryForObject("""
                SELECT (source_snapshot->'late_put_receipt')::text
                FROM held_result_transfer WHERE transfer_id = ? AND state = 'HELD'
                """, String.class, id);
    }

    private void assertPutReceipt(String receipt, String version, String checksumType) {
        var actual = MAPPER.readTree(receipt);
        var expected = MAPPER.createObjectNode()
                .put("version_id", version)
                .put("content_length", png.length)
                .put("storage_checksum_algorithm", "SHA256")
                .put("storage_checksum_value", fixtureHead(version).checksumSHA256())
                .put("verification_proof", checksumType == null ? "AUTHORIZED_SINGLE_PUT" : "STORAGE_CHECKSUM");
        if (checksumType == null) expected.putNull("storage_checksum_type");
        else expected.put("storage_checksum_type", checksumType);
        assertEquals(expected, actual);
    }

    private BusinessException rejectedVerification(UUID id, String version) {
        var service = context.getBean(ResultTransferVerifyService.class);
        var failure = assertThrows(BusinessException.class,
                () -> service.verify(claim.attemptId(), id, workerId, claim.recoverySecret(), version));
        assertEquals(OutputErrorCode.OUTPUT_CONFLICT, failure.getErrorCode());
        return failure;
    }

    private String deleteJobDuringHead(UUID id) throws IOException {
        var cancellation = context.getBean(TaskCancellationService.class);
        cancellation.cancel(jobId);
        cancellation.confirm(claim.attemptId(), workerId);
        context.getBean(JobDeletionService.class).delete(jobId);
        assertNull(latePutReceipt(id));
        return jdbcTemplate.queryForObject("""
                SELECT to_jsonb(h)::text FROM held_result_transfer h WHERE transfer_id = ?
                """, String.class, id);
    }

    private void assertDeletionPreserved(UUID id, String original) {
        assertTrue(jdbcTemplate.queryForObject("""
                SELECT (to_jsonb(h) #- '{source_snapshot,late_put_receipt}') = CAST(? AS jsonb)
                FROM held_result_transfer h WHERE transfer_id = ?
                """, Boolean.class, original, id));
        assertEquals(0L, jdbcTemplate.queryForObject("SELECT count(*) FROM result_transfer", Long.class));
        assertEquals(0L, jdbcTemplate.queryForObject("SELECT count(*) FROM render_output", Long.class));
        assertEquals(0L, jdbcTemplate.queryForObject("SELECT count(*) FROM task", Long.class));
        assertEquals(0L, jdbcTemplate.queryForObject("SELECT count(*) FROM task_attempt", Long.class));
    }

    @Test void competingVersionsWaitOnSameHeldRowAndKeepOneCompleteReceipt() throws Exception {
        UUID id = authorized(ResultTransfer.Purpose.NORMAL).transferId();
        var inHead = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        doAnswer(invocation -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            String version = invocation.getArgument(2);
            inHead.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            var head = fixtureHead(version);
            return "v1".equals(version) ? head : head.toBuilder().checksumType((String) null).build();
        }).when(gateway).headVersion(anyString(), anyString(), anyString());

        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> rejectedVerification(id, "v1"));
            var second = executor.submit(() -> rejectedVerification(id, "v2"));
            String original;
            try (var connection = DriverManager.getConnection(System.getenv("TEST_DB_URL"),
                    System.getenv("TEST_DB_USERNAME"), System.getenv("TEST_DB_PASSWORD"))) {
                assertTrue(inHead.await(5, TimeUnit.SECONDS));
                original = deleteJobDuringHead(id);
                connection.setAutoCommit(false);
                try (var statement = connection.createStatement()) {
                    statement.execute("SET search_path TO " + SCHEMA);
                    int blocker;
                    try (var row = statement.executeQuery("SELECT pg_backend_pid() FROM held_result_transfer FOR UPDATE")) {
                        assertTrue(row.next());
                        blocker = row.getInt(1);
                        assertFalse(row.next());
                    }
                    release.countDown();
                    // 두 번째 UPDATE는 첫 번째 대기자를 거쳐 같은 행의 잠금을 기다릴 수 있다.
                    assertTrue(bothUpdatesBlockedBy(blocker));
                } finally {
                    connection.rollback();
                }
            } finally {
                release.countDown();
            }
            assertEquals(0, first.get(5, TimeUnit.SECONDS).getSuppressed().length);
            assertEquals(0, second.get(5, TimeUnit.SECONDS).getSuppressed().length);
            var receipt = latePutReceipt(id);
            String version = MAPPER.readTree(receipt).get("version_id").asText();
            assertTrue("v1".equals(version) || "v2".equals(version));
            assertPutReceipt(receipt, version, "v1".equals(version) ? "FULL_OBJECT" : null);
            assertDeletionPreserved(id, original);
        }
    }

    private boolean bothUpdatesBlockedBy(int blocker) throws InterruptedException {
        for (int attempt = 0; attempt < 150; attempt++) {
            if (jdbcTemplate.queryForObject("""
                    WITH RECURSIVE blocked(pid) AS (
                        SELECT CAST(? AS integer)
                        UNION
                        SELECT a.pid FROM pg_stat_activity a JOIN blocked b ON b.pid = ANY(pg_blocking_pids(a.pid))
                        WHERE a.datname = current_database() AND a.wait_event_type = 'Lock'
                          AND a.query LIKE '%UPDATE held_result_transfer%'
                    )
                    SELECT count(*) = 3 FROM blocked
                    """, Boolean.class, blocker)) return true;
            Thread.sleep(20);
        }
        return false;
    }

    @ParameterizedTest
    @ValueSource(strings = {"same", "version", "type", "value", "rollback"})
    void deletionChecksVerifiedEvidenceAndRollsBackFailedReceipt(String mode) throws Exception {
        UUID id = authorized(ResultTransfer.Purpose.NORMAL).transferId();
        var inHead = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(invocation -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            inHead.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return fixtureHead("v1");
        }).when(gateway).headVersion(anyString(), anyString(), anyString());
        boolean rollback = "rollback".equals(mode);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var verifying = executor.submit(() -> rejectedVerification(id, "v1"));
            String original;
            try {
                assertTrue(inHead.await(5, TimeUnit.SECONDS));
                if (!rollback) {
                    // HEAD가 대기하는 동안 다른 검증이 먼저 저장한 근거를 재현한다.
                    var repository = context.getBean(ResultTransferRepository.class);
                    var transfer = repository.findById(id).orElseThrow();
                    String checksum = fixtureHead("v1").checksumSHA256();
                    if ("type".equals(mode)) {
                        transfer.recordAuthorizedPutVerification("v1", checksum, Instant.now());
                    } else {
                        transfer.recordVerification("version".equals(mode) ? "v2" : "v1", "SHA256", "FULL_OBJECT",
                                "value".equals(mode) ? Base64.getEncoder().encodeToString(new byte[32]) : checksum,
                                Instant.now());
                    }
                    repository.saveAndFlush(transfer);
                }
                original = deleteJobDuringHead(id);
                if (!rollback) {
                    assertEquals("VERIFIED", MAPPER.readTree(original).get("source_snapshot").get("state").asText());
                } else {
                    jdbcTemplate.execute("""
                            CREATE FUNCTION reject_late_put() RETURNS trigger LANGUAGE plpgsql AS $$
                            BEGIN
                                RAISE EXCEPTION '검증용 PUT 관측 저장 실패' USING ERRCODE = 'P0213';
                            END $$
                            """);
                    jdbcTemplate.execute("""
                            CREATE TRIGGER reject_late_put AFTER UPDATE ON held_result_transfer
                            FOR EACH ROW WHEN (jsonb_exists(NEW.source_snapshot, 'late_put_receipt'))
                            EXECUTE FUNCTION reject_late_put()
                            """);
                }
            } finally {
                release.countDown();
            }
            try {
                var failure = verifying.get(5, TimeUnit.SECONDS);
                if (rollback) {
                    assertEquals(1, failure.getSuppressed().length);
                    var storageFailure = assertInstanceOf(DataAccessException.class, failure.getSuppressed()[0]);
                    var cause = assertInstanceOf(SQLException.class, storageFailure.getMostSpecificCause());
                    assertEquals("P0213", cause.getSQLState());
                } else {
                    assertEquals(0, failure.getSuppressed().length);
                }
                if ("same".equals(mode)) assertPutReceipt(latePutReceipt(id), "v1", "FULL_OBJECT");
                else assertNull(latePutReceipt(id));
                assertDeletionPreserved(id, original);
            } finally {
                if (rollback) {
                    jdbcTemplate.execute("DROP TRIGGER reject_late_put ON held_result_transfer");
                    jdbcTemplate.execute("DROP FUNCTION reject_late_put()");
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"duplicate", "conflict", "job", "project", "task_id", "attempt_id", "bucket",
            "object_key", "storage_target_fingerprint", "version", "size", "checksum", "type"})
    void onlyFirstMatchingHeadSurvivesDeletion(String mode) throws Exception {
        UUID id = authorized(ResultTransfer.Purpose.NORMAL).transferId();
        var service = context.getBean(ResultTransferVerifyService.class);
        boolean repeated = "duplicate".equals(mode) || "conflict".equals(mode);
        var waiting = new CountDownLatch(repeated ? 2 : 1);
        var first = new CountDownLatch(1);
        var second = new CountDownLatch(1);
        String nextVersion = "conflict".equals(mode) ? "v2" : "v1";
        var originalWaiting = new CountDownLatch(1);
        doAnswer(invocation -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            var gate = originalWaiting.getCount() == 1 ? first : second;
            originalWaiting.countDown();
            waiting.countDown();
            assertTrue(gate.await(10, TimeUnit.SECONDS));
            var builder = fixtureHead(invocation.getArgument(2)).toBuilder().checksumType((String) null);
            switch (mode) {
                case "version" -> builder.versionId("other");
                case "size" -> builder.contentLength(1L);
                case "checksum" -> builder.checksumSHA256("invalid");
                case "type" -> builder.checksumType("COMPOSITE");
            }
            return builder.build();
        }).when(gateway).headVersion(anyString(), anyString(), anyString());
        try (var executor = Executors.newFixedThreadPool(2)) {
            try {
                var original = executor.submit(() -> assertThrows(BusinessException.class,
                        () -> service.verify(claim.attemptId(), id, workerId, claim.recoverySecret(), "v1")));
                assertTrue(originalWaiting.await(5, TimeUnit.SECONDS));
                var retry = repeated ? executor.submit(() -> assertThrows(BusinessException.class,
                        () -> service.verify(claim.attemptId(), id, workerId, claim.recoverySecret(), nextVersion))) : null;
                assertTrue(waiting.await(5, TimeUnit.SECONDS));
                var cancellation = context.getBean(TaskCancellationService.class);
                cancellation.cancel(jobId);
                cancellation.confirm(claim.attemptId(), workerId);
                context.getBean(JobDeletionService.class).delete(jobId);
                switch (mode) {
                    case "job" -> jdbcTemplate.update("UPDATE held_result_transfer SET job_id=job_id+1");
                    case "project" -> jdbcTemplate.update("UPDATE held_result_transfer SET project_id=project_id+1");
                    case "task_id", "attempt_id", "bucket", "object_key", "storage_target_fingerprint" ->
                        jdbcTemplate.update("""
                                UPDATE held_result_transfer SET source_snapshot =
                                    source_snapshot || jsonb_build_object(CAST(? AS text), 'other')
                                """, mode);
                }
                String snapshot = jdbcTemplate.queryForObject("SELECT source_snapshot::text FROM held_result_transfer", String.class);
                first.countDown();
                original.get(5, TimeUnit.SECONDS);
                if (repeated) {
                    String receipt = latePutReceipt(id);
                    assertPutReceipt(receipt, "v1", null);
                    second.countDown();
                    retry.get(5, TimeUnit.SECONDS);
                    assertEquals(receipt, latePutReceipt(id));
                } else {
                    assertNull(latePutReceipt(id));
                }
                assertTrue(jdbcTemplate.queryForObject("""
                        SELECT source_snapshot - 'late_put_receipt' = CAST(? AS jsonb) FROM held_result_transfer
                        """, Boolean.class, snapshot));
            } finally {
                first.countDown();
                second.countDown();
            }
        }
    }

    @Test void candidateVerifyKeepsExpiredLeaseAndDoesNotCompleteTask() throws Exception {
        jdbcTemplate.update("UPDATE task_attempt SET status='EXPIRED',lease_expires_at=now()-interval '1 second' WHERE id=?", claim.attemptId());
        jdbcTemplate.update("UPDATE task SET status='PENDING' WHERE id=?", claim.taskId());
        context.getBean(ResultCandidateService.class).confirmStopped(claim.attemptId(), claim.recoverySecret());
        var lease = jdbcTemplate.queryForObject("SELECT lease_expires_at FROM task_attempt WHERE id=?", Timestamp.class, claim.attemptId()).toInstant();
        Uploaded uploaded = uploaded(ResultTransfer.Purpose.CANDIDATE);
        assertEquals(200, verifyPut(uploaded.authorization().transferId(), uploaded.version()).statusCode());
        assertEquals(ResultTransfer.State.VERIFIED, context.getBean(ResultTransferRepository.class).findById(uploaded.authorization().transferId()).orElseThrow().getState());
        assertEquals(lease, jdbcTemplate.queryForObject("SELECT lease_expires_at FROM task_attempt WHERE id=?", Timestamp.class, claim.attemptId()).toInstant());
        assertEquals("PENDING", jdbcTemplate.queryForObject("SELECT status FROM task WHERE id=?", String.class, claim.taskId()));
        assertEquals(0L, jdbcTemplate.queryForObject("SELECT count(*) FROM render_output", Long.class));
    }
    @Test void verificationDatabaseFailureRollsBackAndSameVersionCanRetry() throws Exception {
        Uploaded uploaded = uploaded(ResultTransfer.Purpose.NORMAL); UUID id = uploaded.authorization().transferId();
        jdbcTemplate.execute("CREATE FUNCTION reject_verified_transfer() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.state='VERIFIED' THEN RAISE EXCEPTION '검증용 근거 저장 실패'; END IF; RETURN NEW; END $$");
        jdbcTemplate.execute("CREATE TRIGGER reject_verified_transfer BEFORE UPDATE ON result_transfer FOR EACH ROW EXECUTE FUNCTION reject_verified_transfer()");
        try {
            assertEquals(500, verifyPut(id, uploaded.version()).statusCode());
            var transfer = context.getBean(ResultTransferRepository.class).findById(id).orElseThrow();
            assertEquals(ResultTransfer.State.ISSUED, transfer.getState()); assertNull(transfer.getVersionId());
        } finally { jdbcTemplate.execute("DROP TRIGGER reject_verified_transfer ON result_transfer"); jdbcTemplate.execute("DROP FUNCTION reject_verified_transfer()"); }
        assertEquals(200, verifyPut(id, uploaded.version()).statusCode());
    }

}

// 외부 저장소 없이 실행하는 검증 도구 자체의 회귀 검사다.
class LargeExrGuardTest {
    @TempDir Path directory;

    @Test void copyAndStopPreserveInput() throws Exception {
        Path source = Files.write(directory.resolve("input.exr"), new byte[]{1, 2, 3});
        try (var copy = ResultTransferPutIntegrationTest.copyFixture(directory, true)) {
            assertEquals(4, copy.size());
        }
        try (var entries = Files.list(directory)) { assertEquals(1, entries.count()); }
        Files.createFile(directory.resolve("STOP"));
        assertThrows(IOException.class, () -> ResultTransferPutIntegrationTest.copyFixture(directory, false));
        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(source));
    }

    @Test void stopInterruptsOnlyActiveCall() throws Exception {
        assertThrows(InterruptedException.class, () -> ResultTransferPutIntegrationTest.watched(directory, () -> {
            Files.createFile(directory.resolve("STOP"));
            Thread.sleep(5000);
        }));
    }

    @Test void rejectWrongPathExistingEvidenceAndReuse() throws Exception {
        String id = UUID.randomUUID().toString().replace("-", "");
        Path root = Files.createDirectory(directory.resolve("reader-" + id));
        Files.writeString(root.resolve("owner"), id);
        try (var channel = FileChannel.open(root.resolve("input.exr"), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            channel.position((8L << 20) - 1).write(ByteBuffer.wrap(new byte[1]));
        }
        Path evidence = root.resolve("observed.json");
        var env = Map.of("READER_RUN", id, "LARGE_EXR_MIB", "8", "EXR_OWNER", id, "TEST_RUN_ROOT", root.toString(),
                "TEST_PUT_EVIDENCE", evidence.toString(), "TEST_S3_BUCKET", "reader-" + id,
                "TEST_S3_ENDPOINT", "http://127.0.0.1:1234", "TEST_DB_URL", "jdbc:postgresql://127.0.0.1:1235/rendergrid");
        assertThrows(IOException.class, () -> ResultTransferPutIntegrationTest.claimLargeRun(directory, Map.of()));
        assertThrows(IOException.class, () -> ResultTransferPutIntegrationTest.claimLargeRun(root, env));
        Files.writeString(evidence, "preserve");
        assertThrows(IOException.class, () -> ResultTransferPutIntegrationTest.claimLargeRun(directory, env));
        assertEquals("preserve", Files.readString(evidence));
        Files.delete(evidence);
        assertEquals(root, ResultTransferPutIntegrationTest.claimLargeRun(directory, env));
        assertThrows(IOException.class, () -> ResultTransferPutIntegrationTest.claimLargeRun(directory, env));
    }
}
