package io.rendergrid.worker;

import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** TEST 중앙 모드의 Long Polling 클라이언트. Heartbeat와 렌더 실행에 사용할 HTTP 연결은 별도로 유지한다. */
public final class WorkerTaskReceiver implements AutoCloseable {
    private static final Logger logger = Logger.getLogger(WorkerTaskReceiver.class.getName());
    private final WorkerConfiguration workerConfiguration;
    private final long workerId;
    private final Duration backoffBase;
    private final Duration backoffMax;
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final JsonMapper jsonMapper = JsonMapper.builder().build();
    private final AtomicBoolean receiving = new AtomicBoolean();
    private final Object lifecycle = new Object();
    private volatile boolean closed;
    private volatile UUID requestId;
    private volatile UUID lastCancelledRequestId;

    public WorkerTaskReceiver(WorkerConfiguration workerConfiguration, long workerId) {
        this(workerConfiguration, workerId, Duration.ofMillis(500), Duration.ofSeconds(30));
    }

    public WorkerTaskReceiver(WorkerConfiguration workerConfiguration, long workerId, Duration backoffBase, Duration backoffMax) {
        if (workerId < 1 || backoffBase == null || backoffMax == null || backoffBase.toMillis() < 1
                || backoffMax.compareTo(backoffBase) < 0 || backoffMax.compareTo(Duration.ofMinutes(5)) > 0) {
            throw new IllegalArgumentException("유효한 Worker ID와 1밀리초 이상 5분 이하의 재연결 범위가 필요합니다.");
        }
        this.workerConfiguration = workerConfiguration;
        this.workerId = workerId;
        this.backoffBase = backoffBase;
        this.backoffMax = backoffMax;
    }

    /**
     * 대기 만료 204는 호출자에게 반환하고 일시 오류만 지수 Backoff와 Full Jitter로 재연결한다.
     * 동일 객체의 동시 수신을 막고 영구 거부나 잘못된 응답은 자동 재시도하지 않는다.
     */
    public ReceivedTask receive() throws IOException, InterruptedException {
        if (!receiving.compareAndSet(false, true)) throw new IllegalStateException("수신 요청은 하나만 실행할 수 있습니다.");
        int failures = 0;
        boolean duplicateRecovered = false;
        try {
            while (true) {
                if (requestId != null) {
                    cancelPending();
                    if (requestId != null) {
                        awaitRetry(failures++, 0);
                        continue;
                    }
                }
                UUID currentRequestId;
                synchronized (lifecycle) {
                    if (closed) throw new IOException("수신 클라이언트가 종료되었습니다.");
                    currentRequestId = UUID.randomUUID();
                    requestId = currentRequestId;
                }
                long retryAfter = 0;
                try {
                    var request = request("/api/v1/internal/tasks/receive", Duration.ofSeconds(35))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(jsonMapper.writeValueAsString(Map.of("requestId", currentRequestId)))).build();
                    var response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                    if (response.statusCode() == 204) { requestId = null; return null; }
                    if (response.statusCode() == 200) {
                        requestId = null;
                        return parse(response.body());
                    }
                    WorkerApiException failure = failure(response);
                    if (failure.statusCode() == 409 && "TASK_RECEIVE_DUPLICATE".equals(failure.errorCode())
                            && !duplicateRecovered && recoverPreviousRequest(currentRequestId)) {
                        // 지연 도착한 직전 자기 요청을 실제 해제한 경우에만 한 번 새 수신을 허용한다.
                        duplicateRecovered = true;
                        cancelPending();
                        awaitRetry(failures++, 0);
                        continue;
                    }
                    if (!failure.isRetryable()) throw failure;
                    retryAfter = retryAfterMillis(response);
                    logger.log(Level.WARNING, "수신 요청 일시 거부: HTTP {0}", response.statusCode());
                } catch (WorkerApiException failure) {
                    throw failure;
                } catch (HttpTimeoutException | ConnectException failure) {
                    logger.log(Level.WARNING, "수신 연결 시간 초과 또는 연결 실패, 재연결합니다.", failure);
                } catch (IOException failure) {
                    // 응답 파싱은 아래 별도 경로에서 수행해 프로토콜 오류를 재연결로 감추지 않는다.
                    if (requestId == null) throw failure;
                    logger.log(Level.WARNING, "수신 연결 오류, 재연결합니다.", failure);
                }
                cancelPending();
                awaitRetry(failures++, retryAfter);
            }
        } finally {
            cancelPending();
            receiving.set(false);
        }
    }

    /** 해제 실패가 남으면 새 요청을 보내지 않고 같은 세대 정리를 재시도한다. 종료 시 대기는 즉시 깨어난다. */
    private void awaitRetry(int failures, long retryAfter) throws IOException, InterruptedException {
        long cap = backoffBase.toMillis();
        for (int i = 0; i < Math.min(failures, 30) && cap < backoffMax.toMillis(); i++) cap = Math.min(cap * 2, backoffMax.toMillis());
        long delay = Math.max(retryAfter, ThreadLocalRandom.current().nextLong(cap + 1));
        synchronized (lifecycle) {
            if (closed) throw new IOException("수신 클라이언트가 종료되었습니다.");
            long started = System.nanoTime();
            long remaining = delay;
            while (!closed && remaining > 0) {
                lifecycle.wait(remaining);
                remaining = delay - Duration.ofNanos(System.nanoTime() - started).toMillis();
            }
        }
    }

    /** 실행 입력의 타입과 범위를 검사한다. 비밀값이 들어온 응답은 새 프로토콜로 인정하지 않는다. */
    private ReceivedTask parse(String body) throws IOException {
        try {
            JsonNode input = jsonMapper.readTree(body);
            for (String key : new String[]{"taskId", "attemptId", "projectId", "frameNumber", "executionRound"}) {
                JsonNode value = input.get(key);
                if (value == null || !value.isIntegralNumber() || !value.canConvertToLong()
                        || (!key.equals("frameNumber") && value.longValue() < 1)
                        || ((key.equals("frameNumber") || key.equals("executionRound")) && !value.canConvertToInt())) throw invalid();
            }
            for (String key : new String[]{"blendFile", "sceneName", "renderEngine", "device", "inputFingerprint", "leaseExpiresAt"}) {
                if (input.get(key) == null || !input.get(key).isString() || input.get(key).stringValue().isBlank()) throw invalid();
            }
            if (input.has("recoverySecret") || !input.get("inputFingerprint").stringValue().matches("[0-9a-f]{64}")) throw invalid();
            return new ReceivedTask(input.get("taskId").longValue(), input.get("attemptId").longValue(),
                    Instant.parse(input.get("leaseExpiresAt").stringValue()), input.get("projectId").longValue(),
                    input.get("blendFile").stringValue(), input.get("sceneName").stringValue(), input.get("frameNumber").intValue(),
                    input.get("renderEngine").stringValue(), input.get("device").stringValue(),
                    input.get("inputFingerprint").stringValue(), input.get("executionRound").intValue());
        } catch (RuntimeException failure) { throw new IOException("수신 응답이 유효하지 않습니다.", failure); }
    }

    private IOException invalid() { return new IOException("수신 응답이 유효하지 않습니다."); }

    private WorkerApiException failure(HttpResponse<String> response) {
        String code = null;
        try {
            JsonNode input = jsonMapper.readTree(response.body());
            if (input != null && input.get("code") != null && input.get("code").isString()) code = input.get("code").stringValue();
        } catch (RuntimeException malformed) { logger.log(Level.FINE, "서버 오류 응답에 오류 코드가 없습니다.", malformed); }
        return new WorkerApiException(response.statusCode(), code);
    }

    private long retryAfterMillis(HttpResponse<?> response) {
        String value = response.headers().firstValue("Retry-After").orElse(null);
        if (value == null) return 0;
        try {
            long seconds = Long.parseLong(value);
            return Math.multiplyExact(Math.max(0, seconds), 1000);
        } catch (NumberFormatException | ArithmeticException failure) {
            try {
                return Math.max(0, Duration.between(Instant.now(), ZonedDateTime.parse(value,
                        DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()).toMillis());
            } catch (RuntimeException invalid) { logger.log(Level.FINE, "Retry-After 값을 해석할 수 없습니다.", invalid); return 0; }
        }
    }

    private HttpRequest.Builder request(String path, Duration timeout) {
        return HttpRequest.newBuilder(workerConfiguration.serverUrl().resolve(path)).timeout(timeout)
                .header("Authorization", "Bearer " + workerConfiguration.apiToken()).header("X-Worker-Id", Long.toString(workerId));
    }

    /** 연결 단절을 서버가 즉시 알 수 없으므로 정확한 이전 요청을 명시적으로 해제한다. 실패 시 서버 timeout이 보완한다. */
    private void cancelPending() {
        UUID id = requestId;
        if (id == null) return;
        String disposition = cancelRequest(id);
        if (disposition != null && id.equals(requestId)) {
            lastCancelledRequestId = id;
            requestId = null;
        }
    }

    /** 다른 클라이언트의 중복 요청은 건드리지 않고 직전 자기 UUID의 실제 해제 성공만 인정한다. */
    private boolean recoverPreviousRequest(UUID currentId) {
        UUID previous = lastCancelledRequestId;
        return previous != null && !previous.equals(currentId) && "CANCELLED".equals(cancelRequest(previous));
    }

    private String cancelRequest(UUID id) {
        try (var cancellationClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
            var response = cancellationClient.send(request("/api/v1/internal/tasks/receive/" + id, Duration.ofSeconds(5))
                    .DELETE().build(), HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() != 204) logger.log(Level.WARNING, "수신 대기 해제 거부: HTTP {0}", response.statusCode());
            else {
                String disposition = response.headers().firstValue("X-Receive-Disposition").orElse("NOT_FOUND");
                if (!disposition.equals("CANCELLED") && !disposition.equals("NOT_FOUND")) {
                    logger.warning("수신 대기 해제 응답이 유효하지 않습니다.");
                    return null;
                }
                return disposition;
            }
        } catch (IOException failure) { logger.log(Level.WARNING, "수신 대기 해제 실패, 서버 timeout으로 정리됩니다.", failure); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
        return null;
    }

    /** 대기 중 HTTP 요청과 Backoff를 깨운다. 기존 렌더·Heartbeat 클라이언트에는 영향을 주지 않는다. */
    @Override public void close() {
        synchronized (lifecycle) { closed = true; lifecycle.notifyAll(); }
        httpClient.shutdownNow();
        cancelPending();
        httpClient.close();
    }
}
