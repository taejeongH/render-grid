package io.rendergrid.worker;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/** 단일 reader용 bounded positional view다. 다른 view의 cursor나 parent position을 변경하지 않는다. */
final class SourceView extends InputStream {
    private final SourceSession sourceSession;
    private final FileChannel fileChannel;
    private final long offset;
    private final long length;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean reading = new AtomicBoolean();
    private volatile long returned;
    private volatile boolean eof;
    private volatile boolean cancelledBeforeEof;
    private volatile IOException failure;

    SourceView(SourceSession sourceSession, FileChannel fileChannel, long offset, long length) {
        this.sourceSession = sourceSession;
        this.fileChannel = fileChannel;
        this.offset = offset;
        this.length = length;
    }

    @Override public int read() throws IOException {
        byte[] one = new byte[1];
        return read(one, 0, 1) < 0 ? -1 : one[0] & 255;
    }

    @Override public int read(byte[] bytes, int start, int count) throws IOException {
        Objects.checkFromIndexSize(start, count, bytes.length);
        if (!reading.compareAndSet(false, true)) throw new IllegalStateException("같은 view의 동시 읽기는 지원하지 않습니다.");
        boolean admitted = false;
        try {
            sourceSession.beginRead(this);
            admitted = true;
            if (count == 0) return 0;
            if (returned == length) { eof = true; return -1; }
            int read;
            try {
                read = fileChannel.read(ByteBuffer.wrap(bytes, start, (int) Math.min(count, length - returned)), offset + returned);
                if (read < 0) throw new EOFException("원본 range의 기대 길이 전에 EOF에 도달했습니다.");
                if (read == 0) throw new IOException("원본 range 읽기가 진행하지 못했습니다.");
            } catch (IOException cause) {
                failure = cause;
                sourceSession.invalidate(cause);
                throw cause;
            }
            returned += read;
            return read;
        } finally {
            reading.set(false);
            sourceSession.finishRead(this, admitted);
        }
    }

    long returnedBytes() { return returned; }
    long remainingBytes() { return length - returned; }
    boolean isViewClosed() { return closed.get(); }
    boolean isReadInProgress() { return reading.get(); }
    boolean belongsTo(SourceSession expected) { return sourceSession == expected; }
    boolean completedRange() { return !reading.get() && !cancelledBeforeEof && eof && returned == length && failure == null; }
    SourceSession.ReadCompletion completion() throws IOException { return sourceSession.completion(this); }

    /** close는 새 읽기를 막는다. 이미 시작된 read의 반환/종료는 parent의 active count로 따로 추적한다. */
    @Override public void close() {
        if (!eof) cancelledBeforeEof = true;
        if (closed.compareAndSet(false, true)) {
            sourceSession.releaseView(this);
        }
    }
}
