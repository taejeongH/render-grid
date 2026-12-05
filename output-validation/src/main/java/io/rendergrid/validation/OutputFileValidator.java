package io.rendergrid.validation;

import java.io.EOFException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.CRC32;

public final class OutputFileValidator {
    /**
     * 파일 서명으로 PNG·EXR을 구분하고 기본 구조를 검사해 확정 가능한 형식을 반환한다.
     * 픽셀 전체 디코딩이나 렌더 내용의 정확성은 검사하지 않으며 잘린 파일은 결과 형식 오류로 구분한다.
     */
    public String validate(Path path) throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(path.toFile(), "r")) {
            return validate(new RandomAccessFileCursor(file));
        }
    }

    /**
     * 이미 열린 읽기 channel의 처음부터 검사한다. channel과 그 위치의 소유권은 호출자에게 남는다.
     * 보호 옵션을 설정하거나 재open하지 않는다. 읽기 중 interrupt/close는 channel 전체에 영향을 줄 수 있다.
     */
    public String validateChannel(FileChannel fileChannel) throws IOException {
        return validate(new FileChannelCursor(fileChannel));
    }

    private String validate(ReadOnlyCursor file) throws IOException {
        try {
            if (file.length() < 8) throw invalid();
            byte[] signature = new byte[8];
            file.readFully(signature);
            file.seek(0);
            if (Arrays.equals(signature, new byte[]{(byte) 137, 80, 78, 71, 13, 10, 26, 10})) {
                validatePng(file);
                return "PNG";
            }
            if (littleInt(file) != 20000630) throw invalid();
            validateExr(file);
            return "EXR";
        } catch (EOFException failure) {
            throw new InvalidOutputFormatException(failure);
        }
    }

    /**
     * PNG 헤더의 크기·색상 설정과 청크 범위·CRC 및 비어 있지 않은 IDAT와 마지막 IEND를 검사한다.
     */
    private void validatePng(ReadOnlyCursor file) throws IOException {
        file.seek(8);
        boolean header = false;
        boolean data = false;
        byte[] buffer = new byte[65536];
        while (file.getFilePointer() < file.length()) {
            long length = Integer.toUnsignedLong(file.readInt());
            byte[] type = new byte[4];
            file.readFully(type);
            String name = new String(type, StandardCharsets.US_ASCII);
            if (length > file.length() - file.getFilePointer() - 4 || (!header && !name.equals("IHDR"))) throw invalid();
            if (name.equals("IHDR")) {
                if (header || length != 13) throw invalid();
                long position = file.getFilePointer();
                if (file.readInt() <= 0 || file.readInt() <= 0) throw invalid();
                int depth = file.readUnsignedByte();
                int color = file.readUnsignedByte();
                boolean validDepth = switch (color) {
                    case 0 -> Set.of(1, 2, 4, 8, 16).contains(depth);
                    case 2, 4, 6 -> depth == 8 || depth == 16;
                    case 3 -> Set.of(1, 2, 4, 8).contains(depth);
                    default -> false;
                };
                if (!validDepth || file.readUnsignedByte() != 0 || file.readUnsignedByte() != 0
                        || file.readUnsignedByte() > 1) throw invalid();
                file.seek(position);
                header = true;
            }
            CRC32 crc = new CRC32();
            crc.update(type);
            long remaining = length;
            while (remaining > 0) {
                int count = (int) Math.min(buffer.length, remaining);
                file.readFully(buffer, 0, count);
                crc.update(buffer, 0, count);
                remaining -= count;
            }
            if (crc.getValue() != Integer.toUnsignedLong(file.readInt())) throw invalid();
            if (name.equals("IDAT") && length > 0) data = true;
            if (name.equals("IEND")) {
                if (!data || length != 0 || file.getFilePointer() != file.length()) throw invalid();
                return;
            }
        }
        throw invalid();
    }

    /**
     * 지원하는 일반·다중 파트 스캔라인 EXR의 오프셋 표와 청크 범위를 검사한다.
     * 파트별 청크의 겹침·빈틈·파일 경계 초과를 거부하며 압축 픽셀은 디코딩하지 않는다.
     */
    private void validateExr(ReadOnlyCursor file) throws IOException {
        int version = littleInt(file);
        // Blender 기본 Render Output의 일반·다중 파트 스캔라인 EXR을 검사한다.
        if ((version & 255) != 2 || (version & ~0x1402) != 0) throw invalid();
        boolean multipart = (version & 0x1000) != 0;
        List<Part> parts = new ArrayList<>();
        do {
            parts.add(readPart(file, multipart));
            if (!multipart) break;
            int next = file.readUnsignedByte();
            if (next == 0) break;
            file.seek(file.getFilePointer() - 1);
        } while (true);
        long tableStart = file.getFilePointer();
        long totalChunks = parts.stream().mapToLong(Part::chunks).sum();
        if (totalChunks > (file.length() - tableStart) / 8) throw invalid();
        long dataStart = tableStart + totalChunks * 8;
        TreeMap<Long, Long> ranges = new TreeMap<>();
        long tablePosition = tableStart;
        for (int partNumber = 0; partNumber < parts.size(); partNumber++) {
            Part part = parts.get(partNumber);
            for (long chunk = 0; chunk < part.chunks(); chunk++) {
                file.seek(tablePosition);
                long offset = Long.reverseBytes(file.readLong());
                tablePosition += 8;
                if (offset < dataStart || offset > file.length() - (multipart ? 12 : 8)) throw invalid();
                file.seek(offset);
                if (multipart && littleInt(file) != partNumber) throw invalid();
                if (littleInt(file) != part.minY() + chunk * part.blockLines()) throw invalid();
                int length = littleInt(file);
                if (length <= 0 || length > file.length() - file.getFilePointer()) throw invalid();
                long end = file.getFilePointer() + length;
                var previous = ranges.floorEntry(offset);
                var next = ranges.ceilingEntry(offset);
                if ((previous != null && previous.getValue() > offset) || (next != null && next.getKey() < end)) throw invalid();
                ranges.put(offset, end);
            }
        }
        if (ranges.isEmpty() || ranges.firstKey() != dataStart || ranges.lastEntry().getValue() != file.length()) throw invalid();
        long previousEnd = dataStart;
        for (var range : ranges.entrySet()) {
            if (range.getKey() != previousEnd) throw invalid();
            previousEnd = range.getValue();
        }
    }

    /**
     * EXR 파트의 채널·압축·이미지 범위로 필요한 스캔라인 청크 수를 산출하고 선언값과 대조한다.
     */
    private Part readPart(ReadOnlyCursor file, boolean multipart) throws IOException {
        Set<String> attributes = new HashSet<>();
        Integer minY = null;
        long height = 0;
        int compression = -1;
        int declaredChunks = -1;
        boolean channels = false;
        boolean scanline = !multipart;
        while (true) {
            String name = string(file);
            if (name.isEmpty()) break;
            if (!attributes.add(name)) throw invalid();
            String type = string(file);
            int size = littleInt(file);
            if (size < 0 || size > file.length() - file.getFilePointer()) throw invalid();
            long end = file.getFilePointer() + size;
            if (name.equals("dataWindow")) {
                if (!type.equals("box2i") || size != 16) throw invalid();
                int minX = littleInt(file);
                minY = littleInt(file);
                int maxX = littleInt(file);
                int maxY = littleInt(file);
                height = (long) maxY - minY + 1;
                if (maxX < minX || height <= 0) throw invalid();
            } else if (name.equals("compression")) {
                if (!type.equals("compression") || size != 1) throw invalid();
                compression = file.readUnsignedByte();
            } else if (name.equals("chunkCount")) {
                if (!type.equals("int") || size != 4) throw invalid();
                declaredChunks = littleInt(file);
            } else if (name.equals("type")) {
                if (!type.equals("string") || size != 13) throw invalid();
                byte[] value = new byte[size];
                file.readFully(value);
                scanline = new String(value, StandardCharsets.US_ASCII).equals("scanlineimage");
            } else if (name.equals("channels")) {
                if (!type.equals("chlist")) throw invalid();
                Set<String> channelNames = new HashSet<>();
                while (true) {
                    String channel = string(file);
                    if (channel.isEmpty()) break;
                    if (!channelNames.add(channel)) throw invalid();
                    int pixelType = littleInt(file);
                    int linear = file.readUnsignedByte();
                    if (pixelType < 0 || pixelType > 2 || linear > 1 || file.readUnsignedByte() != 0
                            || file.readUnsignedByte() != 0 || file.readUnsignedByte() != 0
                            || littleInt(file) < 1 || littleInt(file) < 1 || file.getFilePointer() >= end) throw invalid();
                }
                channels = !channelNames.isEmpty() && file.getFilePointer() == end;
            }
            if (file.getFilePointer() > end) throw invalid();
            file.seek(end);
        }
        int[] blockLines = {1, 1, 1, 16, 32, 16, 32, 32, 32, 256, 256, 32, 256};
        if (!channels || !scanline || minY == null || compression < 0 || compression >= blockLines.length) throw invalid();
        long chunks = (height + blockLines[compression] - 1) / blockLines[compression];
        if ((multipart || attributes.contains("chunkCount")) && declaredChunks != chunks) throw invalid();
        return new Part(minY, blockLines[compression], chunks);
    }

    /**
     * 손상된 EXR 속성명이 다음 영역까지 읽히지 않도록 종료 바이트와 길이 상한을 확인한다.
     */
    private String string(ReadOnlyCursor file) throws IOException {
        StringBuilder value = new StringBuilder();
        for (int count = 0; count <= 255; count++) {
            int character = file.readUnsignedByte();
            if (character == 0) return value.toString();
            value.append((char) character);
        }
        throw invalid();
    }

    /**
     * EXR에 기록된 리틀 엔디언 정수를 파일의 읽기 순서에 맞춰 해석한다.
     */
    private int littleInt(ReadOnlyCursor file) throws IOException { return Integer.reverseBytes(file.readInt()); }
    private InvalidOutputFormatException invalid() { return new InvalidOutputFormatException(); }
    private record Part(int minY, int blockLines, long chunks) {}
}
