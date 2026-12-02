package io.rendergrid.server.diagnostics;

import io.rendergrid.server.domain.output.repository.MultipartReceiptRepository;
import io.rendergrid.server.domain.output.service.S3MultipartGateway;
import io.rendergrid.server.domain.output.service.S3PutGateway;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import software.amazon.awssdk.services.s3.model.ListPartsResponse;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 실제 API·PG·S3를 사용한다. 초기 Job만 SQL fixture이며 Worker 프로세스나 Blender를 실행하지 않는다. */
public final class MultipartServerSmoke {
    static final JsonMapper JSON=JsonMapper.builder().build();
    static Path root;
    static URI base;
    static String token;
    static JdbcTemplate jdbc;
    static long workerId;
    static final Map<String,Object> evidence=new LinkedHashMap<>();
    static final List<Map<String,Object>> httpEvents=new ArrayList<>();
    static final List<Map<String,Object>> sdkEvents=new ArrayList<>();
    private MultipartServerSmoke(){}
    public static void main(String[] args)throws Exception {
        root=Path.of(args[0]).toRealPath();String run=args[1];
        if(!Files.readString(root.resolve(".transfer-compare-owned")).equals(run))throw new IllegalArgumentException("전용 실행 소유권이 다릅니다.");
        base=URI.create(System.getenv("TEST_SERVER_URL"));token=System.getenv("INTERNAL_API_TOKEN");
        jdbc=new JdbcTemplate(new DriverManagerDataSource(System.getenv("TEST_DB_URL"),"rendergrid",System.getenv("TEST_DB_PASSWORD")));
        HttpResultTransferProbe.root=root;HttpResultTransferProbe.base=base;HttpResultTransferProbe.token=token;HttpResultTransferProbe.jdbc=jdbc;
        Throwable primary=null;phase("PREPARATION");
        try(HttpResultTransferProbe.Worker worker=new HttpResultTransferProbe.Worker()){
            workerId=registerReady(worker);
            HttpResultTransferProbe.projectId=jdbc.queryForObject("INSERT INTO project(name,archive_path,created_at) VALUES('multipart','fixture/archive.zip',now()) RETURNING id",Long.class);
            Path input=root.resolve("input.exr");String whole=HttpResultTransferProbe.hash(Files.newInputStream(input));
            List<Map<String,Object>> parts=new ArrayList<>();List<Path> files=new ArrayList<>();
            try(var in=Files.newInputStream(input)){
                for(int n=1;;n++){
                    byte[] bytes=in.readNBytes(5*1024*1024);if(bytes.length==0)break;
                    Path file=root.resolve("part-"+n);Files.write(file,bytes);files.add(file);
                    parts.add(Map.of("partNumber",n,"size",bytes.length,"sha256",HttpResultTransferProbe.hash(Files.newInputStream(file))));
                }
            }
            evidence.put("inputBytes",Files.size(input));evidence.put("workerWholeSha256",whole);evidence.put("parts",parts);
            if("true".equals(System.getenv("TEST_MULTIPART_REMAINING_GATES"))){
                remainingGates(worker,input,whole,parts);evidence.put("outcome","PASS");return;
            }
            phase("CLAIM_START_STOPPED_FIXTURE");long job=HttpResultTransferProbe.pending();Object task=assign(worker,input);long attempt=number(task,"attemptId");
            evidence.put("attemptId",attempt);evidence.put("jobId",job);
            // 기존 컬럼만 쓰는 SQL fixture다. V20 이전 행에 새 필드가 없던 nullable 형태를 재조회한다.
            UUID legacy=UUID.randomUUID();jdbc.update("""
                INSERT INTO result_transfer(id,task_id,attempt_id,execution_round,input_fingerprint,purpose,bucket,object_key,expected_size,file_format,worker_whole_sha256,state,created_at,updated_at)
                VALUES(?,?,?,1,?,'NORMAL','legacy-fixture',?,?,'EXR',?,'ISSUED',now(),now())
                """,legacy,number(task,"taskId"),attempt,task.getClass().getMethod("inputFingerprint").invoke(task),"legacy/"+legacy,Files.size(input),whole);
            var legacyRow=jdbc.queryForMap("SELECT upload_mode,multipart_plan,multipart_operation,multipart_receipt FROM result_transfer WHERE id=?",legacy);
            require("PUT".equals(legacyRow.get("upload_mode"))&&legacyRow.get("multipart_plan")==null&&legacyRow.get("multipart_operation")==null&&legacyRow.get("multipart_receipt")==null,"기존 PUT nullable 형태가 바뀌었습니다.");
            evidence.put("legacyPutNullableSqlFixture",legacyRow);
            Map<String,Object> request=plan(task,input,whole,parts);
            String prefix="/api/v1/internal/attempts/"+attempt+"/result-transfers/multipart";
            phase("MULTIPART_CREATE");JsonNode created=post(prefix,request,200);String id=created.get("transferId").asString();
            evidence.put("transferId",id);phase("UPLOAD_PARTS");
            List<Map<String,Object>> manifest=new ArrayList<>();int i=0;
            try(HttpClient http=HttpClient.newHttpClient()){
                for(JsonNode part:created.get("parts")){
                    var builder=HttpRequest.newBuilder(URI.create(part.get("uploadUrl").asString())).timeout(Duration.ofSeconds(5));
                    part.get("requiredHeaders").properties().forEach(e->{if(!List.of("host","content-length").contains(e.getKey().toLowerCase()))for(JsonNode value:e.getValue())builder.header(e.getKey(),value.asString());});
                    var response=http.send(builder.PUT(HttpRequest.BodyPublishers.ofFile(files.get(i))).build(),HttpResponse.BodyHandlers.discarding());
                    event("UPLOAD_PART_"+(i+1),response.statusCode(),null);require(response.statusCode()==200,"UploadPart 응답이 다릅니다.");
                    Map<String,Object> item=new LinkedHashMap<>(parts.get(i++));item.put("etag",response.headers().firstValue("etag").orElseThrow());manifest.add(item);
                }
            }
            evidence.put("orderedManifest",manifest);phase("COMPLETE_EXACT_HEAD");
            var finished=post(prefix+"/"+id+"/complete",Map.of("parts",manifest),200);
            require("VERIFIED".equals(finished.get("state").asString())&&"COMPOSITE".equals(finished.get("checksumType").asString()),"검증 근거가 다릅니다.");
            var before=jdbc.queryForMap("SELECT state,row_version,updated_at,version_id,storage_checksum_value,worker_whole_sha256,multipart_receipt,multipart_operation FROM result_transfer WHERE id=?",UUID.fromString(id));
            evidence.put("verifiedDatabase",safeRow(before));phase("DUPLICATE_AND_CONFLICT");
            post(prefix+"/"+id+"/complete",Map.of("parts",manifest),200);
            var wrong=new ArrayList<>(manifest);var changed=new LinkedHashMap<>(wrong.getFirst());changed.put("etag","conflicting-fixture-etag");wrong.set(0,changed);
            post(prefix+"/"+id+"/complete",Map.of("parts",wrong),409);
            require(before.equals(jdbc.queryForMap("SELECT state,row_version,updated_at,version_id,storage_checksum_value,worker_whole_sha256,multipart_receipt,multipart_operation FROM result_transfer WHERE id=?",UUID.fromString(id))),"재요청이 영속 근거를 변경했습니다.");
            JsonNode sdk=JSON.readTree(Files.readString(root.resolve("server-sdk-observations.json")));
            require(sdkCount(sdk,"complete_ENTER")==1&&sdkCount(sdk,"headVersion_ENTER")==1&&sdkCount(sdk,"getVersion_ENTER")==0,"완료 재요청이 외부 검증을 반복했습니다.");
            evidence.put("duplicateExternalCompleteCalls",0);evidence.put("duplicateExternalHeadCalls",0);
            post("/api/v1/internal/attempts/"+attempt+"/result-transfers/"+id+"/finalize",Map.of(),409);
            require("RUNNING".equals(jdbc.queryForObject("SELECT status FROM task WHERE job_id=?",String.class,job))&&jdbc.queryForObject("SELECT count(*) FROM render_output",Long.class)==0,"Multipart가 Task를 완료했습니다.");
            evidence.put("completed",finished);evidence.put("duplicateUnchanged",true);evidence.put("taskStillRunning",true);evidence.put("serverGetRequests",0);
            // 외부 Create가 성공한 직후 실제 취소·삭제를 수행하고, 늦은 uploadId가 기존 HELD 안에만 남는지 검사한다.
            phase("DELETE_AFTER_VERIFIED");post("/api/v1/jobs/"+job+"/cancel",Map.of(),202);confirmFixtureCancellation(worker,attempt);delete(job);
            worker.call("heartbeat",new Class<?>[]{long.class,List.class,Double.class,Long.class},workerId,List.of(),null,null);
            long secondJob=HttpResultTransferProbe.pending();Object next=assign(worker,input);long nextAttempt=number(next,"attemptId");
            phase("DELETE_DURING_CREATE");Map<String,Object> nextPlan=plan(next,input,whole,parts);Files.writeString(root.resolve("arm-create"),"once");
            try(var executor=Executors.newSingleThreadExecutor()){
                var future=executor.submit(()->post("/api/v1/internal/attempts/"+nextAttempt+"/result-transfers/multipart",nextPlan,503));
                try{
                    long deadline=System.nanoTime()+Duration.ofSeconds(8).toNanos();
                    while(!Files.exists(root.resolve("create-entered"))&&System.nanoTime()<deadline)Thread.sleep(20);
                    require(Files.exists(root.resolve("create-entered")),"외부 Create 관측 지점에 도달하지 않았습니다.");
                    post("/api/v1/jobs/"+secondJob+"/cancel",Map.of(),202);confirmFixtureCancellation(worker,nextAttempt);delete(secondJob);
                }finally{Files.writeString(root.resolve("release-create"),"release");}
                future.get(10,TimeUnit.SECONDS);
            }
            var held=jdbc.queryForMap("SELECT transfer_id,source_snapshot::text AS snapshot FROM held_result_transfer WHERE source_snapshot->>'attempt_id'=?",Long.toString(nextAttempt));
            JsonNode snapshot=JSON.readTree(held.get("snapshot").toString());require(snapshot.has("late_multipart_receipt")&&!snapshot.get("late_multipart_receipt").get("uploadId").isNull(),"삭제 후 관측이 보존되지 않았습니다.");
            var repository=new MultipartReceiptRepository(jdbc);String retained=snapshot.get("late_multipart_receipt").toString();
            UUID heldId=(UUID)held.get("transfer_id");String bucket=snapshot.get("bucket").asString(),key=snapshot.get("object_key").asString();
            require(repository.retain(heldId,bucket,key,"CREATING",retained),"동일 관측 재요청이 거부됐습니다.");
            require(!repository.retain(heldId,bucket,key,"CREATING","{\"operation\":\"OTHER\"}"),"다른 관측이 기존 근거를 덮었습니다.");
            evidence.put("lateReceiptAfterRealJobDeletion",true);evidence.put("lateReceiptCompareAndSetChecked",true);evidence.put("lateReceipt",snapshot.get("late_multipart_receipt"));
            // 새 정상 전송은 서버 Abort 이후 HELD/ABORTED이며 중복 Abort는 행을 바꾸지 않는다.
            worker.call("heartbeat",new Class<?>[]{long.class,List.class,Double.class,Long.class},workerId,List.of(),null,null);
            phase("ABORT");HttpResultTransferProbe.pending();Object third=assign(worker,input);long thirdAttempt=number(third,"attemptId");
            String thirdPrefix="/api/v1/internal/attempts/"+thirdAttempt+"/result-transfers/multipart";
            var abortable=post(thirdPrefix,plan(third,input,whole,parts),200);String abortId=abortable.get("transferId").asString();
            var aborted=post(thirdPrefix+"/"+abortId+"/abort",Map.of(),200);post(thirdPrefix+"/"+abortId+"/abort",Map.of(),200);
            require("HELD".equals(aborted.get("state").asString())&&"ABORTED".equals(aborted.get("operation").asString()),"Abort 보존 상태가 다릅니다.");
            evidence.put("abort",aborted);phase("DONE");evidence.put("outcome","PASS");
        }catch(Exception|Error failure){primary=failure;evidence.put("outcome","FAIL");evidence.put("failureType",failure.getClass().getSimpleName());throw failure;}
        finally{
            try{
                evidence.put("databaseBeforeCleanup",jdbc.queryForList("SELECT id,state,upload_mode,multipart_operation,row_version,version_id,storage_checksum_type,storage_checksum_value FROM result_transfer ORDER BY created_at LIMIT 16"));
                evidence.put("jobsBeforeCleanup",jdbc.queryForList("SELECT id,status FROM job ORDER BY id LIMIT 16"));
                evidence.put("tasksBeforeCleanup",jdbc.queryForList("SELECT id,status,current_attempt_id,execution_round FROM task ORDER BY id LIMIT 16"));
                evidence.put("attemptsBeforeCleanup",jdbc.queryForList("SELECT id,status,worker_id,stop_requested_at,stop_confirmed_at,execution_stopped_at FROM task_attempt ORDER BY id LIMIT 16").stream().map(MultipartServerSmoke::safeRow).toList());
                evidence.put("heldCount",jdbc.queryForObject("SELECT count(*) FROM held_result_transfer",Long.class));
                evidence.put("renderOutputCount",jdbc.queryForObject("SELECT count(*) FROM render_output",Long.class));
            }catch(RuntimeException failure){evidence.put("snapshotFailureType",failure.getClass().getSimpleName());if(primary!=null)primary.addSuppressed(failure);else throw failure;}
            finally{evidence.put("httpEvents",httpEvents);Files.writeString(root.resolve("multipart-evidence.json"),JSON.writerWithDefaultPrettyPrinter().writeValueAsString(evidence));}
        }
    }
    /** 이미 실제 통과한 Complete는 반복하지 않고, 미완료 세션 중단과 늦은 Create 관측만 검증한다. */
    static void remainingGates(HttpResultTransferProbe.Worker worker,Path input,String whole,List<Map<String,Object>> parts)throws Exception{
        evidence.put("mode","REMAINING_GATES");phase("ABORT_CREATE");
        long job=HttpResultTransferProbe.pending();Object task=assign(worker,input);long attempt=number(task,"attemptId");
        String prefix="/api/v1/internal/attempts/"+attempt+"/result-transfers/multipart";
        JsonNode created=post(prefix,plan(task,input,whole,parts),200);UUID id=UUID.fromString(created.get("transferId").asString());
        var issued=jdbc.queryForMap("SELECT state,multipart_operation,multipart_upload_id,version_id,row_version,updated_at FROM result_transfer WHERE id=?",id);
        require("ISSUED".equals(issued.get("state"))&&"READY".equals(issued.get("multipart_operation"))&&issued.get("multipart_upload_id")!=null&&issued.get("version_id")==null,"미완료 세션이 아닙니다.");
        phase("ABORT_AND_DUPLICATE");JsonNode aborted=post(prefix+"/"+id+"/abort",Map.of(),200);
        var before=jdbc.queryForMap("SELECT state,multipart_operation,multipart_upload_id,version_id,row_version,updated_at,multipart_receipt FROM result_transfer WHERE id=?",id);
        post(prefix+"/"+id+"/abort",Map.of(),200);
        var after=jdbc.queryForMap("SELECT state,multipart_operation,multipart_upload_id,version_id,row_version,updated_at,multipart_receipt FROM result_transfer WHERE id=?",id);
        require(before.equals(after)&&"HELD".equals(after.get("state"))&&"ABORTED".equals(after.get("multipart_operation"))&&after.get("version_id")==null,"Abort 또는 중복 상태가 다릅니다.");
        evidence.put("abortIssued",safeRow(issued));evidence.put("abortBeforeReplay",safeRow(before));evidence.put("abortAfterReplay",safeRow(after));evidence.put("abortResponse",aborted);
        JsonNode sdk=JSON.readTree(Files.readString(root.resolve("server-sdk-observations.json")));
        require(sdkCount(sdk,"abort_ENTER")==1&&sdkCount(sdk,"complete_ENTER")==0&&sdkCount(sdk,"getVersion_ENTER")==0,"미완료 Abort 호출 범위가 다릅니다.");
        evidence.put("abortGatewayEntries",1);phase("CANCEL_ACK_DELETE_ABORTED");
        post("/api/v1/jobs/"+job+"/cancel",Map.of(),202);confirmFixtureCancellation(worker,attempt);
        evidence.put("abortTerminalBeforeDelete",terminal(job,attempt));delete(job);
        JsonNode abortHeld=heldSnapshot(id);
        require("ABORTED".equals(abortHeld.get("multipart_operation").asString())&&"HELD".equals(abortHeld.get("state").asString())
            &&issued.get("multipart_upload_id").equals(abortHeld.get("multipart_upload_id").asString()),"중단 세션의 삭제 소유권이 다릅니다.");
        requireAbsent(job,id);evidence.put("abortHeldSnapshot",abortHeld);

        worker.call("heartbeat",new Class<?>[]{long.class,List.class,Double.class,Long.class},workerId,List.of(),null,null);
        phase("LATE_CREATE_ENTER");long lateJob=HttpResultTransferProbe.pending();Object next=assign(worker,input);long nextAttempt=number(next,"attemptId");
        Map<String,Object> latePlan=plan(next,input,whole,parts);Files.writeString(root.resolve("arm-create"),"once");
        UUID lateId;JsonNode original;
        try(var executor=Executors.newSingleThreadExecutor()){
            var future=executor.submit(()->post("/api/v1/internal/attempts/"+nextAttempt+"/result-transfers/multipart",latePlan,503));
            try{
                long deadline=System.nanoTime()+Duration.ofSeconds(8).toNanos();
                while(!Files.exists(root.resolve("create-entered"))&&System.nanoTime()<deadline)Thread.sleep(20);
                require(Files.exists(root.resolve("create-entered")),"실제 Create 응답 후 관측 지점이 없습니다.");
                var pending=jdbc.queryForMap("SELECT id,state,multipart_operation,multipart_upload_id FROM result_transfer WHERE attempt_id=? AND upload_mode='MULTIPART'",nextAttempt);
                require("ISSUED".equals(pending.get("state"))&&"CREATING".equals(pending.get("multipart_operation"))&&pending.get("multipart_upload_id")==null,"Create 진행권이 다릅니다.");
                lateId=(UUID)pending.get("id");evidence.put("lateCreateReserved",safeRow(pending));phase("CANCEL_ACK_DELETE_DURING_CREATE");
                post("/api/v1/jobs/"+lateJob+"/cancel",Map.of(),202);confirmFixtureCancellation(worker,nextAttempt);
                evidence.put("lateTerminalBeforeDelete",terminal(lateJob,nextAttempt));delete(lateJob);
                requireAbsent(lateJob,lateId);original=heldSnapshot(lateId);
                require(!original.has("late_multipart_receipt"),"외부 응답 전에 늦은 관측이 생겼습니다.");
                evidence.put("heldBeforeLateResponse",original);
            }finally{Files.writeString(root.resolve("release-create"),"release");}
            future.get(10,TimeUnit.SECONDS);
        }
        phase("LATE_RECEIPT_CAS");JsonNode current=heldSnapshot(lateId);JsonNode receipt=current.get("late_multipart_receipt");
        require(receipt!=null&&!receipt.get("uploadId").isNull()&&!receipt.get("uploadId").asString().isBlank(),"늦은 uploadId가 보존되지 않았습니다.");
        String without=jdbc.queryForObject("SELECT (source_snapshot-'late_multipart_receipt')::text FROM held_result_transfer WHERE transfer_id=?",String.class,lateId);
        require(original.equals(JSON.readTree(without)),"원 소유권 snapshot이 바뀌었습니다.");
        var repository=new MultipartReceiptRepository(jdbc);String bucket=current.get("bucket").asString(),key=current.get("object_key").asString();
        String stable=current.toString();String retained=receipt.toString();
        require(repository.retain(lateId,bucket,key,"CREATING",retained),"동일 관측 재요청이 거부됐습니다.");
        require(!repository.retain(lateId,bucket,key,"CREATING","{\"operation\":\"OTHER\"}"),"다른 관측이 덮어썼습니다.");
        require(!repository.retain(lateId,"other-fixture-bucket",key,"CREATING",retained),"다른 bucket이 허용됐습니다.");
        require(!repository.retain(lateId,bucket,key+"-other","CREATING",retained),"다른 key가 허용됐습니다.");
        require(!repository.retain(lateId,bucket,key,"READY",retained),"다른 operation이 허용됐습니다.");
        require(stable.equals(heldSnapshot(lateId).toString()),"CAS 음성 재요청이 원장을 바꿨습니다.");
        requireAbsent(lateJob,lateId);evidence.put("heldAfterLateResponse",current);evidence.put("lateReceiptCasPositiveAndFourNegative",true);
        evidence.put("normalCompleteRepeated",false);phase("DONE");
    }
    static JsonNode heldSnapshot(UUID id){return JSON.readTree(jdbc.queryForObject("SELECT source_snapshot::text FROM held_result_transfer WHERE transfer_id=?",String.class,id));}
    static void requireAbsent(long job,UUID id){
        require(jdbc.queryForObject("SELECT count(*) FROM job WHERE id=?",Long.class,job)==0&&jdbc.queryForObject("SELECT count(*) FROM result_transfer WHERE id=?",Long.class,id)==0,"삭제된 도메인이나 전송이 부활했습니다.");
    }
    static Map<String,Object> terminal(long job,long attempt){
        var row=jdbc.queryForMap("""
            SELECT j.status AS job_status,t.status AS task_status,a.status AS attempt_status,a.execution_stopped_at,a.stop_confirmed_at
            FROM job j JOIN task t ON t.job_id=j.id JOIN task_attempt a ON a.task_id=t.id WHERE j.id=? AND a.id=?
            """,job,attempt);
        require(List.of("job_status","task_status","attempt_status").stream().allMatch(key->"CANCELLED".equals(row.get(key))),"삭제 전 종료 상태가 아닙니다.");
        return safeRow(row);
    }
    /** 등록만으로 슬롯이 열리지 않는다. 첫 claim 전에 제품 Heartbeat로 가용 슬롯을 보고한다. */
    static long registerReady(HttpResultTransferProbe.Worker worker)throws Exception{
        long id=(Long)worker.call("register",new Class<?>[]{Integer.class,Long.class},1,1024L*1024*1024);
        worker.call("heartbeat",new Class<?>[]{long.class,List.class,Double.class,Long.class},id,List.of(),null,null);
        return id;
    }
    /** 렌더 프로세스가 없는 fixture의 기존 cancelled API 확인이다. 실제 Blender 중단 실증이 아니다. */
    static void confirmFixtureCancellation(HttpResultTransferProbe.Worker worker,long attempt)throws Exception{
        require("CANCELLED".equals(worker.call("cancelled",new Class<?>[]{long.class,long.class},attempt,workerId)),"fixture 취소 확인이 완료되지 않았습니다.");
    }
    static Object assign(HttpResultTransferProbe.Worker worker,Path input)throws Exception{
        Object task=worker.call("claim",new Class<?>[]{long.class},workerId);require(task!=null,"배정이 없습니다.");
        worker.call("start",new Class<?>[]{long.class,long.class},number(task,"attemptId"),workerId);
        Object entry=HttpResultTransferProbe.entry(task,workerId,input,"EXR");worker.call("stopped",new Class<?>[]{entry.getClass()},entry);return task;
    }
    static Map<String,Object> plan(Object task,Path input,String whole,List<Map<String,Object>> parts)throws Exception{
        return Map.of("metadata",Map.of("purpose","NORMAL","inputFingerprint",task.getClass().getMethod("inputFingerprint").invoke(task),"executionRound",number(task,"executionRound"),"fileFormat","EXR","fileSize",Files.size(input),"sha256",whole),"parts",parts);
    }
    static long number(Object value,String field)throws Exception{return ((Number)value.getClass().getMethod(field).invoke(value)).longValue();}
    static JsonNode post(String path,Object body,int status)throws Exception{
        try(HttpClient client=HttpClient.newHttpClient()){
            var response=client.send(HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(15)).header("X-Worker-Id",Long.toString(workerId))
                .header("Authorization","Bearer "+token).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build(),HttpResponse.BodyHandlers.ofString());
            JsonNode parsed=response.body().isBlank()?JSON.nullNode():JSON.readTree(response.body());
            event("CONTROL",response.statusCode(),parsed.has("code")?parsed.get("code").asString():null);
            evidence.put("lastHttpStatus",response.statusCode());require(response.statusCode()==status,"검증 API 응답이 다릅니다.");return parsed;
        }
    }
    static void delete(long job)throws Exception{
        try(HttpClient client=HttpClient.newHttpClient()){
            var response=client.send(HttpRequest.newBuilder(base.resolve("/api/v1/jobs/"+job)).DELETE().build(),HttpResponse.BodyHandlers.ofString());
            JsonNode parsed=response.body().isBlank()?JSON.nullNode():JSON.readTree(response.body());
            event("DELETE_JOB",response.statusCode(),parsed.has("code")?parsed.get("code").asString():null);
            require(response.statusCode()==204,"삭제 응답이 다릅니다.");
        }
    }
    static void require(boolean value,String message){if(!value)throw new IllegalStateException(message);}
    static void phase(String value)throws Exception{evidence.put("lastStage",value);Files.writeString(root.resolve("multipart-progress.json"),JSON.writeValueAsString(Map.of("stage",value)));}
    static synchronized void event(String label,int status,String code){
        require(httpEvents.size()<64,"HTTP 관측 상한을 넘었습니다.");Map<String,Object> row=new LinkedHashMap<>();row.put("label",label);row.put("status",status);row.put("errorCode",code);httpEvents.add(row);
    }
    static Map<String,Object> safeRow(Map<String,Object> row){
        Map<String,Object> result=new LinkedHashMap<>();row.forEach((key,value)->result.put(key,value==null?null:value.toString()));return result;
    }
    static int sdkCount(JsonNode rows,String method){int count=0;for(JsonNode row:rows)if(method.equals(row.get("method").asString()))count++;return count;}
    static synchronized void sdkEvent(String method,Object result)throws Exception{
        require(sdkEvents.size()<64,"SDK 관측 상한을 넘었습니다.");Map<String,Object> row=new LinkedHashMap<>();row.put("method",method);row.put("transactionActive",TransactionSynchronizationManager.isActualTransactionActive());
        if(result instanceof ListPartsResponse listed){row.put("parts",listed.parts().stream().map(part->{Map<String,Object> fields=new LinkedHashMap<>();fields.put("partNumber",part.partNumber());fields.put("size",part.size());fields.put("etag",part.eTag());fields.put("checksumSHA256",part.checksumSHA256());return fields;}).toList());row.put("truncated",listed.isTruncated());}
        if(result instanceof CompleteMultipartUploadResponse completed){row.put("versionId",completed.versionId());row.put("checksumType",completed.checksumTypeAsString());row.put("checksumSHA256",completed.checksumSHA256());row.put("status",completed.sdkHttpResponse().statusCode());}
        if(result instanceof HeadObjectResponse head){row.put("versionId",head.versionId());row.put("checksumType",head.checksumTypeAsString());row.put("checksumSHA256",head.checksumSHA256());row.put("contentLength",head.contentLength());row.put("status",head.sdkHttpResponse().statusCode());}
        sdkEvents.add(row);Files.writeString(Path.of(System.getenv("TEST_MULTIPART_ROOT")).resolve("server-sdk-observations.json"),JSON.writerWithDefaultPrettyPrinter().writeValueAsString(sdkEvents));
    }

    @TestConfiguration(proxyBeanMethods=false)
    public static class FaultConfiguration {
        @Bean static BeanPostProcessor multipartCreatePause(){return new BeanPostProcessor(){
            @Override public Object postProcessAfterInitialization(Object bean,String name){
                if(!(bean instanceof S3MultipartGateway)&&!(bean instanceof S3PutGateway))return bean;
                ProxyFactory factory=new ProxyFactory(bean);factory.setProxyTargetClass(true);
                factory.addAdvice((MethodInterceptor)call->{
                    String method=call.getMethod().getName();
                    if(List.of("create","list","complete","abort","requireVersioning","headVersion","getVersion").contains(method)){
                        require(!TransactionSynchronizationManager.isActualTransactionActive(),"외부 저장소 호출이 DB TX 안입니다.");
                        sdkEvent(method+"_ENTER",null);
                    }
                    Object result=call.proceed();
                    if(List.of("create","list","complete","abort","requireVersioning","headVersion","getVersion").contains(method))sdkEvent(method+"_RETURN",result);
                    Path directory=Path.of(System.getenv("TEST_MULTIPART_ROOT"));
                    if(call.getMethod().getName().equals("create")&&Files.deleteIfExists(directory.resolve("arm-create"))){
                        Files.writeString(directory.resolve("create-entered"),"entered");long deadline=System.nanoTime()+Duration.ofSeconds(10).toNanos();
                        while(!Files.exists(directory.resolve("release-create"))&&System.nanoTime()<deadline)Thread.sleep(20);
                        if(!Files.exists(directory.resolve("release-create")))throw new IllegalStateException("삭제 경합 관측 해제가 없습니다.");
                    }
                    return result;
                });return factory.getProxy();
            }
        };}
    }
}
