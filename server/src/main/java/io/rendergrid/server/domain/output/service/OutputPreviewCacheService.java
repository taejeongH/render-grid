package io.rendergrid.server.domain.output.service;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.exception.JobErrorCode;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.output.dto.ConfirmedOutput;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import io.rendergrid.server.domain.output.repository.RenderOutputRepository;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class OutputPreviewCacheService {
    private final OutputPreviewService outputPreviewService;
    private final OutputStorage outputStorage;
    private final OutputValidator outputValidator;
    private final JobRepository jobRepository;
    private final RenderOutputRepository renderOutputRepository;
    private final TransactionTemplate transactionTemplate;
    private final ConcurrentHashMap<Long, GenerationLock> generationLocks = new ConcurrentHashMap<>();

    public OutputPreviewCacheService(OutputPreviewService outputPreviewService, OutputStorage outputStorage,
                                     OutputValidator outputValidator, JobRepository jobRepository,
                                     RenderOutputRepository renderOutputRepository,
                                     PlatformTransactionManager transactionManager) {
        this.outputPreviewService = outputPreviewService;
        this.outputStorage = outputStorage;
        this.outputValidator = outputValidator;
        this.jobRepository = jobRepository;
        this.renderOutputRepository = renderOutputRepository;
        transactionTemplate = new TransactionTemplate(transactionManager);
    }

    @Transactional(propagation = Propagation.NEVER)
    public InputStream open(long jobId, ConfirmedOutput requestedOutput) throws IOException {
        GenerationLock generationLock = generationLocks.compute(requestedOutput.id(), (key, current) -> {
            GenerationLock selected = current == null ? new GenerationLock() : current;
            selected.users++;
            return selected;
        });
        try {
            synchronized (generationLock) {
                Snapshot snapshot = transactionTemplate.execute(status -> snapshot(jobId, requestedOutput));
                InputStream cached = openConfirmed(jobId, requestedOutput);
                if (cached != null) return cached;
                // Blender 실행은 DB 잠금 밖에서 수행하며 생성 결과도 확정 전에 검사한다.
                try (var preview = outputPreviewService.create(snapshot.original())) {
                    requireGeneratedPng(preview.file());
                    transactionTemplate.executeWithoutResult(status -> {
                        Snapshot current = snapshot(jobId, requestedOutput);
                        try { install(preview.file(), current.cacheFile()); }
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

    private Snapshot snapshot(long jobId, ConfirmedOutput requestedOutput) {
        if (jobRepository.findByIdForUpdate(jobId).isEmpty()) throw new BusinessException(JobErrorCode.JOB_NOT_FOUND);
        ConfirmedOutput current = renderOutputRepository.findConfirmedByJobIdAndFrame(jobId, requestedOutput.frameNumber())
                .filter(requestedOutput::equals)
                .orElseThrow(() -> new BusinessException(OutputErrorCode.OUTPUT_NOT_FOUND));
        long attemptId = renderOutputRepository.findById(current.id())
                .orElseThrow(() -> new BusinessException(OutputErrorCode.OUTPUT_NOT_FOUND)).getAttemptId();
        try {
            Path original = outputStorage.confirmedFile(current.storagePath());
            Path cacheFile = outputStorage.previewFile(attemptId, current.id());
            return new Snapshot(original, cacheFile);
        } catch (IOException failure) { throw new UncheckedIOException(failure); }
    }

    private InputStream openConfirmed(long jobId, ConfirmedOutput requestedOutput) {
        // 파일을 잠금 아래 열어 삭제와 조회 사이에 경로가 다시 사용되는 일을 막는다.
        InputStream[] opened = new InputStream[1];
        try {
            return transactionTemplate.execute(status -> {
                Snapshot current = snapshot(jobId, requestedOutput);
                try {
                    if (!validPng(current.cacheFile())) return null;
                    opened[0] = Files.newInputStream(current.cacheFile());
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

    private void install(Path generated, Path target) throws IOException {
        // Job 삭제가 커밋된 뒤에는 이 경로를 만들 수 없도록 호출자가 Job을 잠근다.
        Files.createDirectories(target.getParent());
        Path staged = Files.createTempFile(target.getParent(), "preview-", ".tmp");
        try {
            Files.copy(generated, staged, StandardCopyOption.REPLACE_EXISTING);
            try (FileChannel channel = FileChannel.open(staged, StandardOpenOption.WRITE)) { channel.force(true); }
            requireGeneratedPng(staged);
            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException | Error failure) {
            try { Files.deleteIfExists(staged); } catch (IOException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            throw failure;
        }
    }

    private boolean validPng(Path file) throws IOException {
        try {
            if (!Files.readAttributes(file, BasicFileAttributes.class).isRegularFile()) {
                throw new IOException("미리보기 경로가 일반 파일이 아닙니다.");
            }
            return "PNG".equals(outputValidator.validate(file));
        }
        catch (NoSuchFileException failure) { return false; }
        catch (BusinessException failure) {
            if (failure.getErrorCode() != OutputErrorCode.OUTPUT_INVALID) throw failure;
            return false;
        }
    }

    private void requireGeneratedPng(Path file) throws IOException {
        try {
            if (!"PNG".equals(outputValidator.validate(file))) {
                throw new BusinessException(OutputErrorCode.OUTPUT_PREVIEW_UNAVAILABLE,
                        new IOException("미리보기 변환 결과가 PNG 형식이 아닙니다."));
            }
        } catch (BusinessException failure) {
            if (failure.getErrorCode() != OutputErrorCode.OUTPUT_INVALID) throw failure;
            throw new BusinessException(OutputErrorCode.OUTPUT_PREVIEW_UNAVAILABLE, failure);
        }
    }

    private record Snapshot(Path original, Path cacheFile) {}
    private static final class GenerationLock { private int users; }
}
