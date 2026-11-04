package io.rendergrid.worker;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

final class WorkerWorkspace implements AutoCloseable {
    private final FileChannel channel;
    private final FileLock lock;

    // 다른 Worker 프로세스가 같은 로컬 실행 파일을 공유하지 않도록 작업 공간의 파일 잠금을 독점한다.
    WorkerWorkspace(Path directory) throws IOException {
        Files.createDirectories(directory);
        channel = FileChannel.open(directory.resolve(".worker.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            lock = channel.tryLock();
            if (lock == null) {
                throw new IOException("Worker 작업 디렉터리를 이미 사용 중입니다: " + directory);
            }
        } catch (IOException | OverlappingFileLockException e) {
            try {
                channel.close();
            } catch (IOException closeError) {
                e.addSuppressed(closeError);
            }
            throw e;
        }
    }

    /**
     * 프로세스가 작업 공간을 다 사용한 뒤 독점 잠금과 파일 채널을 해제한다.
     */
    @Override
    public void close() throws IOException {
        try {
            lock.release();
        } finally {
            channel.close();
        }
    }
}
