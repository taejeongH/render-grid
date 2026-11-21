package io.rendergrid.server.domain.task.service;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.task.dto.ReceiveTaskResponse;
import io.rendergrid.server.domain.task.exception.TaskErrorCode;
import io.rendergrid.server.common.config.SchedulingProperties;
import io.rendergrid.server.common.config.TestPerformanceEvents;
import io.rendergrid.server.common.config.SchedulingProperties.Mode;
import java.time.Duration;
import java.util.UUID;
import java.util.LinkedHashMap;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.async.DeferredResult;

@Service
public class TaskReceiveService implements DisposableBean {
    private static final Logger log = LoggerFactory.getLogger(TaskReceiveService.class);
    private static final class Waiting {
        private final UUID requestId;
        private final long sequence;
        private final DeferredResult<ResponseEntity<ReceiveTaskResponse>> result;
        private boolean ready;
        private long readyAtNanos;

        private Waiting(UUID requestId, long sequence, DeferredResult<ResponseEntity<ReceiveTaskResponse>> result) {
            this.requestId = requestId;
            this.sequence = sequence;
            this.result = result;
        }
    }

    private final ConcurrentHashMap<Long, Waiting> waitingRequests = new ConcurrentHashMap<>();
    private final TaskReceiveEligibilityService taskReceiveEligibilityService;
    private final TaskDeliveryService taskDeliveryService;
    private final boolean enabled;
    private final long timeoutMillis;
    private final SchedulingProperties schedulingProperties;
    private final ApplicationEventPublisher applicationEventPublisher;
    private boolean closed;
    private long registrationSequence;

    public TaskReceiveService(TaskReceiveEligibilityService taskReceiveEligibilityService,
            @Value("${rendergrid.worker.test-long-poll-enabled:false}") boolean enabled,
            @Value("${rendergrid.worker.receive-timeout:30s}") Duration timeout,
            SchedulingProperties schedulingProperties, ApplicationEventPublisher applicationEventPublisher,
            TaskDeliveryService taskDeliveryService) {
        if (timeout == null || timeout.compareTo(Duration.ofMillis(1)) < 0 || timeout.compareTo(Duration.ofMinutes(5)) > 0) {
            throw new IllegalArgumentException("수신 대기 시간은 1밀리초 이상 5분 이하여야 합니다.");
        }
        this.taskReceiveEligibilityService = taskReceiveEligibilityService;
        this.taskDeliveryService = taskDeliveryService;
        this.enabled = enabled;
        this.timeoutMillis = timeout.toMillis();
        this.schedulingProperties = schedulingProperties;
        this.applicationEventPublisher = applicationEventPublisher;
    }

    /**
     * 준비 상태 조회보다 먼저 요청을 등록해 조회 중 도착한 해제도 같은 세대를 종료하게 한다.
     * 조회 이후에는 다시 등록하지 않으며 비동기 대기에는 트랜잭션을 유지하지 않는다.
     * 기존 요청은 교체하지 않아 재연결 경합에서 이전 요청과 새 요청이 동시에 작업을 받지 않게 한다.
     */
    public DeferredResult<ResponseEntity<ReceiveTaskResponse>> receive(long workerId, UUID requestId) {
        var result = new DeferredResult<ResponseEntity<ReceiveTaskResponse>>(timeoutMillis);
        Waiting waiting;
        synchronized (this) {
            if (closed) throw new BusinessException(TaskErrorCode.TASK_RECEIVE_CLOSED);
            // 순번 발급과 실제 등록을 같은 임계 구역에 두어 뒤늦은 등록이 순서를 역전하지 않게 한다.
            waiting = new Waiting(requestId, ++registrationSequence, result);
            if (waitingRequests.putIfAbsent(workerId, waiting) != null) {
                throw new BusinessException(TaskErrorCode.TASK_RECEIVE_DUPLICATE);
            }
        }
        if (TestPerformanceEvents.enabled()) TestPerformanceEvents.record("receive_registered", "workerId", workerId, "requestId", requestId.toString(), "sequence", waiting.sequence);
        result.onTimeout(() -> finish(workerId, waiting, ResponseEntity.noContent().build()));
        result.onError(failure -> {
            waitingRequests.remove(workerId, waiting);
            log.debug("Worker 수신 연결 오류. workerId={}, requestId={}", workerId, requestId, failure);
        });
        result.onCompletion(() -> waitingRequests.remove(workerId, waiting));
        try {
            // 모드 롤백 뒤에도 이미 커밋된 중앙 배정은 회수할 수 있다. 새 배정 허용과 구분한다.
            var delivery = taskDeliveryService.current(workerId);
            if (delivery.isPresent()) {
                finish(workerId, waiting, ResponseEntity.ok(delivery.get()));
                return result;
            }
            requireEnabled();
            taskReceiveEligibilityService.requireReady(workerId);
            synchronized (waiting) {
                if (waitingRequests.get(workerId) == waiting) {
                    waiting.readyAtNanos = System.nanoTime();
                    waiting.ready = true;
                }
            }
            applicationEventPublisher.publishEvent(new SchedulingRequested());
        } catch (RuntimeException failure) {
            // 이미 새 요청이 등록됐더라도 실패한 이전 조회의 등록만 정리한다.
            waitingRequests.remove(workerId, waiting);
            throw failure;
        }
        return result;
    }

    /**
     * 서버 내부 TEST 호출자가 확정한 입력을 해당 요청에만 전달한다. Task 선택과 DB 배정을 수행하지 않는다.
     * 등록 전 또는 이미 끝난 세대이면 false를 반환해 호출자가 전달 실패를 인지하게 한다.
     */
    public boolean deliver(long workerId, UUID requestId, ReceiveTaskResponse response) {
        Waiting waiting = waitingRequests.get(workerId);
        if (waiting == null) return false;
        synchronized (waiting) {
            return isReady(waiting) && waiting.requestId.equals(requestId)
                    && finish(workerId, waiting, ResponseEntity.ok(response));
        }
    }

    /** 준비된 대기 세대를 등록 순서로 반환한다. C의 DB 후보 정렬과 Lock 아래 최종 검사를 대신하지 않는다. */
    public Map<Long, UUID> readyRequests() {
        Map<Long, UUID> targets = new LinkedHashMap<>();
        waitingRequests.entrySet().stream().sorted(Comparator.comparingLong(entry -> entry.getValue().sequence))
                .forEach(entry -> {
            long workerId = entry.getKey();
            Waiting waiting = entry.getValue();
            synchronized (waiting) {
                if (isReady(waiting) && waitingRequests.get(workerId) == waiting) targets.put(workerId, waiting.requestId);
            }
        });
        return targets;
    }

    public boolean isReady(long workerId, UUID requestId) {
        Waiting waiting = waitingRequests.get(workerId);
        if (waiting == null) return false;
        synchronized (waiting) {
            return waitingRequests.get(workerId) == waiting && waiting.requestId.equals(requestId) && isReady(waiting);
        }
    }

    private boolean isReady(Waiting waiting) {
        return waiting.ready && !waiting.result.isSetOrExpired()
                && System.nanoTime() - waiting.readyAtNanos < Duration.ofMillis(timeoutMillis).toNanos();
    }

    /** 연결을 닫는 Worker가 정확한 요청 세대만 해제한다. 이미 종료된 요청은 멱등 성공한다. */
    public boolean cancel(long workerId, UUID requestId) {
        Waiting waiting = waitingRequests.get(workerId);
        if (waiting != null && waiting.requestId.equals(requestId)) {
            return finish(workerId, waiting, ResponseEntity.noContent().build());
        }
        return false;
    }

    private boolean finish(long workerId, Waiting waiting, ResponseEntity<ReceiveTaskResponse> response) {
        synchronized (waiting) {
            if (!waitingRequests.remove(workerId, waiting)) return false;
            return waiting.result.setResult(response);
        }
    }

    private void requireEnabled() {
        if (!enabled) throw new BusinessException(TaskErrorCode.TASK_RECEIVE_DISABLED);
        if (schedulingProperties.assignmentMode() != Mode.CENTRAL_LONG_POLL) {
            throw new BusinessException(TaskErrorCode.TASK_ASSIGNMENT_MODE_MISMATCH);
        }
    }

    /** 서버 종료 시 대기 응답을 끝내고 등록을 해제한다. 배정 상태는 변경하지 않는다. */
    @Override public synchronized void destroy() {
        closed = true;
        waitingRequests.forEach((workerId, waiting) -> finish(workerId, waiting, ResponseEntity.noContent().build()));
    }
}
