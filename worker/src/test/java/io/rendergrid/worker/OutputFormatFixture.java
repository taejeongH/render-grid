package io.rendergrid.worker;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
/** 기존 서버 테스트의 작은 합성 EXR 구조 fixture이며 실제 Blender 렌더 결과가 아니다. */
final class OutputFormatFixture {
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

}
