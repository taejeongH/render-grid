package io.rendergrid.server.domain.project.service;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.project.exception.ProjectErrorCode;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import java.io.IOException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 분석 결과가 아니라 원본 파일의 사용 여부만 기록한다. 분석 요청·결과는 MetadataAnalysisService에서 관리한다. */
@Service
public class ProjectAnalysisUseService {
    private static final Logger log = LoggerFactory.getLogger(ProjectAnalysisUseService.class);
    private final ProjectRepository projectRepository;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final ConcurrentHashMap<UUID, Session> sessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, List<ProcessHandle>> orphanStops = new ConcurrentHashMap<>();
    private UUID unlinkedRecoveryCursor;

    public ProjectAnalysisUseService(ProjectRepository projectRepository, JdbcTemplate jdbcTemplate,
                                     PlatformTransactionManager transactionManager) {
        this.projectRepository = projectRepository;
        this.jdbcTemplate = jdbcTemplate;
        transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /** Project Lock 아래 사용 기록을 남겨 삭제 요청과 새 분석의 진입을 직렬화한다. */
    public Session open(long projectId) {
        UUID id = UUID.randomUUID();
        transactionTemplate.executeWithoutResult(status -> {
            projectRepository.findByIdForUpdate(projectId).orElseThrow(() -> new BusinessException(ProjectErrorCode.PROJECT_NOT_FOUND)).requireActive();
            jdbcTemplate.update("""
                    INSERT INTO project_analysis_use(id, project_id, owner_pid, owner_started_at, phase)
                    VALUES (?, ?, ?, ?, 'PREPARING')
                    """, id, projectId, ProcessHandle.current().pid(), Timestamp.from(startedAt(ProcessHandle.current())));
        });
        Session session = new Session(id, projectId, Thread.currentThread());
        sessions.put(id, session);
        return session;
    }

    public long count(long projectId) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM project_analysis_use WHERE project_id = ?", Long.class, projectId);
    }

    /** 현재 분석을 중단하고, 재시작 전 실행은 PID와 시작 시각으로 소유권을 확인할 수 있을 때만 정리한다. */
    public void cancel(long projectId) throws IOException {
        for (UUID id : jdbcTemplate.queryForList("SELECT id FROM project_analysis_use WHERE project_id = ? ORDER BY id", UUID.class, projectId)) cancelUse(id);
    }

    /** 재시작 복구는 해당 분석의 사용 기록만 중단한다. 같은 Project의 다른 분석은 건드리지 않는다. */
    public void cancelUse(UUID id) throws IOException {
        for (var use : jdbcTemplate.queryForList("SELECT * FROM project_analysis_use WHERE id = ?", id)) {
            Session local = sessions.get(id);
            if (local != null) {
                local.cancel();
                if (local.canRelease()) local.close();
                continue;
            }
            List<ProcessHandle> stopping = orphanStops.get(id);
            if (stopping != null) {
                if (stopping.stream().noneMatch(ProcessHandle::isAlive)) {
                    remove(id); orphanStops.remove(id);
                }
                continue;
            }
            if (matches(((Number) use.get("owner_pid")).longValue(), ((Timestamp) use.get("owner_started_at")).toInstant())) continue;
            if ("PREPARING".equals(use.get("phase"))) { remove(id); continue; }
            if (use.get("process_pid") != null) {
                long pid = ((Number) use.get("process_pid")).longValue();
                if (matches(pid, ((Timestamp) use.get("process_started_at")).toInstant())) {
                    ProcessHandle process = ProcessHandle.of(pid).orElseThrow();
                    var handles = new ArrayList<>(process.descendants().toList());
                    handles.add(process);
                    orphanStops.put(id, handles);
                    handles.forEach(ProcessHandle::destroyForcibly);
                }
            }
            // PID 저장 전 중단이나 부모만 사라진 기록에서는 자식 종료를 추정해 원본을 삭제하지 않는다.
        }
    }

    public boolean exists(UUID id) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM project_analysis_use WHERE id = ?", Long.class, id) > 0;
    }

    /** 종료 확인 정책을 유지하며 최대 64건씩 순환한다. 개별 실패도 다음 기록의 검사 기회를 막지 않는다. */
    public synchronized void recoverUnlinked() throws IOException {
        var uses = jdbcTemplate.queryForList("""
                SELECT u.* FROM project_analysis_use u
                LEFT JOIN metadata_analysis a ON a.use_id = u.id
                WHERE a.id IS NULL AND (?::uuid IS NULL OR u.id > ?::uuid)
                ORDER BY u.id LIMIT 64
                """, unlinkedRecoveryCursor, unlinkedRecoveryCursor);
        for (var use : uses) {
            UUID id = (UUID) use.get("id");
            try {
                if (!matches(((Number) use.get("owner_pid")).longValue(), ((Timestamp) use.get("owner_started_at")).toInstant()))
                    cancelUse(id);
            } catch (Exception failure) {
                log.error("원본 사용 기록 복구 실패. useId={}, projectId={}", id, use.get("project_id"), failure);
            }
        }
        // 삭제 성공 여부가 아니라 검사한 마지막 UUID로 이동하고 끝에 도달하면 처음부터 재검사한다.
        unlinkedRecoveryCursor = uses.size() < 64 ? null : (UUID) uses.getLast().get("id");
    }

    private void remove(UUID id) { jdbcTemplate.update("DELETE FROM project_analysis_use WHERE id = ?", id); }

    private static Instant startedAt(ProcessHandle handle) {
        return handle.info().startInstant().orElseThrow(() -> new IllegalStateException("프로세스 시작 시각을 확인할 수 없습니다."))
                .truncatedTo(ChronoUnit.MICROS);
    }

    private static boolean matches(long pid, Instant start) {
        return ProcessHandle.of(pid).filter(ProcessHandle::isAlive)
                .flatMap(handle -> handle.info().startInstant()).map(at -> at.truncatedTo(ChronoUnit.MICROS).equals(start)).orElse(false);
    }

    public class Session implements AutoCloseable {
        private final UUID id;
        private final Thread thread;
        private Process process;
        private final List<ProcessHandle> observedProcesses = new ArrayList<>();
        private boolean cancelled;
        private volatile boolean finished;
        private boolean closing;

        private Session(UUID id, long projectId, Thread thread) { this.id = id; this.thread = thread; }

        public UUID id() { return id; }

        /** 취소 확인과 프로세스 생성을 같은 경계에서 처리하고 PID 기록 전 기동 의도를 DB에 남긴다. */
        public synchronized Process launch(ProcessBuilder builder) throws IOException {
            if (cancelled) throw new BusinessException(ProjectErrorCode.PROJECT_DELETING);
            if (thread.isInterrupted()) throw new IOException("분석 기동이 중단되었습니다.");
            jdbcTemplate.update("UPDATE project_analysis_use SET phase = 'LAUNCHING' WHERE id = ?", id);
            process = builder.start();
            jdbcTemplate.update("UPDATE project_analysis_use SET phase = 'RUNNING', process_pid = ?, process_started_at = ? WHERE id = ?",
                    process.pid(), Timestamp.from(startedAt(process.toHandle())), id);
            return process;
        }

        public synchronized boolean isCancelled() { return cancelled; }

        private synchronized void cancel() {
            if (finished) return;
            cancelled = true;
            if (process != null) {
                observedProcesses.addAll(process.descendants().toList());
                observedProcesses.add(process.toHandle());
                observedProcesses.forEach(ProcessHandle::destroyForcibly);
            }
            if (!closing) thread.interrupt();
        }

        private synchronized boolean canRelease() {
            return finished || closing && observedProcesses.stream().noneMatch(ProcessHandle::isAlive);
        }

        /** 분석의 finally가 프로세스 정리를 마친 뒤에만 원본 파일 사용을 해제한다. */
        @Override public synchronized void close() throws IOException {
            closing = true;
            boolean interrupted = Thread.interrupted();
            try {
                if (process != null) {
                    observedProcesses.addAll(process.descendants().toList());
                    observedProcesses.add(process.toHandle());
                }
                for (ProcessHandle handle : observedProcesses) {
                    if (handle.isAlive()) handle.destroyForcibly();
                    boolean stopped = false;
                    while (!stopped) {
                        try { handle.onExit().get(); stopped = true; }
                        catch (InterruptedException failure) { interrupted = true; }
                        catch (ExecutionException failure) { throw new IOException("분석 프로세스 종료 확인에 실패했습니다.", failure); }
                    }
                }
                finished = true;
                remove(id);
                sessions.remove(id, this);
            } finally { if (interrupted) Thread.currentThread().interrupt(); }
        }
    }
}
