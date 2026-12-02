package io.rendergrid.server.diagnostics;

import io.rendergrid.server.domain.output.controller.ResultTransferFinalizeController;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

/** 실제 제출 코드/PG/S3의 파일 fixture다. commit 후 응답 대역과 실제 네트워크 유실을 구분한다. */
public final class WorkerMultipartFinalizeSmoke {
    private static final JsonMapper JSON=JsonMapper.builder().build();
    private static final List<Map<String,Object>> FINALIZE_EVENTS=new ArrayList<>();
    private static final AtomicInteger FINALIZES=new AtomicInteger();
    private WorkerMultipartFinalizeSmoke(){}
    public static void main(String[] args)throws Exception{
        Path root=Path.of(args[0]).toRealPath();String run=args[1];boolean failed=false;String stage="PREPARATION";var evidence=new LinkedHashMap<String,Object>();Path localReceipt=null;
        if(!Files.readString(root.resolve(".transfer-compare-owned")).equals(run))throw new IllegalArgumentException("새 전용 실행 소유권이 다릅니다.");
        var jdbc=jdbc();URI base=URI.create(System.getenv("TEST_SERVER_URL"));
        HttpResultTransferProbe.root=root;HttpResultTransferProbe.base=base;HttpResultTransferProbe.token=System.getenv("INTERNAL_API_TOKEN");HttpResultTransferProbe.jdbc=jdbc;
        try(HttpResultTransferProbe.Worker client=new HttpResultTransferProbe.Worker()){
            long worker=(Long)client.call("register",new Class<?>[]{Integer.class,Long.class},1,1024L*1024*1024);client.call("heartbeat",new Class<?>[]{long.class,List.class,Double.class,Long.class},worker,List.of(),null,null);
            HttpResultTransferProbe.projectId=jdbc.queryForObject("INSERT INTO project(name,archive_path,created_at) VALUES('normal-multipart-finalize','fixture/archive.zip',now()) RETURNING id",Long.class);
            long job=HttpResultTransferProbe.pending();Object task=client.call("claim",new Class<?>[]{long.class},worker);if(task==null)throw new IllegalStateException("초기 fixture 배정이 없습니다.");
            long attempt=((Number)WorkerMultipartSmoke.call(task,"attemptId")).longValue();client.call("start",new Class<?>[]{long.class,long.class},attempt,worker);
            Class<?> configuration=Class.forName("io.rendergrid.worker.SubmissionConfiguration");var factory=configuration.getDeclaredMethod("fromEnvironment",Map.class);factory.setAccessible(true);
            var settings=Map.of("WORKER_S3_DIRECT_TEST_ENABLED","true","WORKER_S3_MULTIPART_TEST_ENABLED","true","WORKER_S3_MULTIPART_THRESHOLD_BYTES","1048576","WORKER_S3_MULTIPART_PART_BYTES","5242880","WORKER_SUBMISSION_MAX_ATTEMPTS","8");
            Object config=factory.invoke(null,settings);Object recovery=WorkerMultipartSmoke.recovery(root.resolve("worker"),client.delegate,config);Object journal=WorkerMultipartSmoke.call(recovery,"journal");
            Path directory=(Path)WorkerMultipartSmoke.call(journal,"createDirectory",attempt);Object prepared=WorkerMultipartSmoke.call(journal,"prepare",task,worker,directory);
            Files.createDirectories(directory.resolve("output"));Files.copy(root.resolve("input.exr"),directory.resolve("output/result.exr"),StandardCopyOption.COPY_ATTRIBUTES);Object entry=WorkerMultipartSmoke.call(journal,"ready",prepared,"EXR");localReceipt=directory.resolve("s3-multipart-NORMAL.json");
            String expected=HttpResultTransferProbe.hash(Files.newInputStream(root.resolve("input.exr")));stage="TRANSFER_FINALIZE_AND_AUTHENTICATED_REPLAY";
            Exception lost=null;
            try{WorkerMultipartSmoke.call(recovery,"submit",entry,(BooleanSupplier)()->false);}catch(Exception expectedFailure){lost=expectedFailure;}
            if(lost==null||!containsHttp503(lost))throw new IllegalStateException("계획한 commit 후 HTTP503 응답을 확인하지 못했습니다.",lost);
            var intent=JSON.readTree(Files.readString(directory.resolve("s3-multipart-NORMAL.json")));
            if(!"FINISH_STARTED".equals(intent.path("stage").asString())||intent.path("held").asBoolean())throw new IllegalStateException("응답 실패 후 intent를 보존하지 못했습니다.");
            evidence.put("finishIntentAfterCommittedHttp503",intent);evidence.put("actualCommittedResponseHttp",503);
            var resumedSettings=new LinkedHashMap<>(settings);resumedSettings.put("WORKER_SUBMISSION_MAX_ATTEMPTS","10");
            Object resumedConfig=factory.invoke(null,resumedSettings);Object recreated=WorkerMultipartSmoke.recovery(root.resolve("worker"),client.delegate,resumedConfig);
            if(!(Boolean)WorkerMultipartSmoke.call(recreated,"recover"))throw new IllegalStateException("인증된 완료 lookup 뒤 claim 차단을 해제하지 못했습니다.");
            if(Files.exists(directory))throw new IllegalStateException("확정 ACK 뒤 저널이 남았습니다.");
            var snapshot=snapshot(jdbc,attempt);if(!"COMPLETED".equals(snapshot.get("task_status"))||!"COMPLETED".equals(snapshot.get("job_status"))||!"COMPLETED".equals(snapshot.get("attempt_status"))
                ||!"S3".equals(snapshot.get("storage_backend"))||!"TRUSTED_WORKER_MULTIPART".equals(snapshot.get("verification_proof"))||!"COMPOSITE".equals(snapshot.get("storage_checksum_type"))||!expected.equals(snapshot.get("sha256")))throw new IllegalStateException("최종 DB proof가 다릅니다.");
            var events=JSON.readTree(Files.readString(root.resolve("normal-finalize-observations.json")));if(events.size()!=2)throw new IllegalStateException("예상한 commit 후 응답 실패·정확 lookup 재개가 아닙니다.");
            evidence.put("finalizeEvents",events);evidence.put("completedDatabase",snapshot);evidence.put("settings",settings);evidence.put("journalRemovedAfterAck",true);
            stage="READER_EXACT_VERSION";
            try(HttpClient http=HttpClient.newHttpClient()){
                var response=http.send(HttpRequest.newBuilder(base.resolve("/api/v1/jobs/"+job+"/outputs/1/download")).timeout(Duration.ofSeconds(5)).GET().build(),HttpResponse.BodyHandlers.ofInputStream());
                String actual=HttpResultTransferProbe.hash(response.body());if(response.statusCode()!=200||!expected.equals(actual))throw new IllegalStateException("Reader SHA가 다릅니다.");evidence.put("readerHttp",response.statusCode());evidence.put("readerSha256",actual);
                var denied=http.send(HttpRequest.newBuilder(base.resolve("/api/v1/internal/attempts/"+attempt+"/result-transfers/"+snapshot.get("result_transfer_id")+"/finalize"))
                    .header("Authorization","Bearer "+System.getenv("INTERNAL_API_TOKEN")).header("X-Worker-Id",Long.toString(worker+1)).POST(HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.discarding());
                if(denied.statusCode()!=409||!snapshot.equals(snapshot(jdbc,attempt)))throw new IllegalStateException("잘못된 소유자의 재요청이 상태를 바꿨습니다.");evidence.put("wrongWorkerHttp",denied.statusCode());
            }
            stage="V21_ROLLBACK_ONLY_CONSTRAINT";constraint(jdbc,attempt,evidence);if(!snapshot.equals(snapshot(jdbc,attempt)))throw new IllegalStateException("rollback 제약 검사가 원 결과를 바꿨습니다.");
            evidence.put("workerApplication",false);evidence.put("newBlenderRender",false);evidence.put("osRestart",false);evidence.put("actualNetworkDrop",false);evidence.put("outcome","PASS");stage="DONE";
        }catch(Exception failure){failed=true;evidence.put("outcome","FAIL");var types=new ArrayList<String>();for(Throwable cause=failure;cause!=null&&types.size()<8;cause=cause.getCause()){types.add(cause.getClass().getSimpleName());if(cause instanceof SQLException sql)evidence.put("failureSqlState",sql.getSQLState());}evidence.put("failureTypes",types);}
        finally{
            evidence.put("lastStage",stage);try{evidence.put("jobsBeforeCleanup",jdbc.queryForList("SELECT id,status FROM job LIMIT 16"));evidence.put("outputsBeforeCleanup",jdbc.queryForList("SELECT id,storage_backend,verification_proof,storage_checksum_type FROM render_output LIMIT 16"));}catch(RuntimeException failure){failed=true;evidence.put("snapshotFailureType",failure.getClass().getSimpleName());}
            if(localReceipt!=null&&Files.isRegularFile(localReceipt))try{evidence.put("localReceiptBeforeCleanup",JSON.readTree(Files.readString(localReceipt)));}catch(RuntimeException failure){evidence.put("receiptReadFailureType",failure.getClass().getSimpleName());}
            Files.writeString(root.resolve("multipart-evidence.json"),JSON.writerWithDefaultPrettyPrinter().writeValueAsString(evidence));
        }
        if(failed)System.exit(1);
    }
    static boolean containsHttp503(Throwable failure)throws Exception{
        if(failure.getClass().getSimpleName().equals("WorkerApiException")&&Integer.valueOf(503).equals(WorkerMultipartSmoke.call(failure,"statusCode")))return true;
        if(failure.getCause()!=null&&containsHttp503(failure.getCause()))return true;
        for(Throwable previous:failure.getSuppressed())if(containsHttp503(previous))return true;return false;
    }
    static JdbcTemplate jdbc(){return new JdbcTemplate(new DriverManagerDataSource(System.getenv("TEST_DB_URL"),"rendergrid",System.getenv("TEST_DB_PASSWORD")));}
    static Map<String,Object> snapshot(JdbcTemplate jdbc,long attempt){return MultipartServerSmoke.safeRow(jdbc.queryForMap("""
        SELECT o.id,o.result_transfer_id,o.storage_backend,o.storage_bucket,o.storage_object_key,o.storage_version_id,o.sha256,o.verification_proof,o.storage_checksum_type,o.storage_checksum_value,o.created_at,
            t.status AS task_status,t.updated_at AS task_updated_at,a.status AS attempt_status,a.finished_at AS attempt_finished_at,j.status AS job_status,j.finished_at AS job_finished_at,
            r.row_version AS transfer_row_version,r.updated_at AS transfer_updated_at
        FROM render_output o JOIN task t ON t.id=o.task_id JOIN task_attempt a ON a.id=o.attempt_id JOIN job j ON j.id=t.job_id JOIN result_transfer r ON r.id=o.result_transfer_id WHERE o.attempt_id=?
        """,attempt));}
    static void constraint(JdbcTemplate jdbc,long attempt,Map<String,Object> evidence)throws Exception{
        try(var connection=DriverManager.getConnection(System.getenv("TEST_DB_URL"),"rendergrid",System.getenv("TEST_DB_PASSWORD"))){
            connection.setAutoCommit(false);
            try(var update=connection.prepareStatement("UPDATE render_output SET verification_proof='AUTHORIZED_SINGLE_PUT',storage_checksum_type=NULL WHERE attempt_id=?")){update.setLong(1,attempt);if(update.executeUpdate()!=1)throw new IllegalStateException("기존 PUT nullable 형태를 검사하지 못했습니다.");}finally{connection.rollback();}
            for(String assignment:List.of("verification_proof='STORAGE_CHECKSUM'","storage_checksum_type=NULL")){
                try(var update=connection.prepareStatement("UPDATE render_output SET "+assignment+" WHERE attempt_id=?")){
                    update.setLong(1,attempt);update.executeUpdate();throw new IllegalStateException("잘못된 Output proof가 허용됐습니다.");
                }catch(SQLException expected){if(!"23514".equals(expected.getSQLState()))throw expected;}
                finally{connection.rollback();}
            }
        }
        evidence.put("v21RollbackOnlyPutNullableAndTwoInvalidChecks",true);
    }
    @TestConfiguration(proxyBeanMethods=false)
    public static class PostCommitFault {
        @Bean static BeanPostProcessor finalizeResponse(){return new BeanPostProcessor(){
            @Override public Object postProcessAfterInitialization(Object bean,String name){
                if(!(bean instanceof ResultTransferFinalizeController))return bean;ProxyFactory proxy=new ProxyFactory(bean);proxy.setProxyTargetClass(true);
                proxy.addAdvice((MethodInterceptor)call->{
                    if(!call.getMethod().getName().equals("finalizeNormal"))return call.proceed();Path root=Path.of(System.getenv("TEST_MULTIPART_ROOT"));
                    String beforeSdk=Files.readString(root.resolve("server-sdk-observations.json"));Object response=call.proceed();
                    if(TransactionSynchronizationManager.isActualTransactionActive()||!beforeSdk.equals(Files.readString(root.resolve("server-sdk-observations.json"))))throw new IllegalStateException("finalize TX 종료/외부 I/O 경계가 다릅니다.");
                    int count=FINALIZES.incrementAndGet();if(count>4)throw new IllegalStateException("검증용 finalize 호출 상한을 넘었습니다.");var row=snapshot(jdbc(),((Number)call.getArguments()[0]).longValue());
                    if(count>1&&!row.equals(FINALIZE_EVENTS.getFirst().get("database")))throw new IllegalStateException("인증된 완료 lookup이 행이나 시각을 바꿨습니다.");
                    FINALIZE_EVENTS.add(Map.of("call",count,"database",row,"transactionActiveAfterReturn",false,"storageCallsChanged",false,"responseStatus",count==1?503:200));
                    Files.writeString(root.resolve("normal-finalize-observations.json"),JSON.writerWithDefaultPrettyPrinter().writeValueAsString(FINALIZE_EVENTS));
                    return count==1?ResponseEntity.status(503).body(Map.of("code","TEST_POST_COMMIT_RESPONSE_FAILURE")):response;
                });return proxy.getProxy();
            }
        };}
    }
}
