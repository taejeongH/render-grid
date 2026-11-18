package io.rendergrid.server.domain.task.service;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.task.dto.ReceiveTaskResponse;
import io.rendergrid.server.domain.task.exception.TaskErrorCode;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.async.DeferredResult;

@Service
public class TaskReceiveService implements DisposableBean {
    private static final Logger log = LoggerFactory.getLogger(TaskReceiveService.class);
    private record Waiting(UUID requestId, DeferredResult<ResponseEntity<ReceiveTaskResponse>> result) {}

    private final ConcurrentHashMap<Long, Waiting> waitingRequests = new ConcurrentHashMap<>();
    private final TaskReceiveEligibilityService taskReceiveEligibilityService;
    private final boolean enabled;
    private final long timeoutMillis;
    private boolean closed;

    public TaskReceiveService(TaskReceiveEligibilityService taskReceiveEligibilityService,
            @Value("${rendergrid.worker.test-long-poll-enabled:false}") boolean enabled,
            @Value("${rendergrid.worker.receive-timeout:30s}") Duration timeout) {
        if (timeout == null || timeout.compareTo(Duration.ofMillis(1)) < 0 || timeout.compareTo(Duration.ofMinutes(5)) > 0) {
            throw new IllegalArgumentException("수신 대기 시간은 1밀리초 이상 5분 이하여야 합니다.");
        }
        this.taskReceiveEligibilityService = taskReceiveEligibilityService;
        this.enabled = enabled;
        this.timeoutMillis = timeout.toMillis();
    }

    /**
     * 준비 상태 조회 트랜잭션이 끝난 뒤 비동기 응답만 보관한다.
     * 기존 요청은 교체하지 않아 재연결 경합에서 이전 요청과 새 요청이 동시에 작업을 받지 않게 한다.
     */
    public DeferredResult<ResponseEntity<ReceiveTaskResponse>> receive(long workerId, UUID requestId) {
        requireEnabled();
        taskReceiveEligibilityService.requireReady(workerId);
        var result = new DeferredResult<ResponseEntity<ReceiveTaskResponse>>(timeoutMillis);
        Waiting waiting = new Waiting(requestId, result);
        synchronized (this) {
            if (closed) throw new BusinessException(TaskErrorCode.TASK_RECEIVE_CLOSED);
            if (waitingRequests.putIfAbsent(workerId, waiting) != null) {
                throw new BusinessException(TaskErrorCode.TASK_RECEIVE_DUPLICATE);
            }
        }
        result.onTimeout(() -> finish(workerId, waiting, ResponseEntity.noContent().build()));
        result.onError(failure -> {
            waitingRequests.remove(workerId, waiting);
            log.debug("Worker 수신 연결 오류. workerId={}, requestId={}", workerId, requestId, failure);
        });
        result.onCompletion(() -> waitingRequests.remove(workerId, waiting));
        return result;
    }

    /**
     * 서버 내부 TEST 호출자가 확정한 입력을 해당 요청에만 전달한다. Task 선택과 DB 배정을 수행하지 않는다.
     * 등록 전 또는 이미 끝난 세대이면 false를 반환해 호출자가 전달 실패를 인지하게 한다.
     */
    public boolean deliver(long workerId, UUID requestId, ReceiveTaskResponse response) {
        Waiting waiting = waitingRequests.get(workerId);
        return waiting != null && waiting.requestId().equals(requestId)
                && finish(workerId, waiting, ResponseEntity.ok(response));
    }

    /** 연결을 닫는 Worker가 정확한 요청 세대만 해제한다. 이미 종료된 요청은 멱등 성공한다. */
    public void cancel(long workerId, UUID requestId) {
        requireEnabled();
        Waiting waiting = waitingRequests.get(workerId);
        if (waiting != null && waiting.requestId().equals(requestId)) {
            finish(workerId, waiting, ResponseEntity.noContent().build());
        }
    }

    private boolean finish(long workerId, Waiting waiting, ResponseEntity<ReceiveTaskResponse> response) {
        synchronized (waiting) {
            if (!waitingRequests.remove(workerId, waiting)) return false;
            return waiting.result().setResult(response);
        }
    }

    private void requireEnabled() {
        if (!enabled) throw new BusinessException(TaskErrorCode.TASK_RECEIVE_DISABLED);
    }

    /** 서버 종료 시 대기 응답을 끝내고 등록을 해제한다. 배정 상태는 변경하지 않는다. */
    @Override public synchronized void destroy() {
        closed = true;
        waitingRequests.forEach((workerId, waiting) -> finish(workerId, waiting, ResponseEntity.noContent().build()));
    }
}
