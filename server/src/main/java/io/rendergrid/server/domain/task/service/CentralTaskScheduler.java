package io.rendergrid.server.domain.task.service;

import io.rendergrid.server.common.config.SchedulingProperties;
import io.rendergrid.server.common.config.TestPerformanceEvents;
import io.rendergrid.server.common.config.SchedulingProperties.Mode;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.task.exception.TaskErrorCode;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
@EnableScheduling
public class CentralTaskScheduler implements DisposableBean {
    private static final Logger log = LoggerFactory.getLogger(CentralTaskScheduler.class);
    private final TaskAssignmentService taskAssignmentService;
    private final TaskReceiveService taskReceiveService;
    private final SchedulingProperties schedulingProperties;
    private final boolean enabled;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("central-assignment").factory());
    private final AtomicBoolean requested = new AtomicBoolean();
    private final AtomicBoolean scheduled = new AtomicBoolean();
    private volatile boolean closed;

    public CentralTaskScheduler(TaskAssignmentService taskAssignmentService, TaskReceiveService taskReceiveService,
                                SchedulingProperties schedulingProperties,
                                @Value("${rendergrid.worker.test-long-poll-enabled:false}") boolean testLongPollEnabled) {
        if (schedulingProperties.assignmentMode() == Mode.CENTRAL_LONG_POLL && !testLongPollEnabled) {
            throw new IllegalArgumentException("중앙 배정은 TEST Long Polling을 명시적으로 활성화해야 합니다.");
        }
        this.taskAssignmentService = taskAssignmentService;
        this.taskReceiveService = taskReceiveService;
        this.schedulingProperties = schedulingProperties;
        this.enabled = schedulingProperties.assignmentMode() == Mode.CENTRAL_LONG_POLL;
    }

    /** 트랜잭션 이벤트는 커밋 뒤, 수신 등록처럼 트랜잭션 밖의 이벤트는 즉시 실행 계기로 사용한다. */
    @TransactionalEventListener(fallbackExecution = true)
    public void onRequested(SchedulingRequested event) { requestExecution(); }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() { requestExecution(); }

    /** 이벤트가 누락되거나 재시도 가능 시각에 도달해도 DB 상태를 기준으로 배정을 재개한다. */
    @Scheduled(fixedDelayString = "${rendergrid.scheduler.scan-interval:1s}")
    public void rescan() { requestExecution(); }

    public void requestExecution() {
        if (!enabled || closed) return;
        requested.set(true);
        schedule();
    }

    private void schedule() {
        if (closed || !scheduled.compareAndSet(false, true)) return;
        try { executor.execute(this::runBatch); }
        catch (RejectedExecutionException failure) {
            scheduled.set(false);
            if (!closed) throw failure;
        }
    }

    /** 상한 도달 시 실행기를 반환한 뒤 후속 작업을 한 번 예약한다. 실행 중 들어온 이벤트도 보존한다. */
    private void runBatch() {
        boolean failed = false;
        try {
            requested.set(false);
            int assigned = 0;
            while (!closed && assigned < schedulingProperties.assignmentBatchSize()) {
                // 수신자가 없으면 트랜잭션 프록시 진입과 DB 연결 확보도 생략한다.
                if (taskReceiveService.readyRequests().isEmpty()) break;
                var assignment = TestPerformanceEvents.enabled()
                        ? TestPerformanceEvents.assignment("CENTRAL_LONG_POLL", taskAssignmentService::assignNext)
                        : taskAssignmentService.assignNext();
                if (assignment.isEmpty()) break;
                var delivery = assignment.get();
                assigned++;
                if (!taskReceiveService.deliver(delivery.workerId(), delivery.requestId(), delivery.response())) {
                    // 커밋 후 연결 소실은 권한을 임의로 회수하지 않는다. 영속 재전달은 #112에서 구현한다.
                    log.warn("배정 커밋 후 수신 연결 소실. workerId={}, attemptId={}", delivery.workerId(), delivery.response().attemptId());
                }
            }
            if (assigned == schedulingProperties.assignmentBatchSize()) requested.set(true);
        } catch (BusinessException failure) {
            failed = true;
            if (failure.getErrorCode() == TaskErrorCode.TASK_RECEIVE_NOT_READY) log.debug("배정 중 수신 요청 종료, DB 검사에서 재개합니다.", failure);
            else log.error("중앙 배정 실패, DB 검사에서 재개합니다.", failure);
        } catch (RuntimeException failure) {
            failed = true;
            log.error("중앙 배정 실패, DB 검사에서 재개합니다.", failure);
        } finally {
            scheduled.set(false);
            // 실패를 즉시 무한 재예약하지 않는다. 남은 요청은 다음 이벤트 또는 1초 검사에서 실행한다.
            if (!failed && requested.get() && !closed) schedule();
        }
    }

    @Override public void destroy() throws InterruptedException {
        closed = true;
        executor.shutdownNow();
        if (!executor.awaitTermination(10, TimeUnit.SECONDS)) log.error("중앙 배정 실행기가 종료 제한 시간을 초과했습니다.");
    }
}
