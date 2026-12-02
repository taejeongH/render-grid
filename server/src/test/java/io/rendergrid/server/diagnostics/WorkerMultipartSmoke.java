package io.rendergrid.server.diagnostics;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 실제 Worker 제출 코드와 저널을 파일 fixture로 검증한다. WorkerApplication/Blender 실행은 아니다. */
public final class WorkerMultipartSmoke {
    private WorkerMultipartSmoke(){}
    public static void main(String[] args)throws Exception{
        Path root=Path.of(args[0]).toRealPath();String run=args[1];JsonMapper json=JsonMapper.builder().build();
        if(!Files.readString(root.resolve(".transfer-compare-owned")).equals(run))throw new IllegalArgumentException("새 전용 실행 소유권이 다릅니다.");
        var result=new LinkedHashMap<String,Object>();String stage="PREPARATION";boolean failed=false;Path journalReceipt=null;
        var jdbc=new JdbcTemplate(new DriverManagerDataSource(System.getenv("TEST_DB_URL"),"rendergrid",System.getenv("TEST_DB_PASSWORD")));
        HttpResultTransferProbe.root=root;HttpResultTransferProbe.base=URI.create(System.getenv("TEST_SERVER_URL"));HttpResultTransferProbe.token=System.getenv("INTERNAL_API_TOKEN");HttpResultTransferProbe.jdbc=jdbc;
        try(HttpResultTransferProbe.Worker client=new HttpResultTransferProbe.Worker()){
            long worker=(Long)client.call("register",new Class<?>[]{Integer.class,Long.class},1,1024L*1024*1024);
            client.call("heartbeat",new Class<?>[]{long.class,List.class,Double.class,Long.class},worker,List.of(),null,null);
            HttpResultTransferProbe.projectId=jdbc.queryForObject("INSERT INTO project(name,archive_path,created_at) VALUES('worker-multipart','fixture/archive.zip',now()) RETURNING id",Long.class);
            long job=HttpResultTransferProbe.pending();Object task=client.call("claim",new Class<?>[]{long.class},worker);
            if(task==null)throw new IllegalStateException("fixture 배정이 없습니다.");long attempt=((Number)call(task,"attemptId")).longValue();
            client.call("start",new Class<?>[]{long.class,long.class},attempt,worker);
            Class<?> configuration=Class.forName("io.rendergrid.worker.SubmissionConfiguration");var factory=configuration.getDeclaredMethod("fromEnvironment",Map.class);factory.setAccessible(true);
            Map<String,String> settings=Map.of("WORKER_S3_DIRECT_TEST_ENABLED","true","WORKER_S3_MULTIPART_TEST_ENABLED","true","WORKER_S3_MULTIPART_THRESHOLD_BYTES","1048576","WORKER_S3_MULTIPART_PART_BYTES","5242880");
            Object config=factory.invoke(null,settings);Path work=root.resolve("worker");Object recovery=recovery(work,client.delegate,config);
            Object journal=call(recovery,"journal");Path directory=(Path)call(journal,"createDirectory",attempt);
            Object preparing=call(journal,"prepare",task,worker,directory);Files.createDirectories(directory.resolve("output"));Files.copy(root.resolve("input.exr"),directory.resolve("output/result.exr"),StandardCopyOption.COPY_ATTRIBUTES);
            Object entry=call(journal,"ready",preparing,"EXR");journalReceipt=directory.resolve("s3-multipart-NORMAL.json");result.put("settings",settings);result.put("workerId",worker);result.put("attemptId",attempt);result.put("jobId",job);
            stage="ACTUAL_WORKER_MULTIPART_SUBMISSION";Exception submission=null;
            try{call(recovery,"submit",entry,(BooleanSupplier)()->false);}catch(IOException failure){submission=failure;}
            if(submission==null)throw new IllegalStateException("미확정 Multipart를 최종 완료로 처리했습니다.");
            Path receiptFile=directory.resolve("s3-multipart-NORMAL.json");JsonNode receipt=json.readTree(Files.readString(receiptFile));
            if(!"SERVER_VERIFIED".equals(receipt.path("stage").asString())||receipt.path("held").asBoolean())throw new IllegalStateException("Multipart 검증 기록에 도달하지 못했습니다.",submission);
            result.put("receipt",receipt);result.put("expectedFinalizationWaitException",submission.getClass().getSimpleName());
            var before=jdbc.queryForMap("SELECT id,row_version,updated_at,state,upload_mode,multipart_operation,version_id,storage_checksum_type,storage_checksum_value FROM result_transfer WHERE attempt_id=? AND upload_mode='MULTIPART'",attempt);
            if(!"VERIFIED".equals(before.get("state"))||!"COMPLETED".equals(before.get("multipart_operation"))||!receipt.path("exactVersionId").asString().equals(before.get("version_id"))||!"COMPOSITE".equals(before.get("storage_checksum_type")))throw new IllegalStateException("서버 검증 행이 로컬 영수증과 다릅니다.");
            result.put("verifiedDatabase",MultipartServerSmoke.safeRow(before));
            byte[] saved=Files.readAllBytes(receiptFile);var modified=Files.getLastModifiedTime(receiptFile);JsonNode sdkBefore=json.readTree(Files.readString(root.resolve("server-sdk-observations.json")));
            stage="RECOVERY_OBJECT_RECONSTRUCTION";Object recreated=recovery(work,client.delegate,config);boolean claimSafe=(Boolean)call(recreated,"recover");
            if(claimSafe||!Arrays.equals(saved,Files.readAllBytes(receiptFile))||!modified.equals(Files.getLastModifiedTime(receiptFile)))throw new IllegalStateException("대기 저널이나 claim 차단이 달라졌습니다.");
            var after=jdbc.queryForMap("SELECT id,row_version,updated_at,state,upload_mode,multipart_operation,version_id,storage_checksum_type,storage_checksum_value FROM result_transfer WHERE attempt_id=? AND upload_mode='MULTIPART'",attempt);
            JsonNode sdkAfter=json.readTree(Files.readString(root.resolve("server-sdk-observations.json")));
            if(!before.equals(after)||!sdkBefore.equals(sdkAfter))throw new IllegalStateException("검증 대기의 복구가 서버 근거를 변경했습니다.");
            if(!"RUNNING".equals(jdbc.queryForObject("SELECT status FROM task WHERE job_id=?",String.class,job))||jdbc.queryForObject("SELECT count(*) FROM render_output",Long.class)!=0)throw new IllegalStateException("이번 slice가 Task를 완료했습니다.");
            String local=HttpResultTransferProbe.hash(Files.newInputStream(directory.resolve("output/result.exr")));
            if(!local.equals(receipt.path("wholeSha256").asString()))throw new IllegalStateException("로컬 원본이 달라졌습니다.");
            result.put("localSourcePreservedSha256",local);result.put("claimSafeAfterObjectReconstruction",false);result.put("localReceiptBytesAndTimeUnchanged",true);result.put("databaseUnchangedAfterReconstruction",true);
            result.put("sdkGatewayCallsUnchangedAfterReconstruction",true);result.put("actualOsRestart",false);result.put("workerApplication",false);result.put("newBlenderRender",false);result.put("readerExecuted",false);result.put("outcome","PASS");stage="DONE";
        }catch(Exception failure){
            failed=true;result.put("outcome","FAIL");var types=new ArrayList<String>();var frames=new ArrayList<String>();
            for(Throwable cause=failure;cause!=null&&types.size()<8;cause=cause.getCause()){
                types.add(cause.getClass().getSimpleName());Arrays.stream(cause.getStackTrace()).filter(f->f.getClassName().startsWith("io.rendergrid.worker.")).limit(4).forEach(f->frames.add(f.getClassName()+"."+f.getMethodName()));
                if(cause.getClass().getSimpleName().equals("WorkerApiException"))result.put("failureHttpStatus",call(cause,"statusCode"));
            }
            result.put("failureTypes",types);result.put("workerFailureMethods",frames);
        }
        finally{
            result.put("lastStage",stage);
            if(journalReceipt!=null&&Files.isRegularFile(journalReceipt))try{result.put("localReceiptBeforeCleanup",json.readTree(Files.readString(journalReceipt)));}catch(RuntimeException failure){result.put("receiptReadFailureType",failure.getClass().getSimpleName());}
            try{result.put("jobsBeforeCleanup",jdbc.queryForList("SELECT id,status FROM job LIMIT 16"));result.put("attemptsBeforeCleanup",jdbc.queryForList("SELECT id,status FROM task_attempt LIMIT 16"));result.put("outputCount",jdbc.queryForObject("SELECT count(*) FROM render_output",Long.class));}
            catch(RuntimeException failure){failed=true;result.put("snapshotFailureType",failure.getClass().getSimpleName());}
            Files.writeString(root.resolve("multipart-evidence.json"),json.writerWithDefaultPrettyPrinter().writeValueAsString(result));
        }
        if(failed)System.exit(1);
    }
    private static Object recovery(Path root,Object client,Object configuration)throws Exception{
        var constructor=Class.forName("io.rendergrid.worker.SubmissionRecovery").getDeclaredConstructor(Path.class,client.getClass(),configuration.getClass());constructor.setAccessible(true);return constructor.newInstance(root,client,configuration);
    }
    private static Object call(Object target,String name,Object...args)throws Exception{
        var method=Arrays.stream(target.getClass().getDeclaredMethods()).filter(m->m.getName().equals(name)&&m.getParameterCount()==args.length).findFirst().orElseThrow();method.setAccessible(true);
        try{return method.invoke(target,args);}catch(InvocationTargetException wrapper){if(wrapper.getCause() instanceof Exception failure)throw failure;throw wrapper;}
    }
}
