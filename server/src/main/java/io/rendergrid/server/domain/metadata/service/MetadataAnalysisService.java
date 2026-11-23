package io.rendergrid.server.domain.metadata.service;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import io.rendergrid.server.domain.metadata.dto.MetadataAnalysisResponse;
import io.rendergrid.server.domain.metadata.dto.SceneMetadataResponse;
import io.rendergrid.server.domain.metadata.exception.MetadataErrorCode;
import io.rendergrid.server.domain.metadata.repository.MetadataAnalysisRepository;
import io.rendergrid.server.domain.metadata.repository.MetadataAnalysisRepository.Analysis;
import io.rendergrid.server.domain.project.exception.ProjectErrorCode;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.project.service.ProjectAnalysisUseService;
import io.rendergrid.server.domain.project.service.ProjectService;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.NoSuchFileException;
import java.time.Clock;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** 분석 요청과 저장 결과를 관리한다. 외부 프로세스 실행 동안에는 DB 트랜잭션을 유지하지 않는다. */
@Service
public class MetadataAnalysisService {
    private static final Logger log = LoggerFactory.getLogger(MetadataAnalysisService.class);
    private final ProjectRepository projectRepository;
    private final ProjectService projectService;
    private final ProjectAnalysisUseService projectAnalysisUseService;
    private final MetadataAnalysisRepository metadataAnalysisRepository;
    private final BlenderMetadataAnalyzer blenderMetadataAnalyzer;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final JsonMapper jsonMapper = JsonMapper.builder().build();
    private final Set<Long> executing = ConcurrentHashMap.newKeySet();

    public MetadataAnalysisService(ProjectRepository projectRepository, ProjectService projectService,
            ProjectAnalysisUseService projectAnalysisUseService, MetadataAnalysisRepository metadataAnalysisRepository,
            BlenderMetadataAnalyzer blenderMetadataAnalyzer, PlatformTransactionManager transactionManager, Clock clock) {
        this.projectRepository = projectRepository;
        this.projectService = projectService;
        this.projectAnalysisUseService = projectAnalysisUseService;
        this.metadataAnalysisRepository = metadataAnalysisRepository;
        this.blenderMetadataAnalyzer = blenderMetadataAnalyzer;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    /** 같은 파일의 대기·실행 요청은 합치고, 명시적 재분석만 종료된 요청을 다시 접수한다. */
    public MetadataAnalysisResponse request(long projectId, String blendFile, boolean refresh) throws IOException {
        return inProject(projectId, () -> {
            projectService.getProjectBlendFile(projectId, blendFile);
            Analysis analysis = metadataAnalysisRepository.find(projectId, blendFile);
            if (analysis == null || refresh && !Set.of("PENDING", "ANALYZING").contains(analysis.status())) {
                metadataAnalysisRepository.enqueue(projectId, blendFile, clock.instant());
            }
            return response(metadataAnalysisRepository.find(projectId, blendFile));
        });
    }

    /** 상태 조회는 분석을 시작하지 않는다. 입력 파일 소속 검증은 캐시 조회에서도 동일하게 유지한다. */
    public MetadataAnalysisResponse status(long projectId, String blendFile) throws IOException {
        return inProject(projectId, () -> {
            projectService.getProjectBlendFile(projectId, blendFile);
            Analysis analysis = metadataAnalysisRepository.find(projectId, blendFile);
            if (analysis == null) throw new BusinessException(MetadataErrorCode.METADATA_NOT_READY);
            return response(analysis);
        });
    }

    /** Job 생성은 마지막 성공 결과만 사용한다. 재분석 실패가 기존 결과를 무효화하지 않는다. */
    public SceneMetadataResponse getScenes(long projectId, String blendFile) throws IOException {
        var result = status(projectId, blendFile).result();
        if (result == null) throw new BusinessException(MetadataErrorCode.METADATA_NOT_READY);
        return result;
    }

    /** Project → 분석 행 순서를 유지해 삭제 및 중복 접수와 경합한다. */
    private <T> T inProject(long projectId, IoAction<T> action) throws IOException {
        if (projectId < 1) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        try {
            return transactionTemplate.execute(status -> {
                projectRepository.findByIdForUpdate(projectId)
                        .orElseThrow(() -> new BusinessException(ProjectErrorCode.PROJECT_NOT_FOUND)).requireActive();
                try { return action.run(); }
                catch (IOException failure) { throw new UncheckedIOException(failure); }
            });
        } catch (UncheckedIOException failure) { throw failure.getCause(); }
    }

    @FunctionalInterface private interface IoAction<T> { T run() throws IOException; }

    private MetadataAnalysisResponse response(Analysis analysis) {
        MetadataErrorCode code = analysis.errorCode() == null ? null : MetadataErrorCode.valueOf(analysis.errorCode());
        return new MetadataAnalysisResponse(analysis.id(), analysis.status(), analysis.attempts(), analysis.errorCode(),
                code == null ? null : code.getMessage(), analysis.useId() != null && !executing.contains(analysis.id()),
                analysis.resultJson() == null ? null : jsonMapper.readValue(analysis.resultJson(), SceneMetadataResponse.class),
                analysis.resultVersion(), analysis.requestedAt(), analysis.completedAt());
    }

    /** DB 접수 건을 점유한 실행만 Blender를 시작하고 결과 반영 전에 프로세스 종료를 확인한다. */
    public void execute(long id) {
        if (!executing.add(id)) return;
        ProjectAnalysisUseService.Session use = null;
        try {
            Analysis candidate = metadataAnalysisRepository.find(id);
            if (candidate == null) return;
            // 사용 기록을 먼저 커밋하고 아직 프로세스를 시작하지 않는다. 이 사이의 종료는 PREPARING으로 복구한다.
            use = projectAnalysisUseService.open(candidate.projectId());
            UUID useId = use.id();
            Analysis claimed = inProject(candidate.projectId(), () -> {
                Analysis current = metadataAnalysisRepository.lock(id);
                if (current == null || !"PENDING".equals(current.status()) || current.nextAttemptAt().isAfter(clock.instant())) return null;
                metadataAnalysisRepository.start(id, useId);
                return metadataAnalysisRepository.find(id);
            });
            if (claimed == null) return;
            SceneMetadataResponse result;
            try {
                result = blenderMetadataAnalyzer.analyze(projectService.getProjectBlendFile(claimed.projectId(), claimed.blendFile()), use);
            } catch (Exception failure) {
                // 종료를 확인하지 못한 사용 기록은 유지하고 자동 재실행하지 않는다.
                try { use.close(); }
                catch (Exception cleanupFailure) { failure.addSuppressed(cleanupFailure); throw failure; }
                if (!projectAnalysisUseService.exists(useId)) finishFailure(claimed, failure);
                throw failure;
            }
            use.close();
            inProject(claimed.projectId(), () -> {
                metadataAnalysisRepository.complete(id, useId, jsonMapper.writeValueAsString(result),
                        result.blenderVersion() + ":" + result.analyzerVersion(), clock.instant());
                return null;
            });
        } catch (BusinessException failure) {
            if (failure.getErrorCode() != ProjectErrorCode.PROJECT_DELETING && failure.getErrorCode() != ProjectErrorCode.PROJECT_NOT_FOUND)
                log.warn("메타데이터 분석 실패. analysisId={}", id, failure);
        } catch (Exception failure) { log.error("메타데이터 실행·저장 실패. analysisId={}", id, failure); }
        finally {
            if (use != null) {
                try { use.close(); }
                catch (Exception failure) { log.error("분석 파일 사용 해제 실패. analysisId={}", id, failure); }
            }
            executing.remove(id);
            // 취소 인터럽트가 풀의 다음 작업으로 전달되지 않도록 정리한다.
            Thread.interrupted();
        }
    }

    /** 일시적 인프라 오류만 최초 실행 후 두 번 추가 시도한다. 파일·권한·분석 제한시간 오류는 반복하지 않는다. */
    private void finishFailure(Analysis analysis, Exception failure) throws IOException {
        String code = failure instanceof BusinessException business && business.getErrorCode() instanceof MetadataErrorCode
                ? business.getErrorCode().getCode() : MetadataErrorCode.METADATA_ANALYSIS_FAILED.name();
        boolean retryable = !(failure instanceof BusinessException || failure instanceof FileNotFoundException
                || failure instanceof NoSuchFileException || failure instanceof AccessDeniedException || failure instanceof SecurityException);
        inProject(analysis.projectId(), () -> {
            metadataAnalysisRepository.fail(analysis.id(), analysis.useId(), code, retryable && analysis.attempts() < 3, retryAt(analysis.attempts()));
            return null;
        });
    }

    private Instant retryAt(int attempts) {
        long upperMillis = Math.min(30_000L, 1000L << Math.min(5, Math.max(0, attempts - 1)));
        return clock.instant().plusMillis(ThreadLocalRandom.current().nextLong(upperMillis + 1));
    }

    /** 이전 실행이 확실히 종료된 경우에만 제한된 재시도로 복구한다. 불명확한 기록은 보존한다. */
    public void recover(long id) throws IOException {
        if (executing.contains(id)) return;
        Analysis analysis = metadataAnalysisRepository.find(id);
        if (analysis == null || !"ANALYZING".equals(analysis.status()) || analysis.useId() == null) return;
        projectAnalysisUseService.cancelUse(analysis.useId());
        if (projectAnalysisUseService.exists(analysis.useId())) return;
        inProject(analysis.projectId(), () -> {
            metadataAnalysisRepository.fail(id, analysis.useId(), MetadataErrorCode.METADATA_ANALYSIS_FAILED.name(), analysis.attempts() < 3, retryAt(analysis.attempts()));
            return null;
        });
    }
}
