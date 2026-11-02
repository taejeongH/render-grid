package io.rendergrid.worker;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.net.http.*;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

public final class WorkerApiClient implements AutoCloseable {
    private final WorkerConfiguration workerConfiguration;
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    public WorkerApiClient(WorkerConfiguration workerConfiguration) { this.workerConfiguration = workerConfiguration; }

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
                response.get("renderEngine").stringValue(), response.get("device").stringValue());
    }

    public InputStream openProject(long projectId) throws IOException, InterruptedException {
        HttpRequest request = request("/api/v1/internal/projects/" + projectId + "/archive").GET().build();
        HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try {
            checkStatus(response.statusCode(), 200);
            return response.body();
        } catch (IOException failure) {
            try { response.body().close(); }
            catch (IOException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            throw failure;
        }
    }

    public void start(long attemptId, long workerId) throws IOException, InterruptedException {
        sendAttempt(attemptId, workerId, "start", "POST", HttpRequest.BodyPublishers.noBody(), "application/json");
    }

    public void cancelled(long attemptId, long workerId) throws IOException, InterruptedException {
        sendAttempt(attemptId, workerId, "cancelled", "POST", HttpRequest.BodyPublishers.noBody(), "application/json");
    }

    public void report(long attemptId, long workerId, ExecutionReport report) throws IOException, InterruptedException {
        sendAttempt(attemptId, workerId, "execution", "POST", HttpRequest.BodyPublishers.ofString(jsonMapper.writeValueAsString(report)), "application/json");
    }

    public void fail(long attemptId, long workerId, ExecutionReport report) throws IOException, InterruptedException {
        var body = new HashMap<String, Object>();
        body.put("failureReason", report.failureReason());
        body.put("errorMessage", report.errorMessage());
        sendAttempt(attemptId, workerId, "fail", "POST", HttpRequest.BodyPublishers.ofString(jsonMapper.writeValueAsString(body)), "application/json");
    }

    public void uploadLog(long attemptId, long workerId, Path log) throws IOException, InterruptedException {
        sendAttempt(attemptId, workerId, "log", "PUT", HttpRequest.BodyPublishers.ofFile(log), "application/octet-stream");
    }

    public void uploadOutput(long attemptId, long workerId, Path output) throws IOException, InterruptedException {
        HttpRequest request = request("/api/v1/internal/attempts/" + attemptId + "/output")
                .header("X-Worker-Id", Long.toString(workerId)).header("Content-Type", "application/octet-stream")
                .PUT(HttpRequest.BodyPublishers.ofFile(output)).build();
        checkStatus(httpClient.send(request, HttpResponse.BodyHandlers.discarding()).statusCode(), 201);
    }

    public void complete(long attemptId, long workerId, String format) throws IOException, InterruptedException {
        HttpRequest request = request("/api/v1/internal/attempts/" + attemptId + "/complete")
                .header("X-Worker-Id", Long.toString(workerId)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonMapper.writeValueAsString(Map.of("fileFormat", format)))).build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        checkStatus(response.statusCode(), 200);
        JsonNode result = jsonMapper.readTree(response.body());
        if (result.get("status") == null || !"COMPLETED".equals(result.get("status").stringValue())) {
            throw new IOException("작업 완료 응답이 유효하지 않습니다.");
        }
    }

    private void sendAttempt(long attemptId, long workerId, String action, String method, HttpRequest.BodyPublisher body, String contentType)
            throws IOException, InterruptedException {
        HttpRequest request = request("/api/v1/internal/attempts/" + attemptId + "/" + action)
                .header("X-Worker-Id", Long.toString(workerId)).header("Content-Type", contentType).method(method, body).build();
        checkStatus(httpClient.send(request, HttpResponse.BodyHandlers.discarding()).statusCode(), 204);
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(workerConfiguration.serverUrl().resolve(path)).timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + workerConfiguration.apiToken());
    }

    private void checkStatus(int actual, int expected) throws IOException {
        if (actual != expected) throw new IOException("Worker 내부 API 요청이 실패했습니다. HTTP 상태: " + actual);
    }

    public long register(Integer cpuCores, Long memoryBytes) throws IOException, InterruptedException {
        var request = new HashMap<String, Object>();
        request.put("name", workerConfiguration.name());
        request.put("cpuCores", cpuCores);
        request.put("memoryBytes", memoryBytes);
        JsonNode response = post("/api/v1/internal/workers/register", request, 201);
        JsonNode workerId = response.get("workerId");
        if (workerId == null || !workerId.isIntegralNumber() || !workerId.canConvertToLong() || workerId.longValue() < 1) {
            throw new IOException("Worker 등록 응답의 식별자가 유효하지 않습니다.");
        }
        return workerId.longValue();
    }

    public JsonNode heartbeat(long workerId, List<Long> activeAttemptIds, Double cpuUsagePercent, Long memoryAvailableBytes)
            throws IOException, InterruptedException {
        var request = new HashMap<String, Object>();
        request.put("availableSlots", activeAttemptIds.isEmpty() ? 1 : 0);
        request.put("activeAttemptIds", activeAttemptIds);
        request.put("cpuUsagePercent", cpuUsagePercent);
        request.put("memoryAvailableBytes", memoryAvailableBytes);
        return post("/api/v1/internal/workers/" + workerId + "/heartbeat", request, 200);
    }

    private JsonNode post(String path, Map<String, Object> body, int expectedStatus) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(workerConfiguration.serverUrl().resolve(path))
                .timeout(Duration.ofSeconds(5)).header("Authorization", "Bearer " + workerConfiguration.apiToken())
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(jsonMapper.writeValueAsString(body))).build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (path.equals("/api/v1/internal/tasks/claim") && response.statusCode() == 204) return null;
        if (response.statusCode() != expectedStatus) {
            throw new IOException("Worker 내부 API 요청이 실패했습니다. HTTP 상태: " + response.statusCode());
        }
        return jsonMapper.readTree(response.body());
    }

    @Override public void close() { httpClient.close(); }
}
