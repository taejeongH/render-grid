package io.rendergrid.worker;

import java.io.IOException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.time.Duration;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 기존 Worker에 연결하지 않은 channel 수명 관리 seam이다. 보호 옵션·형식·SHA·서버 권한을 보증하지 않는다.
 * caller는 소유권 전달 뒤 parent를 직접 읽거나 닫지 않는다. session은 Path를 저장하거나 재open하지 않는다.
 */
final class SourceSession implements AutoCloseable {
    enum State { ACTIVE, DRAINING, INVALID, CLOSED }
    record Snapshot(State state, int activeViews, int activeReads, boolean parentOpen, String firstFailureType) {}

    /** EOF와 count만 만족한 로컬 읽기 표식이다. SHA·영속 receipt·ACK가 아니다. */
    static final class ReadCompletion {
        private final SourceSession sourceSession;
        private final long generation;
        private ReadCompletion(SourceSession sourceSession) {
            this.sourceSession = sourceSession;
            this.generation = sourceSession.generation;
        }
    }

    private static final AtomicLong GENERATIONS = new AtomicLong();
    private final long generation = GENERATIONS.incrementAndGet();
    private final FileChannel fileChannel;
    private final long size;
    private final Set<SourceView> sourceViews = Collections.newSetFromMap(new IdentityHashMap<>());
    private State state = State.ACTIVE;
    private IOException firstFailure;
    private int activeReads;
    private boolean parentClosing;

    private SourceSession(FileChannel fileChannel) throws IOException {
        this.fileChannel = fileChannel;
        size = fileChannel.size();
    }

    /**
     * 전달 즉시 정리 책임을 인수한다. 초기 조회 실패도 parent close를 시도하고 원인·suppressed를 유지한다.
     * 이것은 보호 opener가 아니며 writable/미보호 channel 여부를 인증하지 않는다.
     */
    static SourceSession takeUnattestedOwnership(FileChannel fileChannel) throws IOException {
        Objects.requireNonNull(fileChannel);
        try { return new SourceSession(fileChannel); }
        catch (IOException | RuntimeException failure) {
            try { fileChannel.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    long size() { return size; }
    long generation() { return generation; }
    boolean protectionAttested() { return false; }

    synchronized SourceView acquireView(long offset, long length) throws IOException {
        requireActive();
        if (offset < 0 || length < 0 || offset > size || length > size - offset)
            throw new IllegalArgumentException("원본 view의 offset 또는 length가 범위를 벗어났습니다.");
        SourceView sourceView = new SourceView(this, fileChannel, offset, length);
        sourceViews.add(sourceView);
        return sourceView;
    }

    private void requireActive() throws IOException {
        if (!fileChannel.isOpen() && state != State.CLOSED) invalidate(new ClosedChannelException());
        if (state != State.ACTIVE) throw new IOException("원본 session이 ACTIVE가 아닙니다.", firstFailure);
    }

    synchronized void beginRead(SourceView sourceView) throws IOException {
        if ((state != State.ACTIVE && state != State.DRAINING)
                || !sourceViews.contains(sourceView) || sourceView.isViewClosed())
            throw new IOException("종료되거나 무효화된 원본 view를 읽을 수 없습니다.", firstFailure);
        if (!fileChannel.isOpen()) {
            ClosedChannelException failure = new ClosedChannelException();
            invalidate(failure);
            throw failure;
        }
        activeReads++;
    }

    synchronized void finishRead(SourceView sourceView, boolean admitted) {
        if (admitted) activeReads--;
        if (sourceView.isViewClosed()) sourceViews.remove(sourceView);
        notifyAll();
    }

    synchronized void releaseView(SourceView sourceView) {
        if (!sourceView.isReadInProgress()) sourceViews.remove(sourceView);
        notifyAll();
    }

    synchronized ReadCompletion completion(SourceView sourceView) throws IOException {
        requireActive();
        if (sourceView == null || !sourceView.belongsTo(this) || !sourceView.completedRange())
            throw new IOException("같은 원본 view의 EOF와 정확한 count가 확인되지 않았습니다.");
        return new ReadCompletion(this);
    }

    synchronized void requireCurrent(ReadCompletion completion) throws IOException {
        requireActive();
        if (completion == null || completion.sourceSession != this || completion.generation != generation)
            throw new IOException("다른 원본 세대의 읽기 완료 표식입니다.");
    }

    synchronized void invalidate(IOException cause) {
        Objects.requireNonNull(cause);
        if (firstFailure == null) firstFailure = cause;
        if (state != State.CLOSED) state = State.INVALID;
        notifyAll();
    }

    synchronized IOException firstFailure() { return firstFailure; }
    synchronized Snapshot snapshot() {
        return new Snapshot(state, sourceViews.size(), activeReads, fileChannel.isOpen(),
                firstFailure == null ? null : firstFailure.getClass().getSimpleName());
    }

    @Override public void close() throws IOException { close(Duration.ofSeconds(5)); }

    /**
     * 제한시간은 view/read drain 대기에만 적용된다. native parent.close 자체의 시간은 보증하지 않는다.
     * drain 실패는 INVALID로 남기며 parent를 닫았다고 보고하지 않는다. consumer 정리 뒤 close를 다시 할 수 있다.
     */
    void close(Duration timeout) throws IOException {
        Objects.requireNonNull(timeout);
        long budget;
        try { budget = timeout.toNanos(); }
        catch (ArithmeticException failure) { throw new IllegalArgumentException("drain 제한시간이 너무 큽니다.", failure); }
        if (budget < 0) throw new IllegalArgumentException("drain 제한시간은 음수일 수 없습니다.");
        long started = System.nanoTime();
        boolean acquired = false;
        try {
            synchronized (this) {
                if (state == State.CLOSED) return;
                if (parentClosing) throw new IOException("다른 owner 종료 호출이 진행 중입니다.");
                parentClosing = true;
                acquired = true;
                if (state == State.ACTIVE) state = State.DRAINING;
                notifyAll();
                while (!sourceViews.isEmpty() || activeReads != 0) {
                    long remaining = budget - (System.nanoTime() - started);
                    if (remaining <= 0) throw new IOException("원본 view/read drain 제한시간을 초과했습니다.");
                    try { TimeUnit.NANOSECONDS.timedWait(this, remaining); }
                    catch (InterruptedException cause) {
                        Thread.currentThread().interrupt();
                        throw new IOException("원본 drain 대기가 중단됐습니다.", cause);
                    }
                }
            }
            fileChannel.close();
            synchronized (this) { state = State.CLOSED; }
        } catch (IOException failure) {
            if (acquired) invalidate(failure);
            throw failure;
        } finally {
            if (acquired) synchronized (this) { parentClosing = false; notifyAll(); }
        }
    }
}
