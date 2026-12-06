package io.rendergrid.validation;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.domain.output.service.OutputValidator;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** 동일 제품 parser를 두 adapter로 호출한다. main은 제한된 기존 테스트 직접 실행용이다. */
public class OutputFileValidatorCursorTest {
    @TempDir Path directory;
    private static Method baselineMethod;
    private static Object baselineValidator;
    private static final List<Map<String,Object>> evidence = new ArrayList<>();
    private final OutputFileValidator outputFileValidator = new OutputFileValidator();

    private record Outcome(String format, String exceptionType, String causeType, String message) {}
    @FunctionalInterface private interface Validation { String run() throws Exception; }
    private static Outcome outcome(Validation validation) throws Exception {
        try { return new Outcome(validation.run(), null, null, null); }
        catch (InvocationTargetException failure) { return failure(failure.getCause()); }
        catch (InvalidOutputFormatException failure) { return failure(failure); }
    }
    private static Outcome failure(Throwable failure) throws Exception {
        if (!failure.getClass().getName().equals(InvalidOutputFormatException.class.getName())) {
            if (failure instanceof Exception exception) throw exception;
            throw new AssertionError(failure);
        }
        return new Outcome(null, failure.getClass().getName(),
                failure.getCause() == null ? null : failure.getCause().getClass().getName(), failure.getMessage());
    }
    private static OpenOption noShare(String name) throws Exception {
        Class<?> type = Class.forName("com.sun.nio.file.ExtendedOpenOption");
        for (Object value : type.getEnumConstants()) if (((Enum<?>)value).name().equals(name)) return (OpenOption)value;
        throw new UnsupportedOperationException("보호 open option을 찾지 못했습니다.");
    }
    private static FileChannel protectedChannel(Path file) throws Exception {
        return FileChannel.open(file, StandardOpenOption.READ, noShare("NOSHARE_WRITE"), noShare("NOSHARE_DELETE"));
    }
    private static byte[] fixture(String name, boolean multipart) throws Exception {
        Class<?> type = Class.forName("io.rendergrid.server.domain.output.OutputValidatorTest");
        Method method = name.equals("png") ? type.getDeclaredMethod(name) : type.getDeclaredMethod(name, boolean.class);
        method.setAccessible(true);
        return (byte[])(name.equals("png") ? method.invoke(null) : method.invoke(null, multipart));
    }
    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
    private void compare(String name, byte[] bytes, String expectedFormat) throws Exception {
        assertTrue(bytes.length<=1024,"소형 parser fixture 상한");
        Path file = Files.write(directory.resolve(name+".bin"), bytes);
        Outcome before = baselineMethod == null ? outcome(() -> outputFileValidator.validate(file))
                : outcome(() -> (String)baselineMethod.invoke(baselineValidator, file));
        Outcome path = outcome(() -> outputFileValidator.validate(file));
        Outcome channel;
        try (FileChannel opened = protectedChannel(file)) {
            opened.position(3);
            channel = outcome(() -> outputFileValidator.validateChannel(opened));
            assertTrue(opened.isOpen()); assertEquals(3, opened.position());
        }
        assertEquals(before, path, name+": 기존 Path 의미");
        assertEquals(path, channel, name+": cursor 의미");
        assertEquals(expectedFormat, path.format(), name);
        OutputValidator serverValidator = new OutputValidator();
        String serverCode = null;
        if (expectedFormat == null) {
            assertEquals(InvalidOutputFormatException.class.getName(), path.exceptionType());
            BusinessException denied = assertThrows(BusinessException.class, () -> serverValidator.validate(file));
            assertEquals("OUTPUT_INVALID", denied.getErrorCode().getCode());
            assertEquals(422, denied.getErrorCode().getStatus().value());
            serverCode = denied.getErrorCode().getCode();
        } else assertEquals(expectedFormat, serverValidator.validate(file));
        assertArrayEquals(bytes, Files.readAllBytes(file));
        Map<String,Object> row = new LinkedHashMap<>();
        row.put("case",name); row.put("bytes",bytes.length); row.put("sha256",sha(bytes));
        row.put("format",path.format()); row.put("exceptionType",path.exceptionType()); row.put("causeType",path.causeType());
        row.put("serverPathErrorCode",serverCode); row.put("baselineCompared",baselineMethod!=null); row.put("status","PASS");
        evidence.add(row);
    }
    private static byte[] changedInt(byte[] original, int offset, int value) {
        byte[] bytes = original.clone(); ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(offset,value); return bytes;
    }
    private static byte[] changedLong(byte[] original, int offset, long value) {
        byte[] bytes = original.clone(); ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putLong(offset,value); return bytes;
    }
    private static int attribute(byte[] bytes, String name) {
        byte[] token = (name+'\0').getBytes(StandardCharsets.US_ASCII);
        for (int i=8;i<bytes.length-token.length;i++) {
            if (Arrays.equals(token,Arrays.copyOfRange(bytes,i,i+token.length))) {
                int end=i+token.length; while(bytes[end]!=0)end++; return end+5;
            }
        }
        throw new AssertionError("기존 fixture의 속성을 찾지 못했습니다.");
    }
    private static byte[] twoChunks(byte[] original) throws Exception {
        int table = original.length-20;
        byte[] header = Arrays.copyOf(original, table);
        ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).putInt(attribute(header,"dataWindow")+12,1);
        ByteArrayOutputStream out = new ByteArrayOutputStream(); out.write(header);
        out.write(ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putLong(table+16L).putLong(table+28L).array());
        byte[] first = Arrays.copyOfRange(original,table+8,original.length);
        out.write(first); out.write(changedInt(first,0,1)); return out.toByteArray();
    }

    @Test void parser_matrix_matches_path_and_protected_channel() throws Exception {
        byte[] png=fixture("png",false);
        compare("png-valid",png,"PNG"); compare("empty",new byte[0],null);
        compare("png-signature-only",Arrays.copyOf(png,8),null);
        compare("png-eof-with-cause",Arrays.copyOf(png,9),null);
        compare("png-truncated",Arrays.copyOf(png,png.length-1),null);
        byte[] badCrc=png.clone(); badCrc[badCrc.length-1]^=1; compare("png-bad-crc",badCrc,null);
        compare("png-no-iend",Arrays.copyOf(png,png.length-12),null);
        compare("png-trailing",Arrays.copyOf(png,png.length+1),null);
        byte[] oversized=png.clone(); ByteBuffer.wrap(oversized).putInt(8,Integer.MAX_VALUE); compare("png-length-overflow",oversized,null);
        byte[] depth=png.clone(); depth[24]=3; compare("png-invalid-depth",depth,null);
        for(boolean multipart:new boolean[]{false,true}) {
            byte[] exr=fixture("exr",multipart); String prefix=multipart?"multipart":"scanline";
            int table=exr.length-(multipart?24:20);
            compare(prefix+"-valid",exr,"EXR"); compare(prefix+"-truncated",Arrays.copyOf(exr,exr.length-1),null);
            compare(prefix+"-bad-magic",changedInt(exr,0,0),null);
            compare(prefix+"-bad-version",changedInt(exr,4,3),null);
            compare(prefix+"-bad-offset",changedLong(exr,table,exr.length+100L),null);
            compare(prefix+"-offset-overflow",changedLong(exr,table,Long.MAX_VALUE),null);
            int chunk=table+8;
            compare(prefix+"-negative-chunk",changedInt(exr,chunk+(multipart?8:4),-1),null);
            byte[] compression=exr.clone(); compression[attribute(exr,"compression")]=(byte)255;
            compare(prefix+"-bad-compression",compression,null);
            int sizeField=attribute(exr,"channels")-4;
            compare(prefix+"-attribute-overflow",changedInt(exr,sizeField,Integer.MAX_VALUE),null);
            compare(prefix+"-wrong-y",changedInt(exr,chunk+(multipart?4:0),7),null);
        }
        byte[] two=twoChunks(fixture("exr",false)); int table=two.length-40;
        compare("two-chunks-valid",two,"EXR");
        byte[] reordered=two.clone();
        System.arraycopy(two,table+28,reordered,table+16,12); System.arraycopy(two,table+16,reordered,table+28,12);
        ByteBuffer.wrap(reordered).order(ByteOrder.LITTLE_ENDIAN).putLong(table,table+28L).putLong(table+8,table+16L);
        compare("physical-chunks-reordered-valid",reordered,"EXR");
        compare("chunk-table-wrong-order",changedLong(changedLong(two,table,table+28L),table+8,table+16L),null);
        compare("chunk-overlap",changedInt(two,table+20,8),null);
        byte[] gap=new byte[two.length+1]; System.arraycopy(two,0,gap,0,table+28);
        System.arraycopy(two,table+28,gap,table+29,12);
        ByteBuffer.wrap(gap).order(ByteOrder.LITTLE_ENDIAN).putLong(table+8,table+29L);
        compare("chunk-gap",gap,null);
        byte[] dimensions=two.clone(); int window=attribute(two,"dataWindow");
        ByteBuffer.wrap(dimensions).order(ByteOrder.LITTLE_ENDIAN).putInt(window+4,Integer.MIN_VALUE).putInt(window+12,Integer.MAX_VALUE);
        compare("height-table-bound",dimensions,null);
    }

    @Test void primitive_seek_and_eof_match_random_access_file() throws Exception {
        Path file=Files.write(directory.resolve("primitives.bin"),new byte[]{(byte)128,1,2,3,4,5,6,7,8,9,10});
        try(RandomAccessFile baseline=new RandomAccessFile(file.toFile(),"r");FileChannel channel=protectedChannel(file)) {
            ReadOnlyCursor cursor=new FileChannelCursor(channel); channel.position(7);
            assertEquals(baseline.length(),cursor.length()); assertEquals(baseline.readUnsignedByte(),cursor.readUnsignedByte());
            assertEquals(baseline.readInt(),cursor.readInt());
            assertThrows(EOFException.class,baseline::readLong); assertThrows(EOFException.class,cursor::readLong);
            assertEquals(baseline.getFilePointer(),cursor.getFilePointer());
            baseline.seek(0); cursor.seek(0); assertEquals(baseline.readLong(),cursor.readLong());
            baseline.seek(3); cursor.seek(3); byte[] a=new byte[5],b=new byte[5]; baseline.readFully(a,1,3);cursor.readFully(b,1,3);
            assertArrayEquals(a,b); assertEquals(7,channel.position());
            assertThrows(IOException.class,()->baseline.seek(-1));assertThrows(IOException.class,()->cursor.seek(-1));
            assertEquals(baseline.getFilePointer(),cursor.getFilePointer());
            long beyondEnd=baseline.length()+3;baseline.seek(beyondEnd);cursor.seek(beyondEnd);
            assertThrows(EOFException.class,baseline::readUnsignedByte);assertThrows(EOFException.class,cursor::readUnsignedByte);
            assertEquals(baseline.getFilePointer(),cursor.getFilePointer());
        }
        evidence.add(Map.of("case","cursor-primitives-seek-eof","status","PASS"));
    }

    @Test void caller_owns_channel_after_valid_invalid_and_closed_calls() throws Exception {
        Path file=Files.write(directory.resolve("owner.png"),fixture("png",false));
        FileChannel channel=protectedChannel(file);
        try {channel.position(5);assertEquals("PNG",outputFileValidator.validateChannel(channel));assertTrue(channel.isOpen());assertEquals(5,channel.position());}
        finally {channel.close();}
        assertThrows(ClosedChannelException.class,()->outputFileValidator.validateChannel(channel));
        Files.write(file,new byte[9]);
        try(FileChannel invalid=protectedChannel(file)) {
            invalid.position(4);assertThrows(InvalidOutputFormatException.class,()->outputFileValidator.validateChannel(invalid));
            assertTrue(invalid.isOpen());assertEquals(4,invalid.position());
        }
        assertThrows(NullPointerException.class,()->outputFileValidator.validate((Path)null));
        evidence.add(Map.of("case","caller-ownership-and-close","status","PASS"));
    }

    @Test void ordinary_mutable_channel_is_revalidated_without_cache() throws Exception {
        Path file=Files.write(directory.resolve("mutable.png"),fixture("png",false)); byte[] before=Files.readAllBytes(file);
        var time=Files.getLastModifiedTime(file);
        try(FileChannel ordinary=FileChannel.open(file,StandardOpenOption.READ)) {
            assertEquals("PNG",outputFileValidator.validateChannel(ordinary));
            byte[] changed=before.clone();changed[changed.length-1]^=1;Files.write(file,changed);Files.setLastModifiedTime(file,time);
            assertEquals(before.length,Files.size(file));assertEquals(time,Files.getLastModifiedTime(file));
            assertThrows(InvalidOutputFormatException.class,()->outputFileValidator.validateChannel(ordinary));
            assertTrue(ordinary.isOpen());
        }
        evidence.add(Map.of("case","ordinary-channel-same-size-mtime-mutation","status","PASS","protectedChannel",false));
    }

    private static String json(Object value) {
        if(value==null||value instanceof Number||value instanceof Boolean)return String.valueOf(value);
        if(value instanceof Map<?,?> map){List<String> fields=new ArrayList<>();map.forEach((k,v)->fields.add(json(k.toString())+":"+json(v)));return "{"+String.join(",",fields)+"}";}
        if(value instanceof List<?> list)return "["+String.join(",",list.stream().map(OutputFileValidatorCursorTest::json).toList())+"]";
        return "\""+value.toString().replace("\\","\\\\").replace("\"","\\\"")+"\"";
    }
    private static void existing(Path root,String typeName,List<String> methods) throws Exception {
        Class<?> type=Class.forName(typeName);var constructor=type.getDeclaredConstructor();constructor.setAccessible(true);
        for(String name:methods){Object instance=constructor.newInstance();var field=type.getDeclaredField("directory");field.setAccessible(true);
            field.set(instance,Files.createDirectory(root.resolve("old-"+evidence.size())));Method method=type.getDeclaredMethod(name);method.setAccessible(true);method.invoke(instance);
            evidence.add(Map.of("case",type.getSimpleName()+"."+name,"status","PASS","existingMethod",true));}
    }
    public static void main(String[] args) throws Exception {
        Path root=Path.of(args[0]).toRealPath();
        if(!Files.readString(root.resolve(".cursor-owned")).equals(args[1]))throw new IOException("소유 표식이 다릅니다.");
        long deadline=System.nanoTime()+5_000_000_000L;
        while(!Files.exists(root.resolve("permit"))){if(System.nanoTime()>deadline)throw new IOException("소유 permit 대기 초과입니다.");Thread.sleep(5);}
        ImageIO.setUseCache(false);
        Map<String,Object> result=new LinkedHashMap<>();result.put("cases",evidence);
        try(URLClassLoader loader=new URLClassLoader(new URL[]{Path.of(args[2]).toUri().toURL()},ClassLoader.getPlatformClassLoader())){
            Class<?> type=loader.loadClass(OutputFileValidator.class.getName());baselineValidator=type.getConstructor().newInstance();baselineMethod=type.getMethod("validate",Path.class);
            result.put("vendor",System.getProperty("java.vendor"));result.put("version",System.getProperty("java.runtime.version"));
            result.put("provider",root.getFileSystem().provider().getClass().getName());result.put("filesystem",Files.getFileStore(root).type());
            result.put("javaHomeMatches",Path.of(System.getProperty("java.home")).toRealPath().equals(Path.of(args[3]).toRealPath()));
            if(!"Eclipse Adoptium".equals(result.get("vendor"))||!"21.0.11+10-LTS".equals(result.get("version"))||!"NTFS".equals(result.get("filesystem"))||!"sun.nio.fs.WindowsFileSystemProvider".equals(result.get("provider"))||!Boolean.TRUE.equals(result.get("javaHomeMatches")))throw new IOException("승인된 runtime이 아닙니다.");
            OutputFileValidatorCursorTest test=new OutputFileValidatorCursorTest();test.directory=Files.createDirectory(root.resolve("new-tests"));
            test.parser_matrix_matches_path_and_protected_channel();test.primitive_seek_and_eof_match_random_access_file();
            test.caller_owns_channel_after_valid_invalid_and_closed_calls();test.ordinary_mutable_channel_is_revalidated_without_cache();
            existing(root,"io.rendergrid.server.domain.output.OutputValidatorTest",List.of("validatesPngAndRejectsEmptySignatureOnlyTruncatedAndBadCrc","validatesScanlineAndMultipartExrAndRejectsMissingBlocksAndCorruptOffsets","sharedValidatorKeepsServerBusinessCodeAndEofCauseWhileIoStillPropagates","interruptedUploadKeepsOriginalCauseAndRemovesPartialFile"));
            existing(root,"io.rendergrid.worker.LocalResultValidatorTest",List.of("validatesPngAndScanlineAndMultipartExrWithoutChangingBytes","rejectsCorruptFileAndPreservesValidationCause"));
            result.put("status","PASS");
        }catch(Throwable failure){result.put("status","FAIL");result.put("failureType",failure.getClass().getSimpleName());failure.printStackTrace();}
        Path staged=root.resolve("parity.tmp");Files.writeString(staged,json(result));Files.move(staged,root.resolve("parity.json"),StandardCopyOption.ATOMIC_MOVE);
        if(!"PASS".equals(result.get("status")))System.exit(1);
    }
}
