package io.rendergrid.worker;

import java.io.IOException;
import java.io.InputStream;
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
        String action=receipt.purpose()==S3TransferReceipt.Purpose.NORMAL?"finalize":"adopt";
        var response=send(transferRequest(entry,receipt.purpose(),"/result-transfers/"+receipt.transferId()+"/"+action).POST(HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.ofString());
        checkStatus(response.statusCode(),200);String status=jsonMapper.readTree(response.body()).path("status").asString();
        if(receipt.purpose()==S3TransferReceipt.Purpose.NORMAL){if(!"COMPLETED".equals(status))throw new IOException("S3 완료 응답이 유효하지 않습니다.");return "ACCEPTED";}
        if(status==null || !List.of("ACCEPTED","CANCELLED","ROUND_CHANGED","ALREADY_COMPLETED").contains(status))throw new IOException("S3 후보 처분이 확정되지 않았습니다.");return status;
    }
    private HttpRequest.Builder transferRequest(ResultJournal.Entry entry,S3TransferReceipt.Purpose purpose,String suffix) {
        var builder=request("/api/v1/internal/attempts/"+entry.task().attemptId()+suffix);
        return purpose==S3TransferReceipt.Purpose.NORMAL?builder.header("X-Worker-Id",Long.toString(entry.workerId())):builder.header("X-Recovery-Secret",entry.task().recoverySecret());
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
