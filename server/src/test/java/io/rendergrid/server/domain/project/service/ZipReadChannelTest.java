package io.rendergrid.server.domain.project.service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ZipReadChannelTest {
    @Test
    void keepsPhysicalReadFailuresSeparateFromZipFormatErrors() throws Exception {
        var source = mock(SeekableByteChannel.class);
        var failure = new IOException("테스트 디스크 읽기 실패");
        when(source.size()).thenReturn(100L);
        when(source.read(any(ByteBuffer.class))).thenThrow(failure);
        try (var channel = new ZipReadChannel(source)) {
            var thrown = assertThrows(UncheckedIOException.class,
                    () -> ZipFile.builder().setSeekableByteChannel(channel).get());
            assertSame(failure, thrown.getCause());
        }
        verify(source, atLeastOnce()).close();
    }

    @Test
    void preservesPositionAndSizeFailuresBeforeZipParsing() throws Exception {
        var source = mock(SeekableByteChannel.class);
        var failure = new IOException("테스트 디스크 접근 실패");
        when(source.position()).thenThrow(failure);
        when(source.position(anyLong())).thenThrow(failure);
        when(source.size()).thenThrow(failure);
        try (var channel = new ZipReadChannel(source)) {
            assertSame(failure, assertThrows(UncheckedIOException.class, channel::position).getCause());
            assertSame(failure, assertThrows(UncheckedIOException.class, () -> channel.position(1)).getCause());
            assertSame(failure, assertThrows(UncheckedIOException.class, channel::size).getCause());
        }
    }
}
