package io.rendergrid.server.domain.output.service;

import io.rendergrid.server.common.config.RenderGridProperties;
import io.rendergrid.server.common.config.S3PreviewProperties;
import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 실제 예약 완료와 원자적 이동 후 작업 정리 경계에서만 요청을 정지한다. */
public final class PreviewRaceCache extends S3PreviewCache {
    private volatile String boundary;
    private CountDownLatch reached;
    private CountDownLatch release;

    public PreviewRaceCache(RenderGridProperties properties, S3PreviewProperties limits) {
        super(properties, limits);
    }

    public void arm(String name, CountDownLatch reached, CountDownLatch release) {
        this.reached = reached;
        this.release = release;
        boundary = name;
    }

    private void pause(String name) throws IOException {
        if (!name.equals(boundary)) return;
        boundary = null;
        if (TransactionSynchronizationManager.isActualTransactionActive()) throw new IOException("게시 중 DB 트랜잭션이 열려 있습니다.");
        reached.countDown();
        try {
            if (!release.await(30, TimeUnit.SECONDS)) throw new IOException("삭제 경합 대기 시간 초과");
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IOException("삭제 경합 대기 중단", failure);
        }
    }

    @Override void reserve(Path target, long bytes) throws IOException {
        super.reserve(target, bytes);
        try { pause("before"); }
        catch (IOException failure) { finish(target, bytes, false); throw failure; }
    }

    @Override void cleanup(Path directory) throws IOException {
        pause("after");
        super.cleanup(directory);
    }
}
