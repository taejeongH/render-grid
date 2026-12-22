package io.rendergrid.server.domain.output.service;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.exception.JobErrorCode;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.output.dto.ConfirmedOutput;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import io.rendergrid.server.domain.output.repository.RenderOutputRepository;
import io.rendergrid.server.domain.output.model.ResultStorageBackend;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class OutputPreviewCacheService {
    private final S3PreviewService s3PreviewService;
    private final OutputPreviewService outputPreviewService;
    private final OutputStorage outputStorage;
    private final JobRepository jobRepository;
    private final RenderOutputRepository renderOutputRepository;
    private final TransactionTemplate transactionTemplate;
    private final ConcurrentHashMap<Long, GenerationLock> generationLocks = new ConcurrentHashMap<>();

    public OutputPreviewCacheService(OutputPreviewService outputPreviewService, OutputStorage outputStorage,
                                     JobRepository jobRepository,
                                     RenderOutputRepository renderOutputRepository,
                                     PlatformTransactionManager transactionManager, S3PreviewService s3PreviewService) {
        this.s3PreviewService = s3PreviewService;
        this.outputPreviewService = outputPreviewService;
        this.outputStorage = outputStorage;
        this.jobRepository = jobRepository;
        this.renderOutputRepository = renderOutputRepository;
        transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /**
     * 동일 결과의 미리보기 생성을 프로세스 내에서 직렬화하고 캐시 또는 새 PNG의 열린 스트림을 반환한다.
     * Blender 변환은 DB 잠금 밖에서 수행하고 보관 전후 Job과 확정 결과를 다시 검증한다.
     * 호출자는 반환 스트림을 닫아야 하며 사용자가 없는 생성 잠금은 제거한다.
     */
    @Transactional(propagation = Propagation.NEVER)
    public InputStream open(long jobId, ConfirmedOutput requestedOutput) throws IOException {
        if (requestedOutput.storageBackend() == ResultStorageBackend.S3 && requestedOutput.versionId() == null) {
            throw new BusinessException(OutputErrorCode.OUTPUT_STORAGE_UNAVAILABLE);
        }
        GenerationLock generationLock = generationLocks.compute(requestedOutput.id(), (key, current) -> {
            GenerationLock selected = current == null ? new GenerationLock() : current;
            selected.users++;
            return selected;
        });
        try {
            synchronized (generationLock) {
                if (requestedOutput.storageBackend() == ResultStorageBackend.S3) {
                    return s3PreviewService.open(jobId, requestedOutput);
                }
                Snapshot snapshot = transactionTemplate.execute(status -> snapshot(jobId, requestedOutput));
                InputStream cached = openConfirmed(jobId, requestedOutput);
                if (cached != null) return cached;
                // Blender 실행은 DB 잠금 밖에서 수행하며 생성 결과도 확정 전에 검사한다.
                try (var preview = outputPreviewService.create(snapshot.original())) {
                    requireGeneratedPng(preview.file());
                    transactionTemplate.executeWithoutResult(status -> {
                        Snapshot current = snapshot(jobId, requestedOutput);
                        try { outputStorage.installPreview(preview.file(), current.cacheFile()); }
                        catch (BusinessException failure) { throw previewFailure(failure); }
                        catch (IOException failure) { throw new UncheckedIOException(failure); }
                    });
                }
                InputStream installed = openConfirmed(jobId, requestedOutput);
                if (installed == null) throw new IOException("확정한 미리보기 파일을 읽을 수 없습니다.");
                return installed;
            }
        } catch (UncheckedIOException failure) {
            for (Throwable suppressed : failure.getSuppressed()) failure.getCause().addSuppressed(suppressed);
            throw failure.getCause();
        } finally {
            generationLocks.compute(requestedOutput.id(), (key, current) -> --current.users == 0 ? null : current);
        }
    }

    /**
     * Job 잠금 아래 요청 결과가 여전히 같은 확정 결과인지 확인하고 원본·캐시 경로를 얻는다.
     */
    private Snapshot snapshot(long jobId, ConfirmedOutput requestedOutput) {
        if (jobRepository.findByIdForUpdate(jobId).isEmpty()) throw new BusinessException(JobErrorCode.JOB_NOT_FOUND);
        ConfirmedOutput current = renderOutputRepository.findConfirmedByJobIdAndFrame(jobId, requestedOutput.frameNumber())
                .filter(requestedOutput::equals)
                .orElseThrow(() -> new BusinessException(OutputErrorCode.OUTPUT_NOT_FOUND));
        current.requireDiskReader();
        long attemptId = renderOutputRepository.findById(current.id())
                .orElseThrow(() -> new BusinessException(OutputErrorCode.OUTPUT_NOT_FOUND)).getAttemptId();
        try {
            Path original = outputStorage.confirmedFile(current.storagePath());
            Path cacheFile = outputStorage.previewFile(attemptId, current.id());
            return new Snapshot(original, cacheFile);
        } catch (IOException failure) { throw new UncheckedIOException(failure); }
    }

    /**
     * 유효한 캐시만 Job 잠금 아래 열어 반환하며 없거나 손상된 캐시는 재생성 대상으로 돌린다.
     * 트랜잭션 종료에 실패하면 이미 연 스트림도 닫아 핸들이 유출되지 않게 한다.
     */
    private InputStream openConfirmed(long jobId, ConfirmedOutput requestedOutput) {
        // 파일을 잠금 아래 열어 삭제와 조회 사이에 경로가 다시 사용되는 일을 막는다.
        InputStream[] opened = new InputStream[1];
        try {
            return transactionTemplate.execute(status -> {
                Snapshot current = snapshot(jobId, requestedOutput);
                try {
                    opened[0] = outputStorage.openPreview(current.cacheFile());
                    return opened[0];
                } catch (IOException failure) { throw new UncheckedIOException(failure); }
            });
        } catch (RuntimeException | Error failure) {
            if (opened[0] != null) {
                try { opened[0].close(); } catch (IOException closeFailure) { failure.addSuppressed(closeFailure); }
            }
            throw failure;
        }
    }

    /**
     * 변환 결과가 유효한 PNG가 아니면 원본 업로드 오류와 구분되는 미리보기 오류로 처리한다.
     */
    private void requireGeneratedPng(Path file) throws IOException {
        try {
            if (!"PNG".equals(outputStorage.validate(file))) {
                throw new BusinessException(OutputErrorCode.OUTPUT_PREVIEW_UNAVAILABLE,
                        new IOException("미리보기 변환 결과가 PNG 형식이 아닙니다."));
            }
        } catch (BusinessException failure) {
            throw previewFailure(failure);
        }
    }

    /**
     * 저장 측의 형식 오류를 미리보기 문맥의 오류로 변환하고 원인과 정리 실패를 보존한다.
     */
    private BusinessException previewFailure(BusinessException failure) {
        if (failure.getErrorCode() != OutputErrorCode.OUTPUT_INVALID) return failure;
        return new BusinessException(OutputErrorCode.OUTPUT_PREVIEW_UNAVAILABLE, failure);
    }

    private record Snapshot(Path original, Path cacheFile) {}
    private static final class GenerationLock { private int users; }
}
