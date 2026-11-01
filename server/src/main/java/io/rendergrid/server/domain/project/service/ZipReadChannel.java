package io.rendergrid.server.domain.project.service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.NonWritableChannelException;
import java.nio.channels.SeekableByteChannel;

// ZIP 라이브러리의 형식 오류와 실제 파일 읽기 장애를 구분하고 원래 I/O 원인을 보존한다.
final class ZipReadChannel implements SeekableByteChannel {
    private final SeekableByteChannel channel;

    ZipReadChannel(SeekableByteChannel channel) { this.channel = channel; }

    @Override
    public int read(ByteBuffer destination) {
        try {
            return channel.read(destination);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    @Override
    public long position() {
        try {
            return channel.position();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    @Override
    public SeekableByteChannel position(long position) {
        try {
            channel.position(position);
            return this;
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    @Override
    public long size() {
        try {
            return channel.size();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    @Override public boolean isOpen() { return channel.isOpen(); }
    @Override public void close() throws IOException { channel.close(); }
    @Override public int write(ByteBuffer source) { throw new NonWritableChannelException(); }
    @Override public SeekableByteChannel truncate(long size) { throw new NonWritableChannelException(); }
}
