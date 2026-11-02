package io.rendergrid.worker;

import java.io.IOException;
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
        if (response.statusCode() != expectedStatus) {
            throw new IOException("Worker 내부 API 요청이 실패했습니다. HTTP 상태: " + response.statusCode());
        }
        return jsonMapper.readTree(response.body());
    }

    @Override public void close() { httpClient.close(); }
}
