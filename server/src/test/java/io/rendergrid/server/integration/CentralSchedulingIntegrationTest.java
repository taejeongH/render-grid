package io.rendergrid.server.integration;

import io.rendergrid.server.ServerApplication;
import io.rendergrid.server.common.config.SchedulingProperties;
import io.rendergrid.server.common.config.SchedulingProperties.Mode;
import io.rendergrid.server.common.config.WorkerProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.entity.Job;
import io.rendergrid.server.domain.job.entity.JobStatus;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.job.service.JobService;
import io.rendergrid.server.domain.metadata.dto.SceneMetadataResponse;
import io.rendergrid.server.domain.metadata.service.BlenderMetadataAnalyzer;
import io.rendergrid.server.domain.project.entity.Project;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.job.dto.CreateJobRequest;
import io.rendergrid.server.domain.task.entity.Task;
import io.rendergrid.server.domain.task.entity.TaskStatus;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository;
import io.rendergrid.server.domain.task.service.TaskAssignmentService;
import io.rendergrid.server.domain.task.service.TaskAssignmentService.AssignedDelivery;
import io.rendergrid.server.domain.task.service.TaskReceiveService;
import io.rendergrid.server.domain.task.service.TaskReceiveEligibilityService;
import io.rendergrid.server.domain.task.service.TaskSelectionService;
import io.rendergrid.server.domain.task.service.CentralTaskScheduler;
import io.rendergrid.server.domain.worker.dto.RegisterWorkerRequest;
import io.rendergrid.server.domain.worker.dto.HeartbeatRequest;
import io.rendergrid.server.domain.worker.service.WorkerService;
import io.rendergrid.server.domain.worker.repository.WorkerRepository;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.sql.Timestamp;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.*;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.async.DeferredResult;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.AdditionalAnswers.delegatesTo;

@Tag("postgres")
class CentralSchedulingIntegrationTest {
    private static final String SCHEMA = "rg_central_" + UUID.randomUUID().toString().replace("-", "");
    private static ConfigurableApplicationContext context;
    private static Path storage;
    private final SchedulingProperties properties = new SchedulingProperties(Mode.CENTRAL_LONG_POLL, Duration.ofSeconds(1), 64);
    private TaskReceiveService receiver;
    private TaskAssignmentService assignment;

    @BeforeAll static void start() throws Exception {
        storage = Files.createTempDirectory("central-integration-");
        context = open("PULL", "1s");
    }

    private static ConfigurableApplicationContext open(String mode, String interval) {
        return new SpringApplicationBuilder(ServerApplication.class).web(WebApplicationType.NONE)
                .initializers(app -> app.getEnvironment().getPropertySources().addFirst(new MapPropertySource("central-integration", Map.ofEntries(
                        Map.entry("rendergrid.worker.api-token", "integration-token"),
                        Map.entry("rendergrid.worker.detection-enabled", "false"),
                        Map.entry("rendergrid.scheduler.assignment-mode", mode),
                        Map.entry("rendergrid.scheduler.scan-interval", interval),
                        Map.entry("rendergrid.worker.test-long-poll-enabled", "true"),
                        Map.entry("spring.datasource.url", System.getenv("TEST_DB_URL")),
                        Map.entry("spring.datasource.username", System.getenv("TEST_DB_USERNAME")),
                        Map.entry("spring.datasource.password", System.getenv("TEST_DB_PASSWORD")),
                        Map.entry("spring.datasource.hikari.schema", SCHEMA),
                        Map.entry("spring.flyway.default-schema", SCHEMA),
                        Map.entry("spring.jpa.properties.hibernate.default_schema", SCHEMA),
                        Map.entry("rendergrid.projects-directory", storage.resolve(mode + "/projects").toString()),
                        Map.entry("rendergrid.outputs-directory", storage.resolve(mode + "/outputs").toString()),
                        Map.entry("rendergrid.analysis-directory", storage.resolve(mode + "/analysis").toString())
                )))).run();
    }

    @BeforeEach void reset() {
        sql().execute("TRUNCATE render_output, task_attempt, task, job, project, worker CASCADE");
        // 수동 경합 검증에서는 자동 실행기를 켜지 않고 동일한 실제 DB 배정 경로를 명시적 트랜잭션으로 호출한다.
        receiver = new TaskReceiveService(bean(TaskReceiveEligibilityService.class), true, Duration.ofSeconds(30), properties, context);
        assignment = assignment(bean(WorkerRepository.class), bean(JobService.class));
    }

    @AfterEach void closeReceiver() { receiver.destroy(); }
    @AfterAll static void stop() {
        if (context != null) {
            try { sql().execute("DROP SCHEMA " + SCHEMA + " CASCADE"); }
            finally { context.close(); }
        }
    }

    private TaskAssignmentService assignment(WorkerRepository workerRepository, JobService jobService) {
        return new TaskAssignmentService(bean(JobRepository.class), bean(TaskRepository.class), bean(TaskAttemptRepository.class),
                workerRepository, jobService, bean(WorkerProperties.class), bean(Clock.class), bean(TaskSelectionService.class), properties, receiver);
    }

    private static <T> T bean(Class<T> type) { return context.getBean(type); }
    private static JdbcTemplate sql() { return bean(JdbcTemplate.class); }
    private static <T> T tx(Supplier<T> work) {
        return new TransactionTemplate(bean(PlatformTransactionManager.class)).execute(status -> work.get());
    }

    private long worker(Integer cores) {
        long id = bean(WorkerService.class).register(new RegisterWorkerRequest("worker", cores, null));
        bean(WorkerService.class).heartbeat(id, new HeartbeatRequest(1, null, null, List.of()));
        return id;
    }

    private Job job(int frames) {
        return tx(() -> {
            Project project = bean(ProjectRepository.class).save(new Project("fixture", "fixture.zip", Instant.now()));
            Job job = bean(JobRepository.class).save(new Job(project.getId(), "scene.blend", "Scene", 1, frames,
                    JobStatus.PENDING, Instant.now(), null, null));
            for (int frame = 1; frame <= frames; frame++) bean(TaskRepository.class).save(new Task(job.getId(), frame,
                    TaskStatus.PENDING, 1, 0, null, Instant.now(), Instant.now()));
            return job;
        });
    }

    private UUID ready(long workerId) {
        UUID id = UUID.randomUUID(); receiver.receive(workerId, id); return id;
    }

    private AssignedDelivery next() {
        AssignedDelivery result = tx(() -> assignment.assignNext()).orElseThrow();
        assertTrue(receiver.deliver(result.workerId(), result.requestId(), result.response()));
        return result;
    }

    @Test void fifoUsesFastestReadyWorkerRegardlessOfRequestOrder() {
        Job first = job(2);
        job(1);
        long slow = worker(1), fast = worker(3), middle = worker(2);
        ready(slow); ready(fast); ready(middle);
        var a = next(); var b = next();
        assertEquals(fast, a.workerId());
        assertEquals(middle, b.workerId());
        assertEquals(1, a.response().frameNumber());
        assertEquals(2, b.response().frameNumber());
        assertEquals(first.getId(), bean(TaskRepository.class).findById(b.response().taskId()).orElseThrow().getJobId());
        assertEquals(2, bean(TaskAttemptRepository.class).count());
        assertThrows(BusinessException.class, () -> assignment.claim(slow));
    }

    @Test void noReceiverReturnsWithoutWaitingForJobLockAndReconnectPreservesIdleSince() throws Exception {
        Job job = job(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            tx(() -> {
                bean(JobRepository.class).findByIdForUpdate(job.getId()).orElseThrow();
                var result = executor.submit(() -> tx(() -> assignment.assignNext()));
                try { assertTrue(result.get(2, TimeUnit.SECONDS).isEmpty()); }
                catch (Exception failure) { throw new IllegalStateException("수신자 없는 배정이 Job Lock을 기다립니다.", failure); }
                return null;
            });
        }
        long workerId = worker(2);
        Instant originalIdle = bean(WorkerRepository.class).findById(workerId).orElseThrow().getIdleSince();
        UUID old = ready(workerId);
        assertTrue(receiver.cancel(workerId, old));
        ready(workerId);
        bean(WorkerService.class).heartbeat(workerId, new HeartbeatRequest(1, null, null, List.of()));
        assertEquals(originalIdle, bean(WorkerRepository.class).findById(workerId).orElseThrow().getIdleSince());
        assertEquals(workerId, next().workerId());
    }

    @Test void tiesUseIdleSinceThenIdAndUnknownCoresComeLast() {
        job(4);
        long a = worker(2), b = worker(2), c = worker(2), unknown = worker(null);
        for (long id : List.of(a, b, c, unknown)) ready(id);
        Instant now = Instant.now();
        for (long id : List.of(b, c)) sql().update("UPDATE worker SET idle_since = ? WHERE id = ?", Timestamp.from(now.minusSeconds(20)), id);
        sql().update("UPDATE worker SET idle_since = ? WHERE id = ?", Timestamp.from(now.minusSeconds(10)), a);
        sql().update("UPDATE worker SET idle_since = ? WHERE id = ?", Timestamp.from(now.minusSeconds(100)), unknown);
        assertEquals(List.of(b, c, a, unknown), List.of(next().workerId(), next().workerId(), next().workerId(), next().workerId()));
    }

    @Test void skipsFutureRetryAndKeepsJobOrderWhenRetryBecomesReady() {
        Job delayed = job(1); Job readyJob = job(1);
        sql().update("UPDATE task SET retry_available_at = CURRENT_TIMESTAMP + INTERVAL '1 minute' WHERE job_id = ?", delayed.getId());
        long a = worker(2), b = worker(2); ready(a); ready(b);
        var first = next();
        assertEquals(readyJob.getId(), bean(TaskRepository.class).findById(first.response().taskId()).orElseThrow().getJobId());
        sql().update("UPDATE task SET retry_available_at = CURRENT_TIMESTAMP WHERE job_id = ?", delayed.getId());
        assertEquals(delayed.getId(), bean(TaskRepository.class).findById(next().response().taskId()).orElseThrow().getJobId());
    }

    @Test void workerStateIsRecheckedAfterCandidateQuery() throws Exception {
        job(1);
        long fast = worker(3), slow = worker(1); ready(fast); ready(slow);
        CountDownLatch selected = new CountDownLatch(1), changed = new CountDownLatch(1);
        WorkerRepository real = bean(WorkerRepository.class);
        WorkerRepository observed = mock(WorkerRepository.class, delegatesTo(real));
        doAnswer(call -> {
            var candidates = real.findReadyWorkers(call.getArgument(0), call.getArgument(1));
            selected.countDown(); assertTrue(changed.await(3, TimeUnit.SECONDS)); return candidates;
        }).when(observed).findReadyWorkers(anyCollection(), any());
        assignment = assignment(observed, bean(JobService.class));
        try (var executor = Executors.newSingleThreadExecutor()) {
            var result = executor.submit(() -> tx(() -> assignment.assignNext()).orElseThrow());
            try {
                assertTrue(selected.await(3, TimeUnit.SECONDS));
                bean(WorkerService.class).heartbeat(fast, new HeartbeatRequest(0, null, null, List.of()));
            } finally { changed.countDown(); }
            assertEquals(slow, result.get(5, TimeUnit.SECONDS).workerId());
        }
    }

    @Test void jobLockPrecedesWorkerSelectionAndCancelledRequestIsNotAssigned() throws Exception {
        Job job = job(1);
        long a = worker(3), b = worker(2); UUID old = ready(a);
        try (var executor = Executors.newSingleThreadExecutor()) {
            AtomicReference<Future<Optional<AssignedDelivery>>> future = new AtomicReference<>();
            tx(() -> {
                bean(JobRepository.class).findByIdForUpdate(job.getId()).orElseThrow();
                CountDownLatch started = new CountDownLatch(1);
                future.set(executor.submit(() -> { started.countDown(); return tx(() -> assignment.assignNext()); }));
                try {
                    assertTrue(started.await(3, TimeUnit.SECONDS));
                    assertThrows(TimeoutException.class, () -> future.get().get(150, TimeUnit.MILLISECONDS));
                    assertTrue(receiver.cancel(a, old)); ready(b);
                } catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IllegalStateException("테스트 중단", failure); }
                return null;
            });
            assertEquals(b, future.get().get(5, TimeUnit.SECONDS).orElseThrow().workerId());
        }
    }

    @Test void changedIdlePeriodCannotKeepItsOldTieBreakPriority() throws Exception {
        job(1); long first = worker(2), second = worker(2); ready(first); ready(second);
        sql().update("UPDATE worker SET idle_since = CURRENT_TIMESTAMP - INTERVAL '1 minute' WHERE id = ?", first);
        CountDownLatch selected = new CountDownLatch(1), changed = new CountDownLatch(1);
        WorkerRepository real = bean(WorkerRepository.class);
        WorkerRepository observed = mock(WorkerRepository.class, delegatesTo(real));
        doAnswer(call -> {
            var candidates = real.findReadyWorkers(call.getArgument(0), call.getArgument(1));
            selected.countDown(); assertTrue(changed.await(3, TimeUnit.SECONDS)); return candidates;
        }).when(observed).findReadyWorkers(anyCollection(), any());
        assignment = assignment(observed, bean(JobService.class));
        try (var executor = Executors.newSingleThreadExecutor()) {
            var result = executor.submit(() -> tx(() -> assignment.assignNext()).orElseThrow());
            try {
                assertTrue(selected.await(3, TimeUnit.SECONDS));
                bean(WorkerService.class).heartbeat(first, new HeartbeatRequest(0, null, null, List.of()));
                bean(WorkerService.class).heartbeat(first, new HeartbeatRequest(1, null, null, List.of()));
            } finally { changed.countDown(); }
            assertEquals(second, result.get(5, TimeUnit.SECONDS).workerId());
        }
    }

    @Test void requestLossBeforeFinalCheckRollsBackAttemptTaskAndSlot() {
        Job job = job(1); long worker = worker(3); UUID id = ready(worker);
        JobService real = bean(JobService.class);
        JobService observed = mock(JobService.class, delegatesTo(real));
        doAnswer(call -> { real.aggregateJobStatus(call.getArgument(0)); receiver.cancel(worker, id); return null; })
                .when(observed).aggregateJobStatus(job.getId());
        assignment = assignment(bean(WorkerRepository.class), observed);
        assertThrows(BusinessException.class, () -> tx(() -> assignment.assignNext()));
        assertEquals(0, bean(TaskAttemptRepository.class).count());
        assertEquals(1, bean(WorkerRepository.class).findById(worker).orElseThrow().getAvailableSlots());
        assertEquals(JobStatus.PENDING, bean(JobRepository.class).findById(job.getId()).orElseThrow().getStatus());
        assertEquals(TaskStatus.PENDING, bean(TaskRepository.class).findFirstByJobIdAndStatusOrderByFrameNumberAsc(job.getId(), TaskStatus.PENDING).orElseThrow().getStatus());
    }

    @Test void timeoutWhileWaitingForWorkerLockDoesNotCommitAssignment() throws Exception {
        job(1); long workerId = worker(3);
        var waiting = receiver.receive(workerId, UUID.randomUUID());
        CountDownLatch selected = new CountDownLatch(1);
        WorkerRepository real = bean(WorkerRepository.class);
        WorkerRepository observed = mock(WorkerRepository.class, delegatesTo(real));
        doAnswer(call -> {
            var result = real.findReadyWorkers(call.getArgument(0), call.getArgument(1));
            selected.countDown(); return result;
        }).when(observed).findReadyWorkers(anyCollection(), any());
        assignment = assignment(observed, bean(JobService.class));
        try (var executor = Executors.newSingleThreadExecutor()) {
            AtomicReference<Future<Optional<AssignedDelivery>>> future = new AtomicReference<>();
            tx(() -> {
                real.findByIdForUpdate(workerId).orElseThrow();
                future.set(executor.submit(() -> tx(() -> assignment.assignNext())));
                try {
                    assertTrue(selected.await(3, TimeUnit.SECONDS));
                    assertThrows(TimeoutException.class, () -> future.get().get(100, TimeUnit.MILLISECONDS));
                    ((Runnable) ReflectionTestUtils.getField(waiting, "timeoutCallback")).run();
                } catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IllegalStateException("테스트 중단", failure); }
                return null;
            });
            assertTrue(future.get().get(5, TimeUnit.SECONDS).isEmpty());
        }
        assertEquals(0, bean(TaskAttemptRepository.class).count());
        assertEquals(1, bean(WorkerRepository.class).findById(workerId).orElseThrow().getAvailableSlots());
    }

    @Test void connectionLossAfterCommitKeepsExistingLeaseWithoutAnotherAssignment() {
        job(1); long worker = worker(3); UUID id = ready(worker);
        AssignedDelivery committed = tx(() -> assignment.assignNext()).orElseThrow();
        assertTrue(receiver.cancel(worker, id));
        assertFalse(receiver.deliver(worker, id, committed.response()));
        assertEquals(1, bean(TaskAttemptRepository.class).count());
        assertEquals(0, bean(WorkerRepository.class).findById(worker).orElseThrow().getAvailableSlots());
        assertTrue(tx(() -> assignment.assignNext()).isEmpty());
    }

    @Test void concurrentDatabaseAssignmentsCannotReuseTheSameTaskOrWorker() throws Exception {
        job(2); long fast = worker(3), slow = worker(1); ready(fast); ready(slow);
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Callable<AssignedDelivery> work = () -> { start.await(); return tx(() -> assignment.assignNext()).orElseThrow(); };
            var a = executor.submit(work); var b = executor.submit(work);
            start.countDown();
            var first = a.get(5, TimeUnit.SECONDS); var second = b.get(5, TimeUnit.SECONDS);
            assertNotEquals(first.workerId(), second.workerId());
            assertNotEquals(first.response().taskId(), second.response().taskId());
            assertEquals(Set.of(1, 2), Set.of(first.response().frameNumber(), second.response().frameNumber()));
        }
        assertEquals(2, bean(TaskAttemptRepository.class).count());
    }

    @Test void actualCentralContextRejectsPullAndSchedulesOnlyAfterCommit() throws Exception {
        try (var central = open("CENTRAL_LONG_POLL", "5m")) {
            long worker = central.getBean(WorkerService.class).register(new RegisterWorkerRequest("auto", 3, null));
            central.getBean(WorkerService.class).heartbeat(worker, new HeartbeatRequest(1, null, null, List.of()));
            var waiting = central.getBean(TaskReceiveService.class).receive(worker, UUID.randomUUID());
            awaitSchedulerIdle(central);
            var analyzer = mock(BlenderMetadataAnalyzer.class);
            when(analyzer.analyze(anyLong(), eq("scene.blend"))).thenReturn(new SceneMetadataResponse(List.of(new SceneMetadataResponse.Scene("Scene", 1, 1)), List.of()));
            JobService creation = new JobService(bean(JobRepository.class), bean(TaskRepository.class), analyzer,
                    bean(PlatformTransactionManager.class), bean(ProjectRepository.class), central);
            Project project = bean(ProjectRepository.class).saveAndFlush(new Project("auto", "auto.zip", Instant.now()));
            TransactionTemplate transaction = new TransactionTemplate(bean(PlatformTransactionManager.class));
            transaction.execute(status -> {
                try { creation.createJob(new CreateJobRequest(project.getId(), "scene.blend", "Scene", 1, 1)); }
                catch (Exception failure) { throw new IllegalStateException("테스트 생성 실패", failure); }
                assertFalse(waiting.hasResult()); status.setRollbackOnly(); return null;
            });
            assertEquals(0, bean(TaskRepository.class).count());
            assertFalse(waiting.hasResult());
            creation.createJob(new CreateJobRequest(project.getId(), "scene.blend", "Scene", 1, 1));
            awaitResult(waiting);
            assertEquals(1, bean(TaskAttemptRepository.class).count());
            var failure = assertThrows(BusinessException.class, () -> central.getBean(TaskAssignmentService.class).claim(worker));
            assertEquals("TASK_ASSIGNMENT_MODE_MISMATCH", failure.getErrorCode().getCode());
        }
    }

    @Test void oneSecondDatabaseScanFindsWorkWithoutAnEvent() throws Exception {
        try (var central = open("CENTRAL_LONG_POLL", "1s")) {
            assertEquals(Duration.ofSeconds(1), central.getBean(SchedulingProperties.class).scanInterval());
            long worker = central.getBean(WorkerService.class).register(new RegisterWorkerRequest("scan", 2, null));
            central.getBean(WorkerService.class).heartbeat(worker, new HeartbeatRequest(1, null, null, List.of()));
            var waiting = central.getBean(TaskReceiveService.class).receive(worker, UUID.randomUUID());
            awaitSchedulerIdle(central);
            job(1); // 별도 PULL 컨텍스트의 직접 DB 저장이므로 중앙 이벤트를 보내지 않는다.
            awaitResult(waiting);
            assertEquals(1, bean(TaskAttemptRepository.class).count());
        }
    }

    private void awaitResult(DeferredResult<?> waiting) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!waiting.hasResult()) {
            if (System.nanoTime() >= deadline) fail("중앙 배정 응답 대기 실패");
            Thread.sleep(10);
        }
    }

    private void awaitSchedulerIdle(ConfigurableApplicationContext central) throws Exception {
        AtomicBoolean scheduled = (AtomicBoolean) ReflectionTestUtils.getField(central.getBean(CentralTaskScheduler.class), "scheduled");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (scheduled.get()) {
            if (System.nanoTime() >= deadline) fail("중앙 초기 검사 종료 대기 실패");
            Thread.sleep(5);
        }
    }
}
