package io.rendergrid.server.diagnostics;

import com.sun.management.OperatingSystemMXBean;
import io.rendergrid.server.ServerApplication;
import io.rendergrid.validation.OutputFileValidator;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus;
import tools.jackson.databind.json.JsonMapper;

/** 독립 서버 JVM과 원래 WorkerApiClient 호출 JVM을 구분하는 소형 전송 진단이다. */
public final class TransferComparisonProbe {
    private static final JsonMapper JSON=JsonMapper.builder().build();
    private static final OperatingSystemMXBean OS=(OperatingSystemMXBean)ManagementFactory.getOperatingSystemMXBean();
    private static final List<Map<String,Object>> ROWS=new ArrayList<>();
    private static final Map<String,Object> RESULT=new LinkedHashMap<>();
    private static Path root;
    private TransferComparisonProbe() {}

    public static void main(String[] args) throws Exception {
        root=Path.of(args[1]).toRealPath();String run=args[2];
        if(!run.matches("[a-f0-9]{32}") || !Files.readString(root.resolve(".transfer-compare-owned")).equals(run)
                || !System.getenv("TEST_DB_URL").matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/rendergrid"))
            throw new IllegalArgumentException("새 전용 실행 환경 소유권이 다릅니다.");
        if(args[0].equals("server"))server();else client(args[3],args.length>4?args[4]:args[3]);
    }

    private static void server() throws Exception {
        try(S3Client storage=S3Client.builder().endpointOverride(URI.create(System.getenv("TEST_S3_ENDPOINT"))).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(System.getenv("TEST_S3_ACCESS_KEY"),System.getenv("TEST_S3_SECRET_KEY"))))
                .forcePathStyle(true).build()) {
            String bucket=System.getenv("TEST_S3_BUCKET");
            long deadline=System.nanoTime()+Duration.ofSeconds(45).toNanos();
            while(true) {
                try {storage.createBucket(b->b.bucket(bucket));break;}
                catch(RuntimeException failure){if(System.nanoTime()>deadline)throw failure;Thread.sleep(500);}
            }
            storage.putBucketVersioning(b->b.bucket(bucket).versioningConfiguration(v->v.status(BucketVersioningStatus.ENABLED)));
        }
        Map<String,Object> properties=Map.ofEntries(
            Map.entry("server.address","127.0.0.1"),Map.entry("server.port","0"),
            Map.entry("spring.datasource.url",System.getenv("TEST_DB_URL")),Map.entry("spring.datasource.username","rendergrid"),
            Map.entry("spring.datasource.password",System.getenv("TEST_DB_PASSWORD")),Map.entry("rendergrid.worker.api-token",System.getenv("INTERNAL_API_TOKEN")),
            Map.entry("rendergrid.projects-directory",root.resolve("projects").toString()),Map.entry("rendergrid.outputs-directory",root.resolve("outputs").toString()),
            Map.entry("rendergrid.analysis-directory",root.resolve("analysis").toString()),Map.entry("rendergrid.metadata.queue.enabled",false),
            Map.entry("rendergrid.s3-put.test-enabled",true),Map.entry("rendergrid.s3-read.test-enabled",true),
            Map.entry("rendergrid.s3-put.endpoint",System.getenv("TEST_S3_ENDPOINT")),Map.entry("rendergrid.s3-put.region","us-east-1"),
            Map.entry("rendergrid.s3-put.bucket",System.getenv("TEST_S3_BUCKET")),Map.entry("rendergrid.s3-put.access-key",System.getenv("TEST_S3_ACCESS_KEY")),
            Map.entry("rendergrid.s3-put.secret-key",System.getenv("TEST_S3_SECRET_KEY")),Map.entry("rendergrid.s3-put.url-ttl","30s"),
            Map.entry("rendergrid.s3-put.max-file-size",16*1024*1024));
        boolean spans="true".equals(System.getenv("TEST_SERVER_SPANS"));
        if(spans)TransferServerSpans.root=root;
        var builder=new SpringApplicationBuilder(ServerApplication.class).profiles(spans?new String[]{"s3-direct-test","transfer-server-spans"}:new String[]{"s3-direct-test"});
        if(spans)builder.sources(TransferServerSpans.class);
        if("true".equals(System.getenv("TEST_MULTIPART_SMOKE")))builder.sources(MultipartServerSmoke.FaultConfiguration.class);
        if("true".equals(System.getenv("TEST_WORKER_MULTIPART_FINALIZE")))builder.sources(WorkerMultipartFinalizeSmoke.PostCommitFault.class);
        try(ConfigurableApplicationContext context=builder
                .web(WebApplicationType.SERVLET).initializers(c->c.getEnvironment().getPropertySources().addFirst(new MapPropertySource("owned-comparison",properties))).run()) {
            int port=((WebServerApplicationContext)context).getWebServer().getPort();
            write(root.resolve("server-ready.json"),Map.of("port",port,"pid",ProcessHandle.current().pid()));
            long deadline=System.nanoTime()+Duration.ofSeconds(600).toNanos();
            String flushed="";
            while(!Files.exists(root.resolve("stop-server")) && System.nanoTime()<deadline){
                if(spans && Files.exists(root.resolve("flush-spans"))){
                    String request=Files.readString(root.resolve("flush-spans"));
                    if(!request.equals(flushed)){
                        write(root.resolve("server-spans.json"),TransferServerSpans.COLLECTOR.snapshot());
                        write(root.resolve("flushed-spans.json"),Map.of("sampleId",request));flushed=request;
                    }
                }
                Thread.sleep(100);
            }
        }
    }

    private static void client(String route,String sampleId) throws Exception {
        if(!List.of("HTTP_DISK","S3_PUT","S3_MULTIPART").contains(route))throw new IllegalArgumentException("이번 비교 경로가 아닙니다.");
        if(!sampleId.matches("((b[1-3]|w0)-)?(HTTP_DISK|S3_PUT|S3_MULTIPART)"))throw new IllegalArgumentException("표본 식별자가 유효하지 않습니다.");
        HttpResultTransferProbe.root=root;HttpResultTransferProbe.base=URI.create(System.getenv("TEST_SERVER_URL"));
        HttpResultTransferProbe.token=System.getenv("INTERNAL_API_TOKEN");
        HttpResultTransferProbe.jdbc=new JdbcTemplate(new DriverManagerDataSource(System.getenv("TEST_DB_URL"),"rendergrid",System.getenv("TEST_DB_PASSWORD")));
        var jdbc=HttpResultTransferProbe.jdbc;
        RESULT.put("route",route);RESULT.put("sampleId",sampleId);RESULT.put("workerApplication",false);RESULT.put("workerApiClient",true);RESULT.put("pid",ProcessHandle.current().pid());
        Throwable primary=null;
        try(HttpResultTransferProbe.Worker worker=new HttpResultTransferProbe.Worker()) {
            Path input=root.resolve("input.exr");
            timed("local_validation",()->new OutputFileValidator().validate(input));
            String expected=timed("hash",()->HttpResultTransferProbe.hash(Files.newInputStream(input)));
            long workerId=timed("preparation",()->{
                long id=(Long)worker.call("register",new Class<?>[]{Integer.class,Long.class},1,1024L*1024*1024);
                // 초기 데이터만 직접 생성하며 이후 실행 상태와 Lease는 제품 API가 관리한다.
                HttpResultTransferProbe.projectId=jdbc.queryForObject("INSERT INTO project(name,archive_path,created_at) VALUES('comparison','fixture/archive.zip',now()) RETURNING id",Long.class);
                HttpResultTransferProbe.pending();
                worker.call("heartbeat",new Class<?>[]{long.class,List.class,Double.class,Long.class},id,List.of(),null,null);return id;
            });
            Object task=worker.call("claim",new Class<?>[]{long.class},workerId);
            long attempt=((Number)get(task,"attemptId")).longValue();long taskId=((Number)get(task,"taskId")).longValue();
            long jobId=jdbc.queryForObject("SELECT job_id FROM task WHERE id=?",Long.class,taskId);
            RESULT.put("attemptId",attempt);RESULT.put("jobId",jobId);RESULT.put("inputBytes",Files.size(input));RESULT.put("inputSha256",expected);
            worker.call("start",new Class<?>[]{long.class,long.class},attempt,workerId);
            Object entry=HttpResultTransferProbe.entry(task,workerId,input,"EXR");Class<?> entryType=entry.getClass();
            Object journal=null;Path localInput=input;
            if("true".equals(System.getenv("TEST_THREE_ARM"))){
                Class<?> type=Class.forName("io.rendergrid.worker.ResultJournal");var constructor=type.getDeclaredConstructor(Path.class);constructor.setAccessible(true);
                journal=constructor.newInstance(root.resolve("journal-"+sampleId));Object ownedJournal=journal;
                entry=timed("journal",()->{
                    Path directory=(Path)WorkerMultipartSmoke.call(ownedJournal,"createDirectory",attempt);
                    Object preparing=WorkerMultipartSmoke.call(ownedJournal,"prepare",task,workerId,directory);
                    Files.createDirectories(directory.resolve("output"));Files.copy(input,directory.resolve("output/result.exr"));
                    return WorkerMultipartSmoke.call(ownedJournal,"ready",preparing,"EXR");
                });
                localInput=(Path)WorkerMultipartSmoke.call(journal,"output",entry);
            }
            final Object submissionEntry=entry;final Path submissionInput=localInput;
            // 새 렌더 프로세스를 실행하지 않은 파일 fixture이므로 물리 종료된 프로세스를 위조하지 않는다.
            worker.call("stopped",new Class<?>[]{entryType},entry);
            Object check=worker.call("candidate",new Class<?>[]{entryType,String.class},entry,"check");
            if(!"NORMAL".equals(check))throw new IllegalStateException("정상 전송 자격이 아닙니다.");
            if(route.equals("HTTP_DISK")) {
                timed("upload",()->worker.call("uploadOutput",new Class<?>[]{long.class,long.class,Path.class},attempt,workerId,submissionInput));
                RESULT.put("successfulUploadPayloadBytes",Files.size(input));
                timed("finalize_adopt",()->worker.call("complete",new Class<?>[]{long.class,long.class,String.class},attempt,workerId,"EXR"));
            } else if(route.equals("S3_MULTIPART")){
                if(journal==null)throw new IllegalStateException("Multipart 비교는 영속 저널이 필요합니다.");
                multipart(worker,submissionEntry,submissionInput,journal);
            } else {
                Class<?> purposeType=Class.forName("io.rendergrid.worker.S3TransferReceipt$Purpose");
                Object purpose=enumValue(purposeType,"NORMAL");
                Object authorization=timed("authorize",()->worker.call("authorizeS3",new Class<?>[]{entryType,purposeType,UUID.class},submissionEntry,purpose,null));
                Class<?> authorizationType=authorization.getClass();
                Object putStore=null;
                if(journal!=null){
                    var constructor=Class.forName("io.rendergrid.worker.S3TransferReceiptStore").getDeclaredConstructor(journal.getClass());constructor.setAccessible(true);putStore=constructor.newInstance(journal);
                    WorkerMultipartSmoke.call(putStore,"save",entry,receipt(entry,authorization,null,"AUTHORIZED"));
                    WorkerMultipartSmoke.call(putStore,"save",entry,receipt(entry,authorization,null,"PUT_STARTED"));
                }
                String version=(String)timed("upload",()->worker.call("putS3",new Class<?>[]{authorizationType,Path.class},authorization,submissionInput));
                RESULT.put("successfulUploadPayloadBytes",Files.size(input));RESULT.put("versionId",version);
                Object receipt=receipt(entry,authorization,version);Class<?> receiptType=receipt.getClass();
                if(putStore!=null)WorkerMultipartSmoke.call(putStore,"save",entry,receipt);
                boolean verified=(Boolean)timed("verify",()->worker.call("verifyS3",new Class<?>[]{entryType,receiptType},submissionEntry,receipt));
                if(!verified)throw new IllegalStateException("S3 검증이 보류됐습니다.");
                if(putStore!=null)WorkerMultipartSmoke.call(putStore,"save",entry,receipt(entry,authorization,version,"SERVER_VERIFIED"));
                timed("finalize_adopt",()->worker.call("finishS3",new Class<?>[]{entryType,receiptType},submissionEntry,receipt));
                if(putStore!=null)WorkerMultipartSmoke.call(putStore,"save",entry,receipt(entry,authorization,version,"FINAL_ACKNOWLEDGED"));
            }
            if(journal!=null){WorkerMultipartSmoke.call(journal,"discard",entry);RESULT.put("journalRemovedAfterAuthoritativeCompletion",true);}
            var completed=jdbc.queryForMap("SELECT j.status AS job_status,t.status AS task_status,a.status AS attempt_status,o.storage_backend,o.storage_version_id,o.file_size FROM job j JOIN task t ON t.job_id=j.id JOIN task_attempt a ON a.id=t.current_attempt_id JOIN render_output o ON o.task_id=t.id WHERE j.id=?",jobId);
            if(!List.of(completed.get("job_status"),completed.get("task_status"),completed.get("attempt_status")).stream().allMatch("COMPLETED"::equals)
                    || !Long.valueOf(Files.size(input)).equals(completed.get("file_size"))
                    || !(route.startsWith("S3_")?"S3":"DISK").equals(completed.get("storage_backend"))
                    || route.startsWith("S3_") && !RESULT.get("versionId").equals(completed.get("storage_version_id")))
                throw new IllegalStateException("확정 DB 상태와 요청 결과가 다릅니다.");
            RESULT.put("completionDatabaseChecked",true);RESULT.put("outputCount",jdbc.queryForObject("SELECT count(*) FROM render_output WHERE task_id=?",Long.class,taskId));
            if(!Long.valueOf(1).equals(RESULT.get("outputCount")))throw new IllegalStateException("단일 결과가 아닙니다.");
            String actual=timed("reader",()->{
                try(HttpClient reader=HttpClient.newHttpClient()) {
                    var response=reader.send(HttpRequest.newBuilder(HttpResultTransferProbe.base.resolve("/api/v1/jobs/"+jobId+"/outputs/1/download"))
                        .timeout(Duration.ofSeconds(5)).GET().build(),HttpResponse.BodyHandlers.ofInputStream());
                    RESULT.put("readerHttp",response.statusCode());
                    String sha=HttpResultTransferProbe.hash(response.body());
                    if(response.statusCode()!=200)throw new IllegalStateException("확정 Reader 요청이 실패했습니다.");return sha;
                }
            });
            if(!expected.equals(actual))throw new IllegalStateException("Reader 바이트가 원본과 다릅니다.");
            RESULT.put("readerSha256",actual);RESULT.put("outcome","PASS");
        } catch(Exception | Error failure) {primary=failure;RESULT.put("outcome","FAIL");RESULT.put("failureType",failure.getClass().getSimpleName());throw failure;}
        finally {
            try {
                RESULT.put("rows",ROWS);
                RESULT.put("database",jdbc.queryForList("SELECT j.id AS job_id,j.status AS job_status,t.status AS task_status,a.status AS attempt_status,o.storage_backend,o.file_size,o.sha256,o.storage_version_id,o.verification_proof,o.storage_checksum_type,o.storage_checksum_value FROM job j JOIN task t ON t.job_id=j.id LEFT JOIN task_attempt a ON a.id=t.current_attempt_id LEFT JOIN render_output o ON o.task_id=t.id ORDER BY j.id"));
                write(root.resolve("client-"+sampleId+".json"),RESULT);
            }catch(Exception evidence){if(primary!=null)primary.addSuppressed(evidence);else throw evidence;}
        }
    }

    /** API fixture가 제품 receipt/범위 전송/서명 검사를 그대로 호출한다. 자동 복구 실행은 아니다. */
    private static void multipart(HttpResultTransferProbe.Worker worker,Object entry,Path input,Object journal)throws Exception{
        Class<?> receiptType=Class.forName("io.rendergrid.worker.MultipartReceipt"),purposeType=Class.forName("io.rendergrid.worker.S3TransferReceipt$Purpose");
        Object purpose=enumValue(purposeType,"NORMAL");var prepare=receiptType.getDeclaredMethod("prepare",entry.getClass(),Path.class,purposeType,long.class);prepare.setAccessible(true);
        Object receipt=timed("part_plan",()->prepare.invoke(null,entry,input,purpose,5242880L));
        var constructor=Class.forName("io.rendergrid.worker.MultipartReceiptStore").getDeclaredConstructor(journal.getClass());constructor.setAccessible(true);Object store=constructor.newInstance(journal);
        WorkerMultipartSmoke.call(store,"save",entry,receipt);
        Object planned=receipt;Object authorization=timed("authorize",()->worker.call("authorizeMultipart",new Class<?>[]{entry.getClass(),receiptType,boolean.class},entry,planned,false));
        List<?> urls=(List<?>)get(authorization,"parts");URI first=(URI)get(urls.getFirst(),"uploadUrl");
        var query=worker.delegate.getClass().getDeclaredMethod("queryValue",URI.class,String.class);query.setAccessible(true);
        var target=worker.delegate.getClass().getDeclaredMethod("multipartTarget",URI.class);target.setAccessible(true);
        receipt=mpCopy(receipt,"AUTHORIZED",get(authorization,"transferId"),query.invoke(null,first,"uploadId"),target.invoke(null,first),get(receipt,"parts"),null,null);
        WorkerMultipartSmoke.call(store,"save",entry,receipt);
        receipt=mpCopy(receipt,"UPLOADING",get(receipt,"transferId"),get(receipt,"uploadId"),get(receipt,"targetFingerprint"),get(receipt,"parts"),null,null);
        WorkerMultipartSmoke.call(store,"save",entry,receipt);Object uploading=receipt;
        receipt=timed("upload",()->{
            Object progress=uploading;List<?> parts=(List<?>)get(progress,"parts");
            for(int i=0;i<parts.size();i++){
                Object part=parts.get(i);String etag=(String)worker.call("uploadMultipartPart",new Class<?>[]{urls.get(i).getClass(),part.getClass(),Path.class},urls.get(i),part,input);
                var partConstructor=part.getClass().getDeclaredConstructors()[0];partConstructor.setAccessible(true);
                Object completed=partConstructor.newInstance(get(part,"partNumber"),get(part,"offset"),get(part,"size"),get(part,"sha256"),etag);
                var next=new ArrayList<Object>((List<?>)get(progress,"parts"));next.set(i,completed);
                progress=mpCopy(progress,"UPLOADING",get(progress,"transferId"),get(progress,"uploadId"),get(progress,"targetFingerprint"),next,null,null);
                WorkerMultipartSmoke.call(store,"save",entry,progress);
            }
            return progress;
        });
        receipt=mpCopy(receipt,"COMPLETE_STARTED",get(receipt,"transferId"),get(receipt,"uploadId"),get(receipt,"targetFingerprint"),get(receipt,"parts"),null,null);WorkerMultipartSmoke.call(store,"save",entry,receipt);
        Object completeIntent=receipt;Object proof=timed("verify",()->worker.call("completeMultipart",new Class<?>[]{entry.getClass(),receiptType},entry,completeIntent));
        receipt=mpCopy(receipt,"SERVER_VERIFIED",get(receipt,"transferId"),get(receipt,"uploadId"),get(receipt,"targetFingerprint"),get(receipt,"parts"),get(proof,"versionId"),get(proof,"composite"));WorkerMultipartSmoke.call(store,"save",entry,receipt);
        RESULT.put("versionId",get(receipt,"exactVersionId"));RESULT.put("storageComposite",get(receipt,"composite"));RESULT.put("parts",get(receipt,"parts"));RESULT.put("successfulUploadPayloadBytes",Files.size(input));
        receipt=mpCopy(receipt,"FINISH_STARTED",get(receipt,"transferId"),get(receipt,"uploadId"),get(receipt,"targetFingerprint"),get(receipt,"parts"),get(receipt,"exactVersionId"),get(receipt,"composite"));WorkerMultipartSmoke.call(store,"save",entry,receipt);
        Object finishIntent=receipt;timed("finalize_adopt",()->worker.call("finishMultipart",new Class<?>[]{entry.getClass(),receiptType},entry,finishIntent));
        WorkerMultipartSmoke.call(store,"save",entry,mpCopy(receipt,"FINAL_ACKNOWLEDGED",get(receipt,"transferId"),get(receipt,"uploadId"),get(receipt,"targetFingerprint"),get(receipt,"parts"),get(receipt,"exactVersionId"),get(receipt,"composite")));
    }
    private static Object mpCopy(Object receipt,String stage,Object id,Object upload,Object target,Object parts,Object version,Object composite)throws Exception{
        return WorkerMultipartSmoke.call(receipt,"copy",get(receipt,"purpose"),enumValue(Class.forName("io.rendergrid.worker.MultipartReceipt$Stage"),stage),id,upload,target,parts,version,composite,false);
    }

    private static Object receipt(Object entry,Object authorization,String version) throws Exception {
        return receipt(entry,authorization,version,"UPLOADED");
    }
    private static Object receipt(Object entry,Object authorization,String version,String stage) throws Exception {
        Class<?> type=Class.forName("io.rendergrid.worker.S3TransferReceipt");var constructor=type.getDeclaredConstructors()[0];constructor.setAccessible(true);
        Object task=get(entry,"task");
        return constructor.newInstance(get(authorization,"transferId"),enumValue(Class.forName(type.getName()+"$Purpose"),"NORMAL"),enumValue(Class.forName(type.getName()+"$UploadMode"),"PUT"),
            get(task,"taskId"),get(task,"attemptId"),get(entry,"workerId"),get(task,"executionRound"),get(task,"inputFingerprint"),"EXR",get(entry,"fileSize"),get(entry,"sha256"),
            enumValue(Class.forName(type.getName()+"$Stage"),stage),version,false);
    }
    private static Object enumValue(Class<?> type,String value) {return Arrays.stream(type.getEnumConstants()).filter(e->e.toString().equals(value)).findFirst().orElseThrow();}
    private static Object get(Object record,String name) throws Exception {Method method=record.getClass().getDeclaredMethod(name);method.setAccessible(true);return method.invoke(record);}
    private static <T>T timed(String stage,Callable<T> action) throws Exception {
        write(root.resolve("client-phase.json"),Map.of("stage",stage));long start=System.nanoTime(),cpu=OS.getProcessCpuTime();String failureType=null;
        try{return action.call();}catch(Exception | Error failure){failureType=failure.getClass().getSimpleName();throw failure;}
        finally {
            Map<String,Object> row=new LinkedHashMap<>();row.put("stage",stage);row.put("elapsedMs",(System.nanoTime()-start)/1e6);
            row.put("clientCpuSeconds",(OS.getProcessCpuTime()-cpu)/1e9);row.put("clientHeapUsedAtEnd",ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
            row.put("failureType",failureType);ROWS.add(row);RESULT.put("lastStage",stage);
        }
    }
    private static void write(Path path,Object value) throws Exception {
        Path staged=Files.createTempFile(root,"observation-",".tmp");
        try {Files.writeString(staged,JSON.writerWithDefaultPrettyPrinter().writeValueAsString(value));Files.move(staged,path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}
        catch(Exception failure){try{Files.deleteIfExists(staged);}catch(Exception cleanup){failure.addSuppressed(cleanup);}throw failure;}
    }
}
