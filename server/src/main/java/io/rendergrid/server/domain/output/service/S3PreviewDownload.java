package io.rendergrid.server.domain.output.service;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.output.exception.OutputErrorCode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import software.amazon.awssdk.core.ResponseInputStream;
import static io.rendergrid.server.domain.output.service.S3PreviewCache.unavailable;

/** GET 획득과 본문 전송에 같은 기한을 적용한다. 종료 요청과 실제 회수는 구분한다. */
final class S3PreviewDownload {
    @FunctionalInterface
    interface Source { ResponseInputStream<?> open() throws IOException; }

    private final long started = System.nanoTime();
    private final long timeout;
    private ResponseInputStream<?> stream;
    private boolean acquiring = true;
    private boolean expired;

    S3PreviewDownload(Duration timeout) { this.timeout = timeout.toNanos(); }

    private long remaining() { return timeout - (System.nanoTime() - started); }

    void run(Source source, Path file, long expected, S3PreviewCache.Work work) throws IOException {
        var task = new FutureTask<Void>(() -> {
            copy(source, file, expected, work);
            return null;
        });
        var finished = new CompletableFuture<Void>();
        Thread worker = Thread.ofVirtual().start(() -> {
            try { task.run(); }
            finally { finished.complete(null); }
        });
        try {
            task.get(remaining(), TimeUnit.NANOSECONDS);
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof IOException io) throw io;
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw new IOException("미리보기 다운로드 실패", cause);
        } catch (TimeoutException | InterruptedException failure) {
            ResponseInputStream<?> pending;
            boolean cancelAcquisition;
            synchronized (this) {
                cancelAcquisition = acquiring;
                expired = true;
                pending = take();
            }
            // GET 획득 중에는 SDK에 인터럽트를 전달한다. 획득 직후 경합은 expired가 처리한다.
            var aborted = new CompletableFuture<Void>();
            if (pending == null && !cancelAcquisition) aborted.complete(null);
            else Thread.ofVirtual().start(() -> {
                try {
                    if (cancelAcquisition) worker.interrupt();
                    else abort(pending, failure, work);
                }
                catch (RuntimeException | Error error) {
                    if (pending != null) work.quarantine(pending);
                    failure.addSuppressed(error);
                }
                finally { aborted.complete(null); }
            });
            var cleanup = CompletableFuture.allOf(finished, aborted);
            CompletableFuture.delayedExecutor(5, TimeUnit.SECONDS).execute(() -> {
                if (!cleanup.isDone()) {
                    System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                            "S3 미리보기 종료 미확인 작업={0}, GET 작업 종료={1}, 중단 종료={2}",
                            work.directory.getFileName(), finished.isDone(), aborted.isDone());
                }
            });
            work.defer(cleanup.thenRun(() -> {
                if (task.state() == FutureTask.State.FAILED) failure.addSuppressed(task.exceptionNow());
                if (failure.getSuppressed().length > 0) {
                    System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING, "다운로드 중단 후 정리", failure);
                }
            }));
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new BusinessException(OutputErrorCode.OUTPUT_PREVIEW_UNAVAILABLE, failure);
        }
    }

    private synchronized ResponseInputStream<?> take() {
        var input = stream;
        stream = null;
        return input;
    }

    private void abort(ResponseInputStream<?> input, Throwable failure, S3PreviewCache.Work work) {
        try { input.abort(); }
        catch (RuntimeException abortFailure) {
            failure.addSuppressed(abortFailure);
            try { input.close(); }
            catch (IOException | RuntimeException closeFailure) {
                work.quarantine(input);
                failure.addSuppressed(closeFailure);
            }
        }
    }

    private void copy(Source source, Path file, long expected, S3PreviewCache.Work work) throws IOException {
        if (remaining() <= 0) throw unavailable();
        var input = source.open();
        try {
            synchronized (this) {
                acquiring = false;
                stream = input;
                if (expired || remaining() <= 0) throw unavailable();
            }
            try (var output = Files.newOutputStream(file, StandardOpenOption.CREATE_NEW)) {
                byte[] buffer = new byte[65536];
                long count = 0;
                while (true) {
                    if (remaining() <= 0) throw unavailable();
                    int read;
                    try { read = input.read(buffer, 0, (int) Math.min(buffer.length - 1L, expected - count) + 1); }
                    catch (IOException failure) {
                        throw new BusinessException(OutputErrorCode.OUTPUT_STORAGE_UNAVAILABLE, failure);
                    }
                    if (read < 0) break;
                    if (read > expected - count) throw unavailable();
                    output.write(buffer, 0, read);
                    count += read;
                }
                if (count != expected || remaining() <= 0) throw unavailable();
            }
        } catch (IOException | RuntimeException | Error failure) {
            if (take() != null) abort(input, failure, work);
            throw failure;
        }
        if (take() == null) throw unavailable();
        try { input.close(); }
        catch (IOException | RuntimeException failure) {
            abort(input, failure, work);
            throw failure;
        }
        if (remaining() <= 0) throw unavailable();
    }
}
