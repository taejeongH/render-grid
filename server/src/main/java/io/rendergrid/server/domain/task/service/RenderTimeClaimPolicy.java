package io.rendergrid.server.domain.task.service;

import io.rendergrid.server.common.config.WorkerProperties;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository;
import io.rendergrid.server.domain.task.repository.TaskAttemptRepository.ActiveSlot;
import io.rendergrid.server.domain.task.repository.TaskRepository;
import io.rendergrid.server.domain.task.repository.TaskRepository.ReadyJob;
import io.rendergrid.server.domain.worker.repository.WorkerRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/** 실제 완료 기록을 사용하는 실험용 Job 선택 정책이다. 배정과 소유권 변경은 호출자가 수행한다. */
@Component
public class RenderTimeClaimPolicy {
    private record WorkerClassSample(long jobId, int cpuCores) {}
    private record Candidate(long jobId, double ownMillis, double alternativeMillis) {
        double advantageMillis() { return alternativeMillis - ownMillis; }
    }

    private final TaskRepository taskRepository;
    private final TaskAttemptRepository taskAttemptRepository;
    private final WorkerRepository workerRepository;
    private final WorkerProperties workerProperties;

    public RenderTimeClaimPolicy(TaskRepository taskRepository, TaskAttemptRepository taskAttemptRepository,
                                 WorkerRepository workerRepository, WorkerProperties workerProperties) {
        this.taskRepository = taskRepository;
        this.taskAttemptRepository = taskAttemptRepository;
        this.workerRepository = workerRepository;
        this.workerProperties = workerProperties;
    }

    public Long selectJob(long workerId, Instant now) {
        var readyJobs = taskRepository.findReadyJobs(now);
        if (readyJobs.isEmpty()) return null;
        long fallbackJobId = readyJobs.getFirst().getJobId();

        Map<Long, Integer> workerCores = new HashMap<>();
        for (var worker : workerRepository.findLiveWorkers(now.minus(workerProperties.offlineThreshold()))) {
            workerCores.put(worker.getWorkerId(), worker.getCpuCores());
        }
        Integer ownCores = workerCores.get(workerId);
        if (ownCores == null || ownCores <= 0) return fallbackJobId;

        var activeSlots = taskAttemptRepository.findActiveSlots(now);
        Set<Long> jobIds = new HashSet<>();
        readyJobs.forEach(job -> jobIds.add(job.getJobId()));
        activeSlots.forEach(slot -> jobIds.add(slot.getJobId()));
        Map<WorkerClassSample, Double> estimates = new HashMap<>();
        for (var slotTime : taskAttemptRepository.findSuccessfulSlotTimes(jobIds)) {
            estimates.put(new WorkerClassSample(slotTime.getJobId(), slotTime.getCpuCores()), slotTime.getMeanMillis());
        }

        // 같은 Job과 코어 수에서 관측이 진행 중이면 아직 관측을 시작하지 않은 Job을 먼저 살핀다.
        for (ReadyJob job : readyJobs) {
            long jobId = job.getJobId();
            if (!estimates.containsKey(new WorkerClassSample(jobId, ownCores))
                    && activeSlots.stream().noneMatch(slot -> slot.getJobId() == jobId
                        && ownCores.equals(workerCores.get(slot.getWorkerId())))) {
                return jobId;
            }
        }

        boolean uniform = workerCores.values().stream().allMatch(ownCores::equals);
        var candidates = new ArrayList<Candidate>();
        for (ReadyJob job : readyJobs) {
            Double ownMillis = estimates.get(new WorkerClassSample(job.getJobId(), ownCores));
            if (ownMillis == null) return fallbackJobId;
            double alternativeMillis = Double.POSITIVE_INFINITY;
            if (!uniform) {
                for (ActiveSlot slot : activeSlots) {
                    alternativeMillis = Math.min(alternativeMillis,
                            alternativeFinish(job.getJobId(), slot, workerId, workerCores, estimates, now));
                }
            }
            candidates.add(new Candidate(job.getJobId(), ownMillis, alternativeMillis));
        }

        if (uniform) {
            return candidates.stream().max(Comparator.comparingDouble(Candidate::ownMillis)
                    .thenComparing(Comparator.comparingLong(Candidate::jobId).reversed())).orElseThrow().jobId();
        }
        // 마지막 준비 프레임만 보류한다. 예상 반환 시각을 이미 넘긴 슬롯은 비교에서 제외한다.
        if (readyJobs.size() == 1 && readyJobs.getFirst().getFrameCount() == 1
                && candidates.getFirst().advantageMillis() < 0) {
            return null;
        }
        if (candidates.stream().anyMatch(candidate -> !Double.isFinite(candidate.alternativeMillis()))) {
            return fallbackJobId;
        }
        return candidates.stream().max(Comparator.comparingDouble(Candidate::advantageMillis)
                .thenComparingDouble(Candidate::ownMillis)
                .thenComparing(Comparator.comparingLong(Candidate::jobId).reversed())).orElseThrow().jobId();
    }

    private double alternativeFinish(long jobId, ActiveSlot slot, long workerId, Map<Long, Integer> workerCores,
                                     Map<WorkerClassSample, Double> estimates, Instant now) {
        Integer cores = workerCores.get(slot.getWorkerId());
        if (slot.getWorkerId() == workerId || cores == null) return Double.POSITIVE_INFINITY;
        Double activeMillis = estimates.get(new WorkerClassSample(slot.getJobId(), cores));
        Double nextMillis = estimates.get(new WorkerClassSample(jobId, cores));
        if (activeMillis == null || nextMillis == null) return Double.POSITIVE_INFINITY;
        double remainingMillis = activeMillis - Duration.between(slot.getAssignedAt(), now).toMillis();
        return remainingMillis > 0 ? remainingMillis + nextMillis : Double.POSITIVE_INFINITY;
    }
}
