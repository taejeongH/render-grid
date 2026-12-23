package io.rendergrid.server.integration;

import io.rendergrid.server.ServerApplication;
import io.rendergrid.server.common.config.WorkerProperties;
import io.rendergrid.server.domain.output.dto.MultipartCompletionRequest;
import io.rendergrid.server.domain.output.dto.MultipartStatusRequest;
import io.rendergrid.server.domain.output.dto.MultipartTransferRequest;
import io.rendergrid.server.domain.output.dto.ResultTransferPutRequest;
import io.rendergrid.server.domain.output.entity.ResultTransfer;
import io.rendergrid.server.domain.output.model.MultipartEvidence;
import io.rendergrid.server.domain.output.repository.ResultTransferRepository;
import io.rendergrid.server.domain.output.service.S3MultipartGateway;
import io.rendergrid.server.domain.output.service.S3PutGateway;
import io.rendergrid.server.domain.task.dto.ClaimTaskResponse;
import io.rendergrid.server.domain.worker.service.WorkerDetectionService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** PG/HTTP/서비스는 실제다. 저장소 검증 근거와 시간 경과는 fixture이며 Worker/S3/Blender를 기동하지 않는다. */
@Tag("postgres")
class MultipartRoundToctouIntegrationTest {
    private static final JsonMapper JSON=JsonMapper.builder().build();
    private static final HttpClient HTTP=HttpClient.newHttpClient();
    private ConfigurableApplicationContext context;
    private JdbcTemplate jdbcTemplate;
    private String base;
    private final Map<String,Object> evidence=new LinkedHashMap<>();

    @Configuration @Profile("round-toctou-test")
    static class FixtureConfiguration {
        @Bean @Primary ControlledDomainClock domainClock() { return new ControlledDomainClock(Instant.now().truncatedTo(ChronoUnit.MILLIS)); }
        @Bean S3PutGateway fixturePutGateway() { var gateway=mock(S3PutGateway.class);when(gateway.targetFingerprint()).thenReturn("e".repeat(64));return gateway; }
        @Bean S3MultipartGateway fixtureMultipartGateway() { return mock(S3MultipartGateway.class); }
    }

    @Test void materialized_status_does_not_authorize_finalization_after_real_retry_changes_round()throws Exception {
        Path root=Path.of(System.getenv("TEST_RUN_ROOT"));String schema="rg_toctou_"+UUID.randomUUID().toString().replace("-","");Throwable primary=null;
        try {
            context=new SpringApplicationBuilder(ServerApplication.class,FixtureConfiguration.class).profiles("round-toctou-test")
                    .web(WebApplicationType.SERVLET).initializers(app->app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("owned-round-test",Map.ofEntries(
                            Map.entry("server.address","127.0.0.1"),Map.entry("server.port","0"),Map.entry("rendergrid.worker.api-token","temporary-internal-token"),Map.entry("rendergrid.worker.detection-enabled","false"),
                            Map.entry("spring.datasource.url",System.getenv("TEST_DB_URL")),Map.entry("spring.datasource.username",System.getenv("TEST_DB_USERNAME")),Map.entry("spring.datasource.password",System.getenv("TEST_DB_PASSWORD")),
                            Map.entry("spring.datasource.hikari.schema",schema),Map.entry("spring.flyway.default-schema",schema),Map.entry("spring.jpa.properties.hibernate.default_schema",schema),
                            Map.entry("rendergrid.projects-directory",root.resolve("projects").toString()),Map.entry("rendergrid.outputs-directory",root.resolve("outputs").toString()),Map.entry("rendergrid.analysis-directory",root.resolve("analysis").toString()),
                            Map.entry("rendergrid.s3-put.test-enabled","true"),Map.entry("rendergrid.s3-put.endpoint","http://127.0.0.1:9"),Map.entry("rendergrid.s3-put.region","us-east-1"),Map.entry("rendergrid.s3-put.bucket","fixture-bucket"),Map.entry("rendergrid.s3-put.access-key","fixture-unused"),Map.entry("rendergrid.s3-put.secret-key","fixture-unused"),Map.entry("rendergrid.s3-put.url-ttl","30s"),Map.entry("rendergrid.s3-put.max-file-size","16777216")
                    )))).run();
            jdbcTemplate=context.getBean(JdbcTemplate.class);base="http://127.0.0.1:"+((WebServerApplicationContext)context).getWebServer().getPort();var clock=context.getBean(ControlledDomainClock.class);
            assertEquals(Duration.ofSeconds(60),context.getBean(WorkerProperties.class).leaseDuration());assertEquals(Duration.ofSeconds(5),context.getBean(WorkerProperties.class).detectionDelay());
            long project=jdbcTemplate.queryForObject("INSERT INTO project(name,archive_path,created_at) VALUES ('owned','unused/archive.zip',now()) RETURNING id",Long.class);
            long job=jdbcTemplate.queryForObject("INSERT INTO job(project_id,blend_file_path,scene_name,start_frame,end_frame,status,created_at) VALUES (?,'main.blend','Scene',1,1,'PENDING',now()) RETURNING id",Long.class,project);
            jdbcTemplate.update("INSERT INTO task(job_id,frame_number,status,execution_round,retry_count,created_at,updated_at) VALUES (?,1,'PENDING',1,0,now(),now())",job);
            ClaimTaskResponse source=claim("source");assertEquals(204,post("/api/v1/internal/attempts/"+source.attemptId()+"/start",1L,null).statusCode());
            Fixture sourceFixture=verified(source,1L,"fixture-source-version","b".repeat(64));var beforeStatus=snapshot();
            var gateway=context.getBean(S3PutGateway.class);var multipart=context.getBean(S3MultipartGateway.class);clearInvocations(gateway,multipart);
            var status=post(statusPath(sourceFixture),1L,sourceFixture.status());assertEquals(200,status.statusCode());var materialized=JSON.readTree(status.body());assertEquals("VERIFIED",materialized.path("verification").path("state").asString());assertEquals("fixture-source-version",materialized.path("verification").path("versionId").asString());
            assertEquals(beforeStatus,snapshot());evidence.put("statusHttp",200);evidence.put("statusMaterializedAtWall",Instant.now().toString());evidence.put("statusDomainTime",clock.instant().toString());evidence.put("statusResponse",materialized);evidence.put("beforeStatus",beforeStatus);evidence.put("afterStatus",snapshot());
            // status 응답은 이미 수신을 마쳤다. gate를 오래 열어 놓지 않고 별도 서비스 TX로 회차를 변경한다.
            var transitions=new ArrayList<Map<String,Object>>();
            for(int ordinal=1;ordinal<=4;ordinal++){
                long current=jdbcTemplate.queryForObject("SELECT current_attempt_id FROM task",Long.class);Instant expiry=jdbcTemplate.queryForObject("SELECT lease_expires_at FROM task_attempt WHERE id=?",Timestamp.class,current).toInstant();clock.advanceTo(expiry.plusMillis(1));context.getBean(WorkerDetectionService.class).scan();
                assertEquals("EXPIRED",jdbcTemplate.queryForObject("SELECT status FROM task_attempt WHERE id=?",String.class,current));transitions.add(Map.of("ordinal",ordinal,"domainTime",clock.instant().toString(),"database",snapshot()));
                if(ordinal<4){Instant retry=jdbcTemplate.queryForObject("SELECT retry_available_at FROM task",Timestamp.class).toInstant();clock.advanceTo(retry);claim("unresponsive-fixture-"+ordinal);}
            }
            evidence.put("manualScansWithTestClock",transitions);assertEquals("FAILED",jdbcTemplate.queryForObject("SELECT status FROM job",String.class));evidence.put("beforeRetry",snapshot());
            assertEquals(202,post("/api/v1/jobs/"+job+"/retry",null,null).statusCode());evidence.put("retryHttp",202);evidence.put("afterRetry",snapshot());assertEquals(2,jdbcTemplate.queryForObject("SELECT execution_round FROM task",Integer.class));assertNull(jdbcTemplate.queryForObject("SELECT current_attempt_id FROM task",Long.class));
            ClaimTaskResponse replacement=claim("new-round-owner");assertEquals(2,replacement.executionRound());assertNotEquals(source.inputFingerprint(),replacement.inputFingerprint());assertEquals(204,post("/api/v1/internal/attempts/"+replacement.attemptId()+"/start",5L,null).statusCode());var beforeStaleFinalize=snapshot();evidence.put("beforeStaleFinalize",beforeStaleFinalize);
            var denied=post(finalizePath(sourceFixture),1L,null);assertEquals(409,denied.statusCode());assertEquals("TASK_OWNERSHIP_INVALID",JSON.readTree(denied.body()).path("code").asString());
            var afterStaleFinalize=snapshot();evidence.put("afterStaleFinalize",afterStaleFinalize);
            assertEquals(beforeStaleFinalize,afterStaleFinalize,"과거 회차의 최초 결과 확정 거부는 Task·Attempt·Job·전송·결과의 전체 snapshot을 변경하면 안 됩니다.");
            assertEquals(0L,jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class));evidence.put("staleFinalizeHttp",409);evidence.put("staleFinalizeCode","TASK_OWNERSHIP_INVALID");
            Fixture replacementFixture=verified(replacement,5L,"fixture-new-round-version","f".repeat(64));assertEquals(200,post(finalizePath(replacementFixture),5L,null).statusCode());var completed=snapshot();assertEquals(1L,jdbcTemplate.queryForObject("SELECT count(*) FROM render_output",Long.class));assertEquals(replacement.attemptId(),jdbcTemplate.queryForObject("SELECT attempt_id FROM render_output",Long.class));
            assertEquals(409,post(finalizePath(sourceFixture),1L,null).statusCode());assertEquals(completed,snapshot());evidence.put("afterReplacementFinalize",completed);evidence.put("afterStaleReplay",snapshot());
            // 과거 status는 계속 과거의 사실이다. 이를 현재 실행 권한으로 재사용할 수 없다.
            assertEquals("fixture-source-version",materialized.path("verification").path("versionId").asString());assertEquals("VERIFIED",materialized.path("verification").path("state").asString());
            assertEquals(409,post(statusPath(sourceFixture),1L,sourceFixture.status()).statusCode());assertEquals(completed,snapshot());verifyNoInteractions(multipart);
            assertTrue(mockingDetails(gateway).getInvocations().stream().allMatch(call->call.getMethod().getName().equals("targetFingerprint")));evidence.put("putGatewayMethods",mockingDetails(gateway).getInvocations().stream().map(call->call.getMethod().getName()).toList());evidence.put("remoteSdkCalls",0);evidence.put("workerApplicationStarted",false);evidence.put("storageProof","MODEL_FIXTURE_NO_S3_NO_BYTES");evidence.put("status","PASS_PG_HTTP_TEST_CLOCK_ROUND_TOCTOU");evidence.put("finalDomainTime",clock.instant().toString());evidence.put("databaseWallTime",jdbcTemplate.queryForObject("SELECT CURRENT_TIMESTAMP",Timestamp.class).toInstant().toString());
        }catch(Exception|Error failure){primary=failure;evidence.put("status","FAIL");evidence.put("failureType",failure.getClass().getSimpleName());throw failure;}
        finally{
            try {
                if (jdbcTemplate != null) evidence.put("beforeCleanup", snapshot());
                // 전용 실행기만 기존 파일명을 사용한다. 전체 실행은 PUT 및 삭제 근거와 분리한다.
                boolean standalone = "true".equals(System.getenv("TEST_ROUND_TOCTOU_ONLY"))
                        && System.getenv("TEST_PUT_EVIDENCE") == null;
                Path target = root.resolve(standalone ? "observed.json" : "multipart-observed.json");
                Files.writeString(target, JSON.writeValueAsString(evidence), StandardOpenOption.CREATE_NEW);
            } catch (Exception capture) {
                if (primary != null) primary.addSuppressed(capture);
                else throw capture;
            }
            finally{if(context!=null)try{if(jdbcTemplate!=null)jdbcTemplate.execute("DROP SCHEMA "+schema+" CASCADE");}finally{context.close();}}
        }
    }
    private ClaimTaskResponse claim(String name)throws Exception {
        var registered=post("/api/v1/internal/workers/register",null,Map.of("name",name,"cpuCores",1,"memoryBytes",1024));assertEquals(201,registered.statusCode());long worker=JSON.readTree(registered.body()).path("workerId").longValue();
        assertEquals(200,post("/api/v1/internal/workers/"+worker+"/heartbeat",null,Map.of("availableSlots",1,"activeAttemptIds",List.of())).statusCode());
        var response=post("/api/v1/internal/tasks/claim",null,Map.of("workerId",worker));assertEquals(200,response.statusCode());return JSON.readValue(response.body(),ClaimTaskResponse.class);
    }
    private record Fixture(ClaimTaskResponse claim,UUID transfer,MultipartStatusRequest status){}
    private Fixture verified(ClaimTaskResponse claim,long worker,String version,String whole)throws Exception {
        var clock=context.getBean(ControlledDomainClock.class);var plan=new MultipartTransferRequest(new ResultTransferPutRequest(ResultTransfer.Purpose.NORMAL,claim.inputFingerprint(),claim.executionRound(),"EXR",6L*1024*1024,whole),List.of(new MultipartTransferRequest.Part(1,5L*1024*1024,"c".repeat(64)),new MultipartTransferRequest.Part(2,1024L*1024,"d".repeat(64))));
        var manifest=new MultipartCompletionRequest(List.of(new MultipartCompletionRequest.Part(1,5L*1024*1024,"c".repeat(64),"one"),new MultipartCompletionRequest.Part(2,1024L*1024,"d".repeat(64),"two")));UUID id=UUID.randomUUID();String key="attempt-results/"+claim.attemptId()+"/transfers/"+id;
        var transfer=new ResultTransfer(id,claim.taskId(),claim.attemptId(),claim.executionRound(),claim.inputFingerprint(),ResultTransfer.Purpose.NORMAL,"fixture-bucket",key,plan.metadata().fileSize(),"EXR",whole,clock.instant());
        transfer.reserveMultipart(JSON.writeValueAsString(plan),"e".repeat(64),clock.instant().plusSeconds(30),clock.instant());String upload="fixture-upload-"+claim.attemptId();transfer.multipartCreated(upload,clock.instant());transfer.reserveMultipartOperation(ResultTransfer.MultipartOperation.COMPLETING,JSON.writeValueAsString(manifest),clock.instant());
        var receipt=new LinkedHashMap<String,Object>();receipt.put("operation","COMPLETE");receipt.put("uploadId",upload);receipt.put("versionId",version);receipt.put("checksumType","COMPOSITE");receipt.put("checksum",MultipartEvidence.composite(plan));receipt.put("listParts",manifest.parts().stream().map(part->{var row=new LinkedHashMap<String,Object>();row.put("partNumber",part.partNumber());row.put("size",part.size());row.put("etag",part.etag());row.put("checksumSHA256",null);return row;}).toList());transfer.completeMultipartEvidence(version,MultipartEvidence.composite(plan),JSON.writeValueAsString(receipt),clock.instant());MultipartEvidence.requireVerifiedNormalTransfer(transfer);
        new TransactionTemplate(context.getBean(PlatformTransactionManager.class)).executeWithoutResult(tx->context.getBean(ResultTransferRepository.class).saveAndFlush(transfer));
        String target="http://127.0.0.1:9/fixture-bucket/"+key;String fingerprint=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(target.getBytes(StandardCharsets.UTF_8)));
        return new Fixture(claim,id,new MultipartStatusRequest(upload,fingerprint,plan,manifest));
    }
    private String statusPath(Fixture fixture){return "/api/v1/internal/attempts/"+fixture.claim().attemptId()+"/result-transfers/multipart/"+fixture.transfer()+"/status";}
    private String finalizePath(Fixture fixture){return "/api/v1/internal/attempts/"+fixture.claim().attemptId()+"/result-transfers/"+fixture.transfer()+"/finalize";}
    private HttpResponse<String> post(String path,Long worker,Object body)throws Exception{
        var request=HttpRequest.newBuilder(URI.create(base+path)).timeout(Duration.ofSeconds(10)).header("Authorization","Bearer temporary-internal-token").header("Content-Type","application/json");if(worker!=null)request.header("X-Worker-Id",worker.toString());
        return HTTP.send(request.POST(body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build(),HttpResponse.BodyHandlers.ofString());
    }
    private Map<String,Object> snapshot(){return Map.of("tasks",jdbcTemplate.queryForList("SELECT id,status,current_attempt_id,execution_round,retry_count,retry_available_at,updated_at FROM task"),"attempts",jdbcTemplate.queryForList("SELECT id,worker_id,status,execution_round,lease_expires_at,finished_at FROM task_attempt ORDER BY id"),"jobs",jdbcTemplate.queryForList("SELECT id,status,started_at,finished_at FROM job"),"transfers",jdbcTemplate.queryForList("SELECT id,attempt_id,state,version_id,storage_checksum_type,storage_checksum_value,worker_whole_sha256,verification_proof,row_version,updated_at FROM result_transfer ORDER BY created_at"),"outputs",jdbcTemplate.queryForList("SELECT id,attempt_id,result_transfer_id,storage_backend,storage_version_id,sha256,storage_checksum_type,storage_checksum_value,verification_proof,created_at FROM render_output"));}
}
