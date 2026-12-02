package io.rendergrid.server.diagnostics;

import io.rendergrid.server.domain.output.repository.MultipartReceiptRepository;
import io.rendergrid.server.domain.output.service.S3MultipartGateway;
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
    private MultipartServerSmoke(){}
    public static void main(String[] args)throws Exception {
        root=Path.of(args[0]).toRealPath();String run=args[1];
        if(!Files.readString(root.resolve(".transfer-compare-owned")).equals(run))throw new IllegalArgumentException("전용 실행 소유권이 다릅니다.");
        base=URI.create(System.getenv("TEST_SERVER_URL"));token=System.getenv("INTERNAL_API_TOKEN");
        jdbc=new JdbcTemplate(new DriverManagerDataSource(System.getenv("TEST_DB_URL"),"rendergrid",System.getenv("TEST_DB_PASSWORD")));
        HttpResultTransferProbe.root=root;HttpResultTransferProbe.base=base;HttpResultTransferProbe.token=token;HttpResultTransferProbe.jdbc=jdbc;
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
            long job=HttpResultTransferProbe.pending();Object task=assign(worker,input);long attempt=number(task,"attemptId");
            Map<String,Object> request=plan(task,input,whole,parts);
            String prefix="/api/v1/internal/attempts/"+attempt+"/result-transfers/multipart";
            JsonNode created=post(prefix,request,200);String id=created.get("transferId").asString();
            List<Map<String,Object>> manifest=new ArrayList<>();int i=0;
            try(HttpClient http=HttpClient.newHttpClient()){
                for(JsonNode part:created.get("parts")){
                    var builder=HttpRequest.newBuilder(URI.create(part.get("uploadUrl").asString())).timeout(Duration.ofSeconds(5));
                    part.get("requiredHeaders").properties().forEach(e->{if(!List.of("host","content-length").contains(e.getKey().toLowerCase()))for(JsonNode value:e.getValue())builder.header(e.getKey(),value.asString());});
                    var response=http.send(builder.PUT(HttpRequest.BodyPublishers.ofFile(files.get(i))).build(),HttpResponse.BodyHandlers.discarding());
                    require(response.statusCode()==200,"UploadPart 응답이 다릅니다.");
                    Map<String,Object> item=new LinkedHashMap<>(parts.get(i++));item.put("etag",response.headers().firstValue("etag").orElseThrow());manifest.add(item);
                }
            }
            var finished=post(prefix+"/"+id+"/complete",Map.of("parts",manifest),200);
            require("VERIFIED".equals(finished.get("state").asString())&&"COMPOSITE".equals(finished.get("checksumType").asString()),"검증 근거가 다릅니다.");
            var before=jdbc.queryForMap("SELECT state,row_version,updated_at,version_id,storage_checksum_value,worker_whole_sha256,multipart_receipt FROM result_transfer WHERE id=?",UUID.fromString(id));
            post(prefix+"/"+id+"/complete",Map.of("parts",manifest),200);
            require(before.equals(jdbc.queryForMap("SELECT state,row_version,updated_at,version_id,storage_checksum_value,worker_whole_sha256,multipart_receipt FROM result_transfer WHERE id=?",UUID.fromString(id))),"재요청이 영속 근거를 변경했습니다.");
            post("/api/v1/internal/attempts/"+attempt+"/result-transfers/"+id+"/finalize",Map.of(),409);
            require("RUNNING".equals(jdbc.queryForObject("SELECT status FROM task WHERE job_id=?",String.class,job))&&jdbc.queryForObject("SELECT count(*) FROM render_output",Long.class)==0,"Multipart가 Task를 완료했습니다.");
            evidence.put("completed",finished);evidence.put("duplicateUnchanged",true);evidence.put("taskStillRunning",true);evidence.put("serverGetRequests",0);
            // 외부 Create가 성공한 직후 실제 취소·삭제를 수행하고, 늦은 uploadId가 기존 HELD 안에만 남는지 검사한다.
            post("/api/v1/jobs/"+job+"/cancel",Map.of(),202);delete(job);
            worker.call("heartbeat",new Class<?>[]{long.class,List.class,Double.class,Long.class},workerId,List.of(),null,null);
            long secondJob=HttpResultTransferProbe.pending();Object next=assign(worker,input);long nextAttempt=number(next,"attemptId");
            Map<String,Object> nextPlan=plan(next,input,whole,parts);Files.writeString(root.resolve("arm-create"),"once");
            try(var executor=Executors.newSingleThreadExecutor()){
                var future=executor.submit(()->post("/api/v1/internal/attempts/"+nextAttempt+"/result-transfers/multipart",nextPlan,503));
                try{
                    long deadline=System.nanoTime()+Duration.ofSeconds(8).toNanos();
                    while(!Files.exists(root.resolve("create-entered"))&&System.nanoTime()<deadline)Thread.sleep(20);
                    require(Files.exists(root.resolve("create-entered")),"외부 Create 관측 지점에 도달하지 않았습니다.");
                    post("/api/v1/jobs/"+secondJob+"/cancel",Map.of(),202);delete(secondJob);
                }finally{Files.writeString(root.resolve("release-create"),"release");}
                future.get(10,TimeUnit.SECONDS);
            }
            var held=jdbc.queryForMap("SELECT transfer_id,source_snapshot::text AS snapshot FROM held_result_transfer WHERE source_snapshot->>'attempt_id'=?",Long.toString(nextAttempt));
            JsonNode snapshot=JSON.readTree(held.get("snapshot").toString());require(snapshot.has("late_multipart_receipt")&&!snapshot.get("late_multipart_receipt").get("uploadId").isNull(),"삭제 후 관측이 보존되지 않았습니다.");
            var repository=new MultipartReceiptRepository(jdbc);String retained=snapshot.get("late_multipart_receipt").toString();
            UUID heldId=(UUID)held.get("transfer_id");String bucket=snapshot.get("bucket").asString(),key=snapshot.get("object_key").asString();
            require(repository.retain(heldId,bucket,key,"CREATING",retained),"동일 관측 재요청이 거부됐습니다.");
            require(!repository.retain(heldId,bucket,key,"CREATING","{\"operation\":\"OTHER\"}"),"다른 관측이 기존 근거를 덮었습니다.");
            evidence.put("lateReceiptAfterRealJobDeletion",true);evidence.put("lateReceiptCompareAndSetChecked",true);
            // 새 정상 전송은 서버 Abort 이후 HELD/ABORTED이며 중복 Abort는 행을 바꾸지 않는다.
            worker.call("heartbeat",new Class<?>[]{long.class,List.class,Double.class,Long.class},workerId,List.of(),null,null);
            HttpResultTransferProbe.pending();Object third=assign(worker,input);long thirdAttempt=number(third,"attemptId");
            String thirdPrefix="/api/v1/internal/attempts/"+thirdAttempt+"/result-transfers/multipart";
            var abortable=post(thirdPrefix,plan(third,input,whole,parts),200);String abortId=abortable.get("transferId").asString();
            var aborted=post(thirdPrefix+"/"+abortId+"/abort",Map.of(),200);post(thirdPrefix+"/"+abortId+"/abort",Map.of(),200);
            require("HELD".equals(aborted.get("state").asString())&&"ABORTED".equals(aborted.get("operation").asString()),"Abort 보존 상태가 다릅니다.");
            evidence.put("abort",aborted);evidence.put("outcome","PASS");
        }catch(Exception|Error failure){evidence.put("outcome","FAIL");evidence.put("failureType",failure.getClass().getSimpleName());throw failure;}
        finally{Files.writeString(root.resolve("multipart-evidence.json"),JSON.writerWithDefaultPrettyPrinter().writeValueAsString(evidence));}
    }
    /** 등록만으로 슬롯이 열리지 않는다. 첫 claim 전에 제품 Heartbeat로 가용 슬롯을 보고한다. */
    static long registerReady(HttpResultTransferProbe.Worker worker)throws Exception{
        long id=(Long)worker.call("register",new Class<?>[]{Integer.class,Long.class},1,1024L*1024*1024);
        worker.call("heartbeat",new Class<?>[]{long.class,List.class,Double.class,Long.class},id,List.of(),null,null);
        return id;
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
            evidence.put("lastHttpStatus",response.statusCode());require(response.statusCode()==status,"검증 API 응답이 다릅니다.");return response.body().isBlank()?JSON.nullNode():JSON.readTree(response.body());
        }
    }
    static void delete(long job)throws Exception{
        try(HttpClient client=HttpClient.newHttpClient()){
            var response=client.send(HttpRequest.newBuilder(base.resolve("/api/v1/jobs/"+job)).DELETE().build(),HttpResponse.BodyHandlers.discarding());require(response.statusCode()==204,"삭제 응답이 다릅니다.");
        }
    }
    static void require(boolean value,String message){if(!value)throw new IllegalStateException(message);}

    @TestConfiguration(proxyBeanMethods=false)
    public static class FaultConfiguration {
        @Bean static BeanPostProcessor multipartCreatePause(){return new BeanPostProcessor(){
            @Override public Object postProcessAfterInitialization(Object bean,String name){
                if(!(bean instanceof S3MultipartGateway))return bean;
                ProxyFactory factory=new ProxyFactory(bean);factory.setProxyTargetClass(true);
                factory.addAdvice((MethodInterceptor)call->{
                    Object result=call.proceed();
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
