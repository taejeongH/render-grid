package io.rendergrid.server.domain.job.entity;

import jakarta.persistence.*;
import java.time.Instant;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Entity
@Table(name = "job")
public class Job {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(name = "blend_file_path", nullable = false)
    private String blendFilePath;

    @Column(name = "scene_name", nullable = false)
    private String sceneName;

    @Column(name = "output_prefix", length = 64)
    private String outputPrefix;

    @Column(name = "start_frame", nullable = false)
    private int startFrame;

    @Column(name = "end_frame", nullable = false)
    private int endFrame;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private JobStatus status;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "started_at", nullable = true)
    private Instant startedAt;

    @Column(name = "finished_at", nullable = true)
    private Instant finishedAt;

    public Job(
            Long projectId,
            String blendFilePath,
            String sceneName,
            int startFrame,
            int endFrame,
            JobStatus status,
            Instant createdAt,
            Instant startedAt,
            Instant finishedAt) {
        this(projectId, blendFilePath, sceneName, startFrame, endFrame, status, createdAt, startedAt, finishedAt, null);
    }

    /** 다운로드 표시 이름만 보관하며 Worker의 렌더 입력이나 저장 키에는 사용하지 않는다. */
    public Job(Long projectId, String blendFilePath, String sceneName, int startFrame, int endFrame,
               JobStatus status, Instant createdAt, Instant startedAt, Instant finishedAt, String outputPrefix) {
        this.outputPrefix = outputPrefix == null || outputPrefix.isEmpty() ? null : outputPrefix;
        this.projectId = projectId;
        this.blendFilePath = blendFilePath;
        this.sceneName = sceneName;
        this.startFrame = startFrame;
        this.endFrame = endFrame;
        this.status = status;
        this.createdAt = createdAt;
        this.startedAt = startedAt;
        this.finishedAt = finishedAt;
    }

    /** 새로운 취소를 시작할 수 있는 상태인지 판단하며 기존 상태는 변경하지 않는다. */
    public boolean canBeginCancellation() {
        return status == JobStatus.PENDING || status == JobStatus.RUNNING;
    }

    /**
     * 대기·실행 Job을 취소 진행 상태로 바꿔 이후 할당을 차단한다.
     * Task 취소와 중단 확인 대기는 호출 서비스가 처리한다.
     */
    public void requestCancellation() {
        if (!canBeginCancellation()) {
            throw new IllegalStateException("대기 또는 실행 중인 Job만 취소를 시작할 수 있습니다.");
        }
        status = JobStatus.CANCELLING;
    }

    /**
     * Task 집계가 계산한 다음 상태를 허용된 Job 전이표에 맞춰 반영한다.
     * 최초 시작 시각은 보존하고 수동 재실행 시 종료 시각만 해제한다.
     */
    public void aggregateStatus(TaskCounts taskCounts, Instant changedAt) {
        JobStatus nextStatus = taskCounts.aggregate(status);
        if (nextStatus == status) return;
        boolean allowed = switch (status) {
            case PENDING -> nextStatus == JobStatus.RUNNING;
            case RUNNING -> nextStatus == JobStatus.COMPLETED || nextStatus == JobStatus.PARTIALLY_COMPLETED || nextStatus == JobStatus.FAILED;
            case PARTIALLY_COMPLETED, FAILED -> nextStatus == JobStatus.RUNNING;
            case CANCELLING -> nextStatus == JobStatus.CANCELLED;
            case COMPLETED, CANCELLED -> false;
        };
        if (!allowed) throw new IllegalStateException("정의되지 않은 Job 상태 전이입니다.");
        if (nextStatus == JobStatus.RUNNING && startedAt == null) startedAt = changedAt;
        finishedAt = switch (nextStatus) {
            case COMPLETED, PARTIALLY_COMPLETED, FAILED, CANCELLED -> changedAt;
            default -> null;
        };
        status = nextStatus;
    }

    /** 같은 실행 회차의 후보 채택에 한해 다시 집계하며 일반 상태 전이의 허용 범위는 유지한다. */
    public void prepareResultAdoption(Instant now) {
        if (status == JobStatus.CANCELLING || status == JobStatus.CANCELLED || status == JobStatus.COMPLETED) {
            throw new IllegalStateException("결과 후보를 채택할 수 없는 Job 상태입니다.");
        }
        status = JobStatus.RUNNING;
        if (startedAt == null) startedAt = now;
        finishedAt = null;
    }
}
