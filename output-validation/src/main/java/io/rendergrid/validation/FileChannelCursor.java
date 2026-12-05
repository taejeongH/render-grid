package io.rendergrid.validation;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.util.Objects;

/** 호출자의 channel을 다시 열거나 닫지 않고 독립 위치에서 읽는다. 동시 내용 불변성은 보장하지 않는다. */
final class FileChannelCursor implements ReadOnlyCursor {
    private final FileChannel fileChannel;
    private final byte[] primitive = new byte[8];
    private long position;

    FileChannelCursor(FileChannel fileChannel) { this.fileChannel = Objects.requireNonNull(fileChannel); }
    private void requireOpen() throws ClosedChannelException {
        if (!fileChannel.isOpen()) throw new ClosedChannelException();
    }
    public long length() throws IOException { return fileChannel.size(); }
    public long getFilePointer() throws IOException { requireOpen(); return position; }
    public void seek(long position) throws IOException {
        requireOpen();
        if (position < 0) throw new IOException("읽기 커서 위치는 음수일 수 없습니다.");
        this.position = position;
    }
    public void readFully(byte[] bytes) throws IOException { readFully(bytes, 0, bytes.length); }
    public void readFully(byte[] bytes, int offset, int count) throws IOException {
        Objects.checkFromIndexSize(offset, count, bytes.length);
        requireOpen();
        ByteBuffer target = ByteBuffer.wrap(bytes, offset, count);
        while (target.hasRemaining()) {
            int read = fileChannel.read(target, position);
            if (read < 0) throw new EOFException();
            if (read == 0) throw new IOException("읽기 커서가 진행하지 못했습니다.");
            position += read;
        }
    }
    public int readUnsignedByte() throws IOException { readFully(primitive, 0, 1); return primitive[0] & 255; }
    public int readInt() throws IOException { readFully(primitive, 0, 4); return ByteBuffer.wrap(primitive).getInt(); }
    public long readLong() throws IOException { readFully(primitive); return ByteBuffer.wrap(primitive).getLong(); }
}
