package io.rendergrid.worker;

import java.io.IOException;
import java.io.InputStream;
import java.io.FilterInputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.net.URLDecoder;
import java.nio.file.Path;
import java.net.URI;
import java.time.Instant;
import java.util.UUID;
import java.util.Base64;
import java.util.HexFormat;
import java.net.http.*;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.HashMap;
import java.util.HashSet;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

public final class WorkerApiClient implements AutoCloseable {
    private final WorkerConfiguration workerConfiguration;
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    public WorkerApiClient(WorkerConfiguration workerConfiguration) { this.workerConfiguration = workerConfiguration; }

    /**
     * Pull 응답의 숫자·문자열 타입을 확인해 로컬 실행 입력으로 변환하고 204는 할당 없음으로 반환한다.
     */
    public AssignedTask claim(long workerId) throws IOException, InterruptedException {
        JsonNode response = post("/api/v1/internal/tasks/claim", Map.of("workerId", workerId), 200);
        if (response == null) return null;
        for (String field : List.of("taskId", "attemptId", "projectId", "frameNumber")) {
            JsonNode value = response.get(field);
            if (value == null || !value.isIntegralNumber() || !value.canConvertToLong()
                    || (field.equals("frameNumber") && !value.canConvertToInt())) {
                throw new IOException("Task 할당 응답의 숫자 필드가 유효하지 않습니다.");
            }
        }
        for (String field : List.of("blendFile", "sceneName", "renderEngine", "device")) {
            if (response.get(field) == null || !response.get(field).isString()) throw new IOException("Task 할당 응답의 문자열 필드가 유효하지 않습니다.");
        }
        return new AssignedTask(response.get("taskId").longValue(), response.get("attemptId").longValue(),
                response.get("projectId").longValue(), response.get("blendFile").stringValue(),
                response.get("sceneName").stringValue(), response.get("frameNumber").intValue(),
                response.get("renderEngine").stringValue(), response.get("device").stringValue(),
                response.hasNonNull("recoverySecret") ? response.get("recoverySecret").stringValue() : null,
                response.hasNonNull("inputFingerprint") ? response.get("inputFingerprint").stringValue() : null,
                response.hasNonNull("executionRound") ? response.get("executionRound").intValue() : 1);
    }

    /**
     * 원본 ZIP의 스트림을 열며 성공 후 닫기 책임을 호출자에게 넘긴다.
     * HTTP 오류일 때는 응답 스트림을 닫고 정리 실패도 보존한다.
     */
    public InputStream openProject(long projectId) throws IOException, InterruptedException {
        HttpRequest request = request("/api/v1/internal/projects/" + projectId + "/archive").GET().build();
        HttpResponse<InputStream> response = send(request, HttpResponse.BodyHandlers.ofInputStream());
        try {
            checkStatus(response.statusCode(), 200);
            return response.body();
        } catch (IOException failure) {
            try { response.body().close(); }
            catch (IOException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            throw failure;
        }
    }

    /**
     * 프로젝트 준비 후 서버에 실제 실행 시작을 보고해 현재 소유권을 다시 확인받는다.
     */
    public void start(long attemptId, long workerId) throws IOException, InterruptedException {
        sendAttempt(attemptId, workerId, "start", "POST", HttpRequest.BodyPublishers.noBody(), "application/json");
    }

    /** 로컬에 저장한 동일 자격으로 수신 확인을 반복한다. 응답을 받기 전에는 실행 권한으로 간주하지 않는다. */
    void received(ResultJournal.Entry entry) throws IOException, InterruptedException {
        HttpRequest request = request("/api/v1/internal/attempts/" + entry.task().attemptId() + "/received")
                .header("X-Worker-Id", Long.toString(entry.workerId()))
                .header("X-Recovery-Secret", entry.task().recoverySecret()).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonMapper.writeValueAsString(Map.of(
                        "inputFingerprint", entry.task().inputFingerprint(), "executionRound", entry.task().executionRound())))).build();
        checkStatus(send(request, HttpResponse.BodyHandlers.discarding()).statusCode(), 204);
    }

    /**
     * 로컬 실행 중단을 확인한 뒤 서버에 취소 확인을 보낸다.
     */
    public String cancelled(long attemptId, long workerId) throws IOException, InterruptedException {
        HttpRequest request = request("/api/v1/internal/attempts/" + attemptId + "/cancelled")
                .header("X-Worker-Id", Long.toString(workerId)).POST(HttpRequest.BodyPublishers.noBody()).build();
        HttpResponse<Void> response = send(request, HttpResponse.BodyHandlers.discarding());
        checkStatus(response.statusCode(), 204);
        String disposition = response.headers().firstValue("X-Result-Disposition").orElse(null);
        if (disposition != null && !List.of("CANCELLED", "ALREADY_COMPLETED").contains(disposition)) {
            throw new IOException("중단 확인 응답의 결과 처분이 유효하지 않습니다.");
        }
        return disposition;
    }

    /**
     * 실행시간·종료 코드·오류의 관측 정보를 보내며 Task 상태 확정은 별도 API에 맡긴다.
     */
    public void report(long attemptId, long workerId, ExecutionReport report) throws IOException, InterruptedException {
        sendAttempt(attemptId, workerId, "execution", "POST", HttpRequest.BodyPublishers.ofString(jsonMapper.writeValueAsString(report)), "application/json");
    }

    /**
     * 실행 관측 정보 중 실패 원인을 서버의 실패 전이 API에 전달한다.
     */
    public void fail(long attemptId, long workerId, ExecutionReport report) throws IOException, InterruptedException {
        var body = new HashMap<String, Object>();
        body.put("failureReason", report.failureReason());
        body.put("errorMessage", report.errorMessage());
        body.put("memoryUsage", report.memoryUsage());
        sendAttempt(attemptId, workerId, "fail", "POST", HttpRequest.BodyPublishers.ofString(jsonMapper.writeValueAsString(body)), "application/json");
    }

    /**
     * 원본 로그를 Attempt별로 보내며 로컬 파일은 전송 후에도 보존한다.
     */
    public void uploadLog(long attemptId, long workerId, Path log) throws IOException, InterruptedException {
        sendAttempt(attemptId, workerId, "log", "PUT", HttpRequest.BodyPublishers.ofFile(log), "application/octet-stream");
    }

    /**
     * 원본 결과를 비공개 Attempt 영역에 업로드하며 성공 응답은 완료 확정을 뜻하지 않는다.
     */
    public void uploadOutput(long attemptId, long workerId, Path output) throws IOException, InterruptedException {
        HttpRequest request = request("/api/v1/internal/attempts/" + attemptId + "/output")
                .header("X-Worker-Id", Long.toString(workerId)).header("Content-Type", "application/octet-stream")
                .PUT(HttpRequest.BodyPublishers.ofFile(output)).build();
        checkStatus(send(request, HttpResponse.BodyHandlers.discarding()).statusCode(), 201);
    }

    /**
     * 업로드한 파일의 형식을 지정해 서버 검증·DB 확정을 요청하고 완료 응답을 확인한다.
     */
    public void complete(long attemptId, long workerId, String format) throws IOException, InterruptedException {
        HttpRequest request = request("/api/v1/internal/attempts/" + attemptId + "/complete")
                .header("X-Worker-Id", Long.toString(workerId)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonMapper.writeValueAsString(Map.of("fileFormat", format)))).build();
        HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());
        checkStatus(response.statusCode(), 200);
        JsonNode result = jsonMapper.readTree(response.body());
        if (result.get("status") == null || !"COMPLETED".equals(result.get("status").stringValue())) {
            throw new IOException("작업 완료 응답이 유효하지 않습니다.");
        }
    }

    /**
     * Worker 식별 헤더와 공통 인증을 붙여 본문 없는 성공 응답의 Attempt 명령을 보낸다.
     */
    private void sendAttempt(long attemptId, long workerId, String action, String method, HttpRequest.BodyPublisher body, String contentType)
            throws IOException, InterruptedException {
        HttpRequest request = request("/api/v1/internal/attempts/" + attemptId + "/" + action)
                .header("X-Worker-Id", Long.toString(workerId)).header("Content-Type", contentType).method(method, body).build();
        checkStatus(send(request, HttpResponse.BodyHandlers.discarding()).statusCode(), 204);
    }

    /**
     * 내부 API 요청에 공통 인증과 요청 제한 시간을 적용한다.
     */
    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(workerConfiguration.serverUrl().resolve(path)).timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + workerConfiguration.apiToken());
    }

    String candidate(ResultJournal.Entry entry, String action) throws IOException, InterruptedException {
        HttpRequest request = request("/api/v1/internal/attempts/" + entry.task().attemptId() + "/candidate/" + action)
                .header("X-Recovery-Secret", entry.task().recoverySecret()).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonMapper.writeValueAsString(candidateBody(entry)))).build();
        HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());
        checkStatus(response.statusCode(), 200);
        JsonNode status = jsonMapper.readTree(response.body()).get("status");
        if (status == null || !status.isString() || !List.of("NORMAL", "UPLOAD", "ACCEPTED", "CANCELLED",
                "ROUND_CHANGED", "ALREADY_COMPLETED").contains(status.stringValue())) throw new IOException("결과 후보 판정 응답이 유효하지 않습니다.");
        return status.stringValue();
    }

    record S3PutAuthorization(UUID transferId, String mode, URI uploadUrl, Map<String,List<String>> requiredHeaders, Instant expiresAt) {
        @Override public String toString() { return "S3PutAuthorization[transferId="+transferId+", URL 보호됨]"; }
    }
    S3PutAuthorization authorizeS3(ResultJournal.Entry entry, S3TransferReceipt.Purpose purpose, UUID existing) throws IOException, InterruptedException {
        var body=new HashMap<String,Object>(candidateBody(entry));body.put("purpose",purpose.name());
        String suffix=existing==null?"":"/"+existing+"/put-url";
        HttpRequest request=transferRequest(entry,purpose,"/result-transfers"+suffix)
                .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(jsonMapper.writeValueAsString(body))).build();
        var response=send(request,HttpResponse.BodyHandlers.ofString());checkStatus(response.statusCode(),200);
        S3PutAuthorization authorization=jsonMapper.readValue(response.body(),S3PutAuthorization.class);
        if (authorization.transferId()==null || !"PUT".equals(authorization.mode()) || authorization.uploadUrl()==null
                || authorization.uploadUrl().getHost()==null || authorization.uploadUrl().getUserInfo()!=null || authorization.uploadUrl().getFragment()!=null
                || !("http".equals(authorization.uploadUrl().getScheme()) || "https".equals(authorization.uploadUrl().getScheme())) || authorization.expiresAt()==null || !authorization.expiresAt().isAfter(Instant.now())
                || authorization.requiredHeaders()==null || existing!=null && !existing.equals(authorization.transferId())) throw new IOException("S3 전송 허가 응답이 유효하지 않습니다.");
        String checksum=Base64.getEncoder().encodeToString(HexFormat.of().parseHex(entry.sha256()));
        for(var header:authorization.requiredHeaders().entrySet()){
            String name=header.getKey().toLowerCase(Locale.ROOT);
            String expected=switch(name){case "content-length"->Long.toString(entry.fileSize());case "content-type"->"PNG".equals(entry.fileFormat())?"image/png":"image/x-exr";case "x-amz-checksum-sha256"->checksum;case "host"->authorization.uploadUrl().getAuthority();default->null;};
            if(expected==null || !List.of(expected).equals(header.getValue()))throw new IOException("S3 서명 헤더가 로컬 결과와 일치하지 않습니다.");
        }
        for(String required:List.of("content-length","content-type","x-amz-checksum-sha256"))if(authorization.requiredHeaders().keySet().stream().noneMatch(required::equalsIgnoreCase))throw new IOException("S3 필수 서명 헤더가 없습니다.");
        return authorization;
    }
    String putS3(S3PutAuthorization authorization,Path file) throws IOException,InterruptedException {
        var builder=HttpRequest.newBuilder(authorization.uploadUrl()).timeout(Duration.ofSeconds(5));
        for(var header:authorization.requiredHeaders().entrySet())if(!List.of("host","content-length").contains(header.getKey().toLowerCase(Locale.ROOT)))builder.header(header.getKey(),header.getValue().getFirst());
        // 내부 Bearer 인증 없이 파일을 스트리밍한다. redirect를 따라가거나 임의 헤더를 추가하지 않는다.
        var response=send(builder.PUT(HttpRequest.BodyPublishers.ofFile(file)).build(),HttpResponse.BodyHandlers.discarding());
        checkStatus(response.statusCode(),200);
        String version=response.headers().firstValue("x-amz-version-id").orElse(null);
        if(version==null || version.isBlank() || "null".equals(version))throw new IOException("PUT 응답의 정확한 version을 확인하지 못했습니다.");
        return version;
    }
    boolean verifyS3(ResultJournal.Entry entry,S3TransferReceipt receipt) throws IOException,InterruptedException {
        var request=transferRequest(entry,receipt.purpose(),"/result-transfers/"+receipt.transferId()+"/verify")
                .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(jsonMapper.writeValueAsString(Map.of("versionId",receipt.exactVersionId())))).build();
        var response=send(request,HttpResponse.BodyHandlers.ofString());checkStatus(response.statusCode(),200);
        var result=jsonMapper.readTree(response.body());
        if(!receipt.transferId().toString().equals(result.path("transferId").asString()))throw new IOException("S3 전송 검증 식별자가 일치하지 않습니다.");
        if("HELD".equals(result.path("state").asString()))return false;
        if(!"VERIFIED".equals(result.path("state").asString()) || !receipt.exactVersionId().equals(result.path("versionId").asString()))throw new IOException("S3 전송 검증이 확정되지 않았습니다.");
        return true;
    }
    String finishS3(ResultJournal.Entry entry,S3TransferReceipt receipt) throws IOException,InterruptedException {
        var result = finishTransfer(entry, receipt.purpose(), receipt.transferId());
        return receipt.purpose() == S3TransferReceipt.Purpose.NORMAL ? "ACCEPTED" : result.path("status").asString();
    }

    private JsonNode finishTransfer(ResultJournal.Entry entry, S3TransferReceipt.Purpose purpose, UUID transferId)
            throws IOException, InterruptedException {
        boolean normal = purpose == S3TransferReceipt.Purpose.NORMAL;
        String action = normal ? "finalize" : "adopt";
        var request = transferRequest(entry, purpose, "/result-transfers/" + transferId + "/" + action)
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        var response = send(request, HttpResponse.BodyHandlers.ofString());
        checkStatus(response.statusCode(), 200);
        JsonNode result;
        try {
            result = jsonMapper.readTree(response.body());
        } catch (JacksonException failure) {
            throw new IOException("S3 최종 확정 응답의 JSON이 유효하지 않습니다.", failure);
        }
        String status = result.path("status").stringValue();
        if (normal) {
            if (!"COMPLETED".equals(status)) throw new IOException("S3 완료 응답이 유효하지 않습니다.");
        } else if (status == null || !List.of("ACCEPTED", "CANCELLED", "ROUND_CHANGED", "ALREADY_COMPLETED").contains(status)) {
            throw new IOException("S3 후보 처분이 확정되지 않았습니다.");
        }
        return result;
    }
    private HttpRequest.Builder transferRequest(ResultJournal.Entry entry,S3TransferReceipt.Purpose purpose,String suffix) {
        var builder=request("/api/v1/internal/attempts/"+entry.task().attemptId()+suffix);
        return purpose==S3TransferReceipt.Purpose.NORMAL?builder.header("X-Worker-Id",Long.toString(entry.workerId())):builder.header("X-Recovery-Secret",entry.task().recoverySecret());
    }

    record MultipartPartAuthorization(int partNumber,long size,String sha256,URI uploadUrl,Map<String,List<String>> requiredHeaders,Instant expiresAt){
        @Override public String toString(){return "MultipartPartAuthorization[partNumber="+partNumber+", URL 보호됨]";}
    }
    record MultipartAuthorization(UUID transferId,String state,String operation,String versionId,String checksumType,String checksumValue,List<MultipartPartAuthorization> parts){
        @Override public String toString(){return "MultipartAuthorization[transferId="+transferId+", URL 보호됨]";}
    }
    record MultipartVerified(String versionId,String composite){}
    MultipartAuthorization authorizeMultipart(ResultJournal.Entry entry,MultipartReceipt receipt,boolean existing)throws IOException,InterruptedException{
        Map<String,Object> body;
        String suffix="/result-transfers/multipart";
        if(existing){suffix+="/"+receipt.transferId()+"/part-urls";body=Map.of();}
        else{
            var metadata=new HashMap<String,Object>(candidateBody(entry));metadata.put("purpose",receipt.purpose().name());
            body=Map.of("metadata",metadata,"parts",receipt.parts().stream().map(p->Map.of("partNumber",p.partNumber(),"size",p.size(),"sha256",p.sha256())).toList());
        }
        var result=jsonMapper.treeToValue(multipartPost(entry,receipt.purpose(),suffix,body),MultipartAuthorization.class);
        if(result.transferId()==null||existing&&!result.transferId().equals(receipt.transferId())||!"ISSUED".equals(result.state())||!"READY".equals(result.operation())
            ||result.parts()==null||result.parts().size()!=receipt.parts().size())throw new IOException("Multipart 허가 단계나 식별자가 다릅니다.");
        String upload=null,target=null;
        for(int i=0;i<result.parts().size();i++){
            var p=result.parts().get(i);var expected=receipt.parts().get(i);
            if(p.partNumber()!=expected.partNumber()||p.size()!=expected.size()||!expected.sha256().equals(p.sha256()))throw new IOException("Multipart 허가 계획이 다릅니다.");
            validatePartAuthorization(p);String actual=queryValue(p.uploadUrl(),"uploadId");String fingerprint=multipartTarget(p.uploadUrl());
            if(!Integer.toString(p.partNumber()).equals(queryValue(p.uploadUrl(),"partNumber"))||actual.isBlank()||upload!=null&&!upload.equals(actual)||target!=null&&!target.equals(fingerprint))throw new IOException("파트 대상이나 uploadId가 다릅니다.");
            upload=actual;target=fingerprint;
        }
        if(existing&&(!upload.equals(receipt.uploadId())||!target.equals(receipt.targetFingerprint())))throw new IOException("기존 Multipart 대상을 변경할 수 없습니다.");
        return result;
    }
    static void validatePartAuthorization(MultipartPartAuthorization part)throws IOException{
        URI uri=part.uploadUrl();
        if(uri==null||uri.getHost()==null||uri.getUserInfo()!=null||uri.getFragment()!=null||!("http".equals(uri.getScheme())||"https".equals(uri.getScheme()))
            ||part.expiresAt()==null||!part.expiresAt().isAfter(Instant.now())||part.requiredHeaders()==null)throw new IOException("파트 URL 또는 만료가 유효하지 않습니다.");
        var seen=new HashSet<String>();
        for(var header:part.requiredHeaders().entrySet()){
            String name=header.getKey().toLowerCase(Locale.ROOT);String expected=switch(name){
                case "content-length"->Long.toString(part.size());case "x-amz-checksum-sha256"->Base64.getEncoder().encodeToString(HexFormat.of().parseHex(part.sha256()));case "host"->uri.getAuthority();default->null;};
            if(!seen.add(name)||expected==null||!List.of(expected).equals(header.getValue()))throw new IOException("Multipart 서명 헤더가 고정 계획과 다릅니다.");
        }
        if(!seen.containsAll(List.of("content-length","x-amz-checksum-sha256")))throw new IOException("Multipart 필수 서명 헤더가 없습니다.");
    }
    static String queryValue(URI uri,String name)throws IOException{
        String found=null;
        if(uri.getRawQuery()!=null)for(String item:uri.getRawQuery().split("&")){
            String[] pair=item.split("=",2);String key=URLDecoder.decode(pair[0],StandardCharsets.UTF_8);
            if(key.equals(name)){if(found!=null||pair.length!=2)throw new IOException("파트 URL 결합이 중복되거나 누락됐습니다.");found=URLDecoder.decode(pair[1],StandardCharsets.UTF_8);}
        }
        if(found==null)throw new IOException("파트 URL에 필수 결합이 없습니다.");return found;
    }
    static String multipartTarget(URI uri){return HexFormat.of().formatHex(MultipartReceipt.digest().digest((uri.getScheme()+"://"+uri.getAuthority()+uri.getRawPath()).getBytes(StandardCharsets.UTF_8)));}
    String uploadMultipartPart(MultipartPartAuthorization authorization,MultipartReceipt.Part part,Path file)throws IOException,InterruptedException{
        validatePartAuthorization(authorization);
        var builder=HttpRequest.newBuilder(authorization.uploadUrl()).timeout(Duration.ofSeconds(5));
        for(var header:authorization.requiredHeaders().entrySet())if(!List.of("host","content-length").contains(header.getKey().toLowerCase(Locale.ROOT)))builder.header(header.getKey(),header.getValue().getFirst());
        // 전체 파일이나 전체 파트를 적재하지 않고 고정 범위만 공급한다. 내부 인증은 외부 요청에 넣지 않는다.
        var publisher=HttpRequest.BodyPublishers.fromPublisher(HttpRequest.BodyPublishers.ofInputStream(()->{
            try{return partStream(file,part.offset(),part.size());}catch(IOException failure){throw new UncheckedIOException(failure);}
        }),part.size());
        var response=send(builder.PUT(publisher).build(),HttpResponse.BodyHandlers.discarding());checkStatus(response.statusCode(),200);
        String observed=response.headers().firstValue("x-amz-checksum-sha256").orElse(null);
        if(observed!=null&&!Base64.getEncoder().encodeToString(HexFormat.of().parseHex(part.sha256())).equals(observed))throw new IOException("파트 응답 체크섬이 계획과 다릅니다.");
        String etag=response.headers().firstValue("etag").orElse(null);
        if(etag==null||etag.isBlank()||etag.chars().anyMatch(Character::isISOControl))throw new IOException("성공 파트의 ETag가 없습니다.");
        etag=etag.strip();if(etag.startsWith("\"")&&etag.endsWith("\"")&&etag.length()>1)etag=etag.substring(1,etag.length()-1);
        if(etag.isBlank())throw new IOException("성공 파트 ETag가 비었습니다.");return etag;
    }
    static InputStream partStream(Path file,long offset,long size)throws IOException{
        if(offset<0||size<1||offset>Files.size(file)||size>Files.size(file)-offset)throw new IOException("파트 파일 범위가 다릅니다.");
        InputStream input=Files.newInputStream(file);
        try{input.skipNBytes(offset);return new FilterInputStream(input){long remaining=size;
            @Override public int read()throws IOException{if(remaining==0)return -1;int value=super.read();if(value<0)throw new IOException("파트 원본이 일찍 끝났습니다.");remaining--;return value;}
            @Override public int read(byte[] bytes,int start,int length)throws IOException{if(length==0)return 0;if(remaining==0)return -1;int n=in.read(bytes,start,(int)Math.min(length,remaining));if(n<0)throw new IOException("파트 원본이 일찍 끝났습니다.");remaining-=n;return n;}
        };}catch(IOException|RuntimeException failure){try{input.close();}catch(IOException cleanup){failure.addSuppressed(cleanup);}throw failure;}
    }
    MultipartVerified completeMultipart(ResultJournal.Entry entry,MultipartReceipt receipt)throws IOException,InterruptedException{
        var result=multipartPost(entry,receipt.purpose(),"/result-transfers/multipart/"+receipt.transferId()+"/complete",Map.of("parts",receipt.parts().stream().map(p->Map.of("partNumber",p.partNumber(),"size",p.size(),"sha256",p.sha256(),"etag",p.etag())).toList()));
        String version=result.path("versionId").asString();String composite=MultipartReceipt.expectedComposite(receipt.parts());
        if(!receipt.transferId().toString().equals(result.path("transferId").asString())||!"VERIFIED".equals(result.path("state").asString())||!"COMPLETED".equals(result.path("operation").asString())
            ||version==null||version.isBlank()||"null".equals(version)||!"COMPOSITE".equals(result.path("checksumType").asString())||!composite.equals(result.path("checksumValue").asString()))throw new IOException("Multipart 서버 완료 근거가 유효하지 않습니다.");
        return new MultipartVerified(version,composite);
    }
    /** Complete 응답 불명 NORMAL만 현재 소유권과 같은 고정 결합으로 조회한다. 새 업로드/Complete를 실행하지 않는다. */
    MultipartVerified multipartStatus(ResultJournal.Entry entry,MultipartReceipt receipt)throws IOException,InterruptedException{
        if(receipt.purpose()!=S3TransferReceipt.Purpose.NORMAL||receipt.stage()!=MultipartReceipt.Stage.COMPLETE_STARTED||!receipt.held()
            ||receipt.exactVersionId()!=null||receipt.composite()!=null||receipt.parts().stream().anyMatch(part->part.etag()==null))throw new IOException("조회 가능한 Complete 불명 기록이 아닙니다.");
        var metadata=Map.of("purpose","NORMAL","inputFingerprint",receipt.inputFingerprint(),"executionRound",receipt.executionRound(),"fileFormat",receipt.fileFormat(),"fileSize",receipt.fileSize(),"sha256",receipt.wholeSha256());
        var parts=receipt.parts().stream().map(part->Map.of("partNumber",part.partNumber(),"size",part.size(),"sha256",part.sha256())).toList();
        var manifest=Map.of("parts",receipt.parts().stream().map(part->Map.of("partNumber",part.partNumber(),"size",part.size(),"sha256",part.sha256(),"etag",part.etag())).toList());
        var binding=Map.of("uploadId",receipt.uploadId(),"workerUploadTargetFingerprint",receipt.targetFingerprint(),"plan",Map.of("metadata",metadata,"parts",parts),"manifest",manifest);
        var result=multipartPost(entry,receipt.purpose(),"/result-transfers/multipart/"+receipt.transferId()+"/status",binding);
        if(!jsonMapper.readTree(jsonMapper.writeValueAsString(binding)).equals(result.path("binding")))throw new IOException("Multipart 상태 응답의 고정 결합이 다릅니다.");
        var verified=result.path("verification");String version=verified.path("versionId").asString();String composite=MultipartReceipt.expectedComposite(receipt.parts());
        if(!receipt.transferId().toString().equals(verified.path("transferId").asString())||!"VERIFIED".equals(verified.path("state").asString())||!"COMPLETED".equals(verified.path("operation").asString())
            ||version==null||version.isBlank()||"null".equals(version)||!"COMPOSITE".equals(verified.path("checksumType").asString())||!composite.equals(verified.path("checksumValue").asString())||!verified.path("parts").isArray()||!verified.path("parts").isEmpty())throw new IOException("Multipart 상태 응답에 확정 근거가 없습니다.");
        return new MultipartVerified(version,composite);
    }
    void finishMultipart(ResultJournal.Entry entry,MultipartReceipt receipt)throws IOException,InterruptedException{
        if (receipt.stage() != MultipartReceipt.Stage.FINISH_STARTED || receipt.held() || !receipt.matches(entry)) {
            throw new IOException("Multipart 최종 확정 기록이 작업과 다릅니다.");
        }
        var result = finishTransfer(entry, receipt.purpose(), receipt.transferId());
        if (receipt.purpose() == S3TransferReceipt.Purpose.NORMAL && result.path("taskId").longValue() != entry.task().taskId()) {
            throw new IOException("Multipart 최종 확정 응답이 작업과 다릅니다.");
        }
    }
    private JsonNode multipartPost(ResultJournal.Entry entry,S3TransferReceipt.Purpose purpose,String suffix,Map<String,Object> body)throws IOException,InterruptedException{
        var response=send(transferRequest(entry,purpose,suffix).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(jsonMapper.writeValueAsString(body))).build(),HttpResponse.BodyHandlers.ofString());
        checkStatus(response.statusCode(),200);return jsonMapper.readTree(response.body());
    }

    void uploadCandidate(ResultJournal.Entry entry, Path output) throws IOException, InterruptedException {
        HttpRequest request = request("/api/v1/internal/attempts/" + entry.task().attemptId() + "/candidate/output")
                .header("X-Recovery-Secret", entry.task().recoverySecret())
                .header("X-Input-Fingerprint", entry.task().inputFingerprint())
                .header("X-Execution-Round", Integer.toString(entry.task().executionRound()))
                .header("X-Output-Format", entry.fileFormat()).header("X-Output-Size", Long.toString(entry.fileSize()))
                .header("X-Output-Sha256", entry.sha256()).header("Content-Type", "application/octet-stream")
                .PUT(HttpRequest.BodyPublishers.ofFile(output)).build();
        checkStatus(send(request, HttpResponse.BodyHandlers.discarding()).statusCode(), 201);
    }

    void stopped(ResultJournal.Entry entry) throws IOException, InterruptedException {
        HttpRequest request = request("/api/v1/internal/attempts/" + entry.task().attemptId() + "/candidate/stopped")
                .header("X-Recovery-Secret", entry.task().recoverySecret())
                .header("X-Recovery-Task-Id", Long.toString(entry.task().taskId()))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 404) {
            try {
                JsonNode error = jsonMapper.readTree(response.body());
                JsonNode code = error == null ? null : error.get("code");
                if (code != null && code.isString() && "RESULT_RECOVERY_TARGET_REMOVED".equals(code.stringValue())) {
                    throw new WorkerApiException(404, code.stringValue());
                }
            } catch (WorkerApiException failure) { throw failure; }
            catch (RuntimeException failure) { throw new IOException("종료 보고의 오류 응답이 유효하지 않습니다.", failure); }
        }
        checkStatus(response.statusCode(), 204);
    }

    private Map<String, Object> candidateBody(ResultJournal.Entry entry) {
        return Map.of("inputFingerprint", entry.task().inputFingerprint(), "executionRound", entry.task().executionRound(),
                "fileFormat", entry.fileFormat(), "fileSize", entry.fileSize(), "sha256", entry.sha256());
    }

    /**
     * 예상 HTTP 상태가 아닌 응답을 전송 실패로 호출자에게 전달한다.
     */
    private void checkStatus(int actual, int expected) throws IOException {
        if (actual != expected) throw new WorkerApiException(actual);
    }

    /**
     * 프로세스 등록으로 새 Worker ID를 받고 유효한 양수 식별자인지 확인한다.
     */
    public long register(Integer cpuCores, Long memoryBytes) throws IOException, InterruptedException {
        var request = new HashMap<String, Object>();
        request.put("name", workerConfiguration.name());
        request.put("cpuCores", cpuCores);
        request.put("memoryBytes", memoryBytes);
        request.put("renderMemoryLimitBytes", workerConfiguration.memoryConfiguration() == null ? null
                : workerConfiguration.memoryConfiguration().renderLimitBytes());
        JsonNode response = post("/api/v1/internal/workers/register", request, 201);
        JsonNode workerId = response.get("workerId");
        if (workerId == null || !workerId.isIntegralNumber() || !workerId.canConvertToLong() || workerId.longValue() < 1) {
            throw new IOException("Worker 등록 응답의 식별자가 유효하지 않습니다.");
        }
        return workerId.longValue();
    }

    /**
     * 로컬 활성 실행 유무로 단일 슬롯 값을 보고하고 Lease·취소 명령 응답을 반환한다.
     */
    public JsonNode heartbeat(long workerId, List<Long> activeAttemptIds, Double cpuUsagePercent, Long memoryAvailableBytes)
            throws IOException, InterruptedException {
        return heartbeat(workerId, activeAttemptIds, cpuUsagePercent, memoryAvailableBytes, activeAttemptIds.isEmpty() ? 1 : 0);
    }

    JsonNode heartbeat(long workerId, List<Long> activeAttemptIds, Double cpuUsagePercent, Long memoryAvailableBytes, int availableSlots)
            throws IOException, InterruptedException {
        var request = new HashMap<String, Object>();
        request.put("availableSlots", availableSlots);
        request.put("activeAttemptIds", activeAttemptIds);
        request.put("cpuUsagePercent", cpuUsagePercent);
        request.put("memoryAvailableBytes", memoryAvailableBytes);
        return post("/api/v1/internal/workers/" + workerId + "/heartbeat", request, 200);
    }

    /**
     * 내부 JSON 요청의 성공 상태를 확인하며 claim의 204만 정상적인 빈 응답으로 처리한다.
     */
    private JsonNode post(String path, Map<String, Object> body, int expectedStatus) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(workerConfiguration.serverUrl().resolve(path))
                .timeout(Duration.ofSeconds(5)).header("Authorization", "Bearer " + workerConfiguration.apiToken())
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(jsonMapper.writeValueAsString(body))).build();
        HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString());
        if (path.equals("/api/v1/internal/tasks/claim") && response.statusCode() == 204) return null;
        if (response.statusCode() != expectedStatus) {
            throw new WorkerApiException(response.statusCode());
        }
        return jsonMapper.readTree(response.body());
    }

    private <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        try { return httpClient.send(request, handler); }
        catch (IOException failure) { throw new WorkerTransportException(failure); }
    }

    @Override public void close() { httpClient.close(); }
}
