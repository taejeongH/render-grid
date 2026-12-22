package io.rendergrid.server.domain.output.service;

import io.rendergrid.server.common.config.S3PreviewProperties;
import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.job.exception.JobErrorCode;
import io.rendergrid.server.domain.job.repository.JobRepository;
import io.rendergrid.server.domain.output.dto.ConfirmedOutput;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import io.rendergrid.server.domain.output.repository.RenderOutputRepository;
import io.rendergrid.server.domain.project.repository.ProjectRepository;
import io.rendergrid.server.domain.project.service.ProjectPreviewLocks;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import static io.rendergrid.server.domain.output.service.S3PreviewCache.unavailable;

@Service
@EnableConfigurationProperties(S3PreviewProperties.class)
public class S3PreviewService {
    private final S3PreviewProperties limits;
    private final OutputReadService outputReadService;
    private final OutputPreviewService outputPreviewService;
    private final OutputStorage outputStorage;
    private final S3PreviewCache s3PreviewCache;
    private final ProjectRepository projectRepository;
    private final JobRepository jobRepository;
    private final RenderOutputRepository renderOutputRepository;
    private final TransactionTemplate transactionTemplate;

    public S3PreviewService(S3PreviewProperties limits, OutputReadService outputReadService,
            OutputPreviewService outputPreviewService, OutputStorage outputStorage, S3PreviewCache s3PreviewCache,
            ProjectRepository projectRepository, JobRepository jobRepository,
            RenderOutputRepository renderOutputRepository, PlatformTransactionManager transactionManager) {
        this.limits = limits;
        this.outputReadService = outputReadService;
        this.outputPreviewService = outputPreviewService;
        this.outputStorage = outputStorage;
        this.s3PreviewCache = s3PreviewCache;
        this.projectRepository = projectRepository;
        this.jobRepository = jobRepository;
        this.renderOutputRepository = renderOutputRepository;
        transactionTemplate = new TransactionTemplate(transactionManager);
    }

    private long current(long projectId, long jobId, ConfirmedOutput output, boolean publish) {
        return transactionTemplate.execute(status -> {
            var project = projectRepository.findByIdForUpdate(projectId)
                    .orElseThrow(() -> new BusinessException(JobErrorCode.JOB_NOT_FOUND));
            if (publish && project.isDeleting()) throw unavailable();
            jobRepository.findByIdForUpdate(jobId).filter(job -> job.getProjectId() == projectId)
                    .orElseThrow(() -> new BusinessException(JobErrorCode.JOB_NOT_FOUND));
            renderOutputRepository.findConfirmedByJobIdAndFrame(jobId, output.frameNumber())
                    .filter(output::equals).orElseThrow(() -> new BusinessException(OutputErrorCode.OUTPUT_NOT_FOUND));
            return renderOutputRepository.findById(output.id()).orElseThrow().getAttemptId();
        });
    }

    InputStream open(long jobId, ConfirmedOutput output) throws IOException {
        outputReadService.checkVersion(jobId, output);
        long projectId = jobRepository.findProjectId(jobId)
                .orElseThrow(() -> new BusinessException(JobErrorCode.JOB_NOT_FOUND));
        Object lock = ProjectPreviewLocks.forProject(projectId);
        s3PreviewCache.initialize();
        Path target;
        long attempt;
        S3PreviewCache.Reader hit;
        synchronized (lock) {
            attempt = current(projectId, jobId, output, false);
            target = outputStorage.previewFile(attempt, output.id()).getParent()
                    .resolve("s3").resolve(output.id() + "-" + identity(output) + ".png");
            hit = s3PreviewCache.open(target);
        }
        if (hit != null && validated(hit)) return hit;
        if (output.fileSize() <= 0 || output.fileSize() > limits.maxSourceSize().toBytes()) throw unavailable();
        synchronized (lock) { current(projectId, jobId, output, true); }
        long bytes = 0;
        boolean reserved = false;
        boolean installed = false;
        try {
            try (var work = s3PreviewCache.start(output.fileSize(), target)) {
                Path source = work.directory.resolve("source.exr");
                new S3PreviewDownload(limits.downloadTimeout()).run(
                        () -> outputReadService.openVersion(jobId, output, work::quarantine), source, output.fileSize(), work);
                synchronized (lock) {
                    if (attempt != current(projectId, jobId, output, true)) throw unavailable();
                }
                try (var preview = outputPreviewService.create(source, work.directory)) {
                    Path file = preview.file();
                    bytes = Files.size(file);
                    if (bytes > limits.maxPngSize().toBytes() || !valid(file)) throw unavailable();
                    try (var channel = FileChannel.open(file, StandardOpenOption.WRITE)) { channel.force(true); }
                    s3PreviewCache.reserve(target, bytes);
                    reserved = true;
                    synchronized (lock) {
                        if (attempt != current(projectId, jobId, output, true)) throw unavailable();
                        s3PreviewCache.check(target);
                        Files.createDirectories(target.getParent());
                        Files.move(file, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                        installed = true;
                    }
                }
            }
            S3PreviewCache.Reader result;
            synchronized (lock) {
                if (attempt != current(projectId, jobId, output, false)) throw unavailable();
                // 게시 예약을 해제하는 순간 첫 응답을 고정해 LRU가 끼어들지 못하게 한다.
                synchronized (s3PreviewCache) {
                    s3PreviewCache.finish(target, bytes, true);
                    reserved = false;
                    result = s3PreviewCache.open(target);
                }
            }
            if (result == null || !validated(result)) throw unavailable();
            return result;
        } finally {
            if (reserved) s3PreviewCache.finish(target, bytes, installed);
        }
    }

    // reader를 고정한 뒤 프로젝트 잠금 밖에서 전송에 사용할 동일한 채널을 검증한다.
    private static boolean validated(S3PreviewCache.Reader reader) throws IOException {
        try {
            if (reader.valid()) return true;
        } catch (IOException | RuntimeException | Error failure) {
            try { reader.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
        reader.close();
        return false;
    }

    private boolean valid(Path path) throws IOException {
        try { return "PNG".equals(outputStorage.validate(path)); }
        catch (BusinessException failure) {
            if (failure.getErrorCode() != OutputErrorCode.OUTPUT_INVALID) throw failure;
            return false;
        }
    }

    static String identity(ConfirmedOutput output) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (String part : List.of(output.storageTargetFingerprint(), output.bucket(), output.objectKey(),
                    output.versionId(), Long.toString(output.fileSize()))) {
                byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException failure) { throw new IllegalStateException("SHA-256을 사용할 수 없습니다.", failure); }
    }
}
