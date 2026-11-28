package io.rendergrid.server.domain.output;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.output.service.OutputStorage;
import io.rendergrid.server.domain.output.service.OutputValidator;
import io.rendergrid.server.common.config.RenderGridProperties;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.EOFException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class OutputValidatorTest {
    @TempDir Path directory;
    final OutputValidator validator = new OutputValidator();

    public static byte[] png() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(2, 3, BufferedImage.TYPE_INT_ARGB), "png", bytes);
        return bytes.toByteArray();
    }

    @Test void validatesPngAndRejectsEmptySignatureOnlyTruncatedAndBadCrc() throws Exception {
        Path file = directory.resolve("result");
        byte[] original = png();
        Files.write(file, original);
        assertEquals("PNG", validator.validate(file));
        for (byte[] invalid : new byte[][]{new byte[0], Arrays.copyOf(original, 8), Arrays.copyOf(original, original.length - 1)}) {
            Files.write(file, invalid);
            assertThrows(BusinessException.class, () -> validator.validate(file));
        }
        original[original.length - 1] ^= 1;
        Files.write(file, original);
        assertThrows(BusinessException.class, () -> validator.validate(file));
    }

    public static byte[] exr(boolean multipart) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream output = new DataOutputStream(bytes);
        little(output, 20000630);
        little(output, multipart ? 0x1002 : 2);
        ByteArrayOutputStream channelBytes = new ByteArrayOutputStream();
        DataOutputStream channel = new DataOutputStream(channelBytes);
        channel.write(new byte[]{'R', 0});
        little(channel, 2);
        little(channel, 0);
        little(channel, 1);
        little(channel, 1);
        channel.write(0);
        attribute(output, "channels", "chlist", channelBytes.toByteArray());
        attribute(output, "compression", "compression", new byte[]{0});
        attribute(output, "dataWindow", "box2i", new byte[16]);
        if (multipart) {
            attribute(output, "type", "string", "scanlineimage".getBytes(StandardCharsets.US_ASCII));
            attribute(output, "chunkCount", "int", new byte[]{1, 0, 0, 0});
        }
        output.write(0);
        if (multipart) output.write(0);
        output.writeLong(Long.reverseBytes(bytes.size() + 8L));
        if (multipart) little(output, 0);
        little(output, 0);
        little(output, 4);
        output.write(new byte[4]);
        return bytes.toByteArray();
    }

    private static void attribute(DataOutputStream output, String name, String type, byte[] data) throws IOException {
        output.write(name.getBytes(StandardCharsets.US_ASCII)); output.write(0);
        output.write(type.getBytes(StandardCharsets.US_ASCII)); output.write(0);
        little(output, data.length); output.write(data);
    }

    private static void little(DataOutputStream output, int value) throws IOException { output.writeInt(Integer.reverseBytes(value)); }

    @Test void validatesScanlineAndMultipartExrAndRejectsMissingBlocksAndCorruptOffsets() throws Exception {
        Path file = directory.resolve("result");
        for (boolean multipart : new boolean[]{false, true}) {
            byte[] original = exr(multipart);
            Files.write(file, original);
            assertEquals("EXR", validator.validate(file));
            assertArrayEquals(original, Files.readAllBytes(file));
            Files.write(file, Arrays.copyOf(original, original.length - 1));
            assertThrows(BusinessException.class, () -> validator.validate(file));
            int tableStart = original.length - (multipart ? 24 : 20);
            ByteBuffer.wrap(original).order(ByteOrder.LITTLE_ENDIAN).putLong(tableStart, original.length + 100L);
            Files.write(file, original);
            assertThrows(BusinessException.class, () -> validator.validate(file));
        }
    }

    @Test void sharedValidatorKeepsServerBusinessCodeAndEofCauseWhileIoStillPropagates() throws Exception {
        Path file=directory.resolve("compat");Files.write(file,new byte[0]);
        var invalid=assertThrows(BusinessException.class,()->validator.validate(file));
        assertEquals("OUTPUT_INVALID",invalid.getErrorCode().getCode());assertNull(invalid.getCause());
        Files.write(file,new byte[]{(byte)137,80,78,71,13,10,26,10,0});
        var truncated=assertThrows(BusinessException.class,()->validator.validate(file));
        assertEquals("OUTPUT_INVALID",truncated.getErrorCode().getCode());assertInstanceOf(EOFException.class,truncated.getCause());
        assertThrows(IOException.class,()->validator.validate(directory.resolve("missing")));
    }

    @Test void interruptedUploadKeepsOriginalCauseAndRemovesPartialFile() throws Exception {
        OutputStorage storage = new OutputStorage(new RenderGridProperties(directory, directory, directory, "blender"), new OutputValidator());
        IOException cause = new IOException("전송 중단");
        assertSame(cause, assertThrows(IOException.class, () -> storage.stage(new InputStream() {
            @Override public int read() throws IOException { throw cause; }
        })));
        try (var files = Files.list(directory.resolve("attempt-results/staging"))) { assertEquals(0, files.count()); }
        Path staged = storage.stage(new ByteArrayInputStream(png()));
        storage.install(1, staged);
        assertTrue(Files.isRegularFile(storage.file(1)));
    }
}
