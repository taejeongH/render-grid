package io.rendergrid.validation;

import java.io.IOException;
import java.io.RandomAccessFile;

/** 기존 Path 진입점의 읽기·EOF·바이트 순서 의미를 그대로 위임한다. */
final class RandomAccessFileCursor implements ReadOnlyCursor {
    private final RandomAccessFile randomAccessFile;

    RandomAccessFileCursor(RandomAccessFile randomAccessFile) { this.randomAccessFile = randomAccessFile; }
    public long length() throws IOException { return randomAccessFile.length(); }
    public long getFilePointer() throws IOException { return randomAccessFile.getFilePointer(); }
    public void seek(long position) throws IOException { randomAccessFile.seek(position); }
    public void readFully(byte[] bytes) throws IOException { randomAccessFile.readFully(bytes); }
    public void readFully(byte[] bytes, int offset, int count) throws IOException { randomAccessFile.readFully(bytes, offset, count); }
    public int readUnsignedByte() throws IOException { return randomAccessFile.readUnsignedByte(); }
    public int readInt() throws IOException { return randomAccessFile.readInt(); }
    public long readLong() throws IOException { return randomAccessFile.readLong(); }
}
