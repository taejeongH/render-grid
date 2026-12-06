import com.sun.nio.file.ExtendedOpenOption;
import io.rendergrid.validation.InvalidOutputFormatException;
import io.rendergrid.validation.OutputFileValidator;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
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
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.imageio.ImageIO;

/** 자기 소유 파일에서 공유 channel 수명만 관측하는 TEST 모델이다. */
public final class ChannelLifetimeTest {
    private static final AtomicInteger opens = new AtomicInteger();
    private static final List<Map<String,Object>> cases = new ArrayList<>();
    private static final OutputFileValidator validator = new OutputFileValidator();
    @FunctionalInterface interface Action { void run() throws Exception; }
    @FunctionalInterface interface BeforeRead { void run() throws InterruptedException; }

    static final class Source implements AutoCloseable {
        final FileChannel channel;
        final AtomicLong delegateCalls = new AtomicLong(), returnedBytes = new AtomicLong();
        volatile boolean invalidated;
        volatile String reason;
        Source(Path file) throws IOException {
            channel=FileChannel.open(file,StandardOpenOption.READ,ExtendedOpenOption.NOSHARE_WRITE,ExtendedOpenOption.NOSHARE_DELETE);
            opens.incrementAndGet();
        }
        void active() throws IOException {
            if(!channel.isOpen())throw new ClosedChannelException();
            if(invalidated)throw new IOException("TEST source가 보류되어 재사용할 수 없습니다.");
        }
        void invalidate(String reason){invalidated=true;this.reason=reason;}
        View range(long offset,long count)throws IOException{
            active();long size=channel.size();
            if(offset<0||count<1||offset>size||count>size-offset)throw new IOException("TEST 범위가 다릅니다.");
            return new View(this,offset,count,null);
        }
        String validate()throws IOException{active();return validator.validateChannel(channel);}
        Map<String,Object> state(){
            Map<String,Object> result=new LinkedHashMap<>();result.put("channelOpen",channel.isOpen());
            result.put("modelValid",channel.isOpen()&&!invalidated);result.put("invalidationReason",reason);
            result.put("delegateCalls",delegateCalls.get());result.put("returnedViewBytes",returnedBytes.get());
            result.put("dispositionModel",invalidated||!channel.isOpen()?"HELD_MODEL":"ACTIVE_MODEL");return result;
        }
        public void close()throws IOException{invalidate("PARENT_CLOSED");channel.close();}
    }
    static final class View extends InputStream {
        final Source source;
        final long count;
        final BeforeRead before;
        final MessageDigest digest;
        long position,remaining,readBytes;
        boolean closed,cancelled,eof;
        String failureType,completedDigest;
        View(Source source,long offset,long count,BeforeRead before)throws IOException{
            this.source=source;this.position=offset;this.count=count;this.remaining=count;this.before=before;
            try{digest=MessageDigest.getInstance("SHA-256");}catch(Exception failure){throw new IOException("TEST digest를 만들 수 없습니다.",failure);}
        }
        public int read()throws IOException{byte[] one=new byte[1];return read(one,0,1)<0?-1:one[0]&255;}
        public int read(byte[] bytes,int offset,int length)throws IOException{
            Objects.checkFromIndexSize(offset,length,bytes.length);
            if(closed)throw new IOException("닫힌 TEST view입니다.");
            try{
                source.active();if(length==0)return 0;
                if(remaining==0){if(!eof){eof=true;completedDigest=HexFormat.of().formatHex(digest.digest());}return -1;}
                if(before!=null)before.run();
                source.delegateCalls.incrementAndGet();
                int n=source.channel.read(ByteBuffer.wrap(bytes,offset,(int)Math.min(length,remaining)),position);
                if(n<0)throw new EOFException();
                if(n==0)throw new IOException("TEST read가 진행하지 못했습니다.");
                digest.update(bytes,offset,n);position+=n;remaining-=n;readBytes+=n;source.returnedBytes.addAndGet(n);return n;
            }catch(InterruptedException failure){Thread.currentThread().interrupt();failureType=failure.getClass().getSimpleName();source.invalidate(failureType);throw new IOException("TEST gate가 중단됐습니다.",failure);}
            catch(IOException failure){failureType=failure.getClass().getSimpleName();source.invalidate(failureType);throw failure;}
        }
        String completionClaim()throws IOException{
            source.active();
            if(cancelled||failureType!=null||!eof||remaining!=0||readBytes!=count||completedDigest==null)throw new IOException("TEST 완료 근거가 없습니다.");
            return completedDigest;
        }
        Map<String,Object> state(){Map<String,Object> result=new LinkedHashMap<>();result.put("readBytes",readBytes);result.put("remaining",remaining);
            result.put("eofObserved",eof);result.put("cancelled",cancelled);result.put("failureType",failureType);return result;}
        public void close(){closed=true;if(!eof)cancelled=true;}
    }
    static void check(boolean value){if(!value)throw new AssertionError("TEST 수명/byte 조건이 다릅니다.");}
    static String denied(Action action)throws Exception{try{action.run();}catch(IOException failure){return failure.getClass().getSimpleName();}throw new AssertionError("예상한 TEST 거부가 없습니다.");}
    static String sha(byte[] bytes)throws Exception{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
    static void add(String name,Map<String,Object> details){Map<String,Object> row=new LinkedHashMap<>(details);row.put("case",name);row.put("status","PASS_NARROW");cases.add(row);}
    static void parserCases(Path root,byte[] png)throws Exception{
        Class<?> fixture=Class.forName("io.rendergrid.worker.OutputFormatFixture");Method exr=fixture.getDeclaredMethod("exr",boolean.class);exr.setAccessible(true);
        byte[] bad=png.clone();bad[bad.length-1]^=1;
        List<byte[]> inputs=List.of(png,bad,(byte[])exr.invoke(null,false),(byte[])exr.invoke(null,true));
        for(int i=0;i<inputs.size();i++){
            byte[] bytes=inputs.get(i);Path file=Files.write(root.resolve("parser-"+i+".bin"),bytes);
            try(Source source=new Source(file)){
                source.channel.position(2);String outcome;
                if(i==1){try{source.validate();throw new AssertionError("손상 PNG를 허용했습니다.");}catch(InvalidOutputFormatException expected){outcome=expected.getClass().getSimpleName();source.invalidate("FORMAT_INVALID_MODEL");}}
                else{outcome=source.validate();check(outcome.equals(i==0?"PNG":"EXR"));}
                check(source.channel.isOpen()&&source.channel.position()==2);
                add("parser-"+i,Map.of("bytes",bytes.length,"sha256",sha(bytes),"outcome",outcome,"callerChannelOpen",true,"callerPosition",2));
            }
        }
    }
    static void independent(Path file,byte[] png)throws Exception{
        try(Source source=new Source(file)){
            check(source.validate().equals("PNG"));source.channel.position(1);
            View first=source.range(0,2),second=source.range(1,2);
            check(first.read()==(png[0]&255));check(Arrays.equals(second.readAllBytes(),Arrays.copyOfRange(png,1,3)));
            check(Arrays.equals(first.readAllBytes(),Arrays.copyOfRange(png,1,2)));
            check(first.completionClaim().equals(sha(Arrays.copyOfRange(png,0,2))));
            var pool=Executors.newFixedThreadPool(2);
            try{
                CountDownLatch ready=new CountDownLatch(2),release=new CountDownLatch(1);
                var a=pool.submit(()->{ready.countDown();check(release.await(5,TimeUnit.SECONDS));try(View v=source.range(0,3)){return v.readAllBytes();}});
                var b=pool.submit(()->{ready.countDown();check(release.await(5,TimeUnit.SECONDS));try(View v=source.range(3,3)){return v.readAllBytes();}});
                check(ready.await(5,TimeUnit.SECONDS));release.countDown();
                check(Arrays.equals(a.get(5,TimeUnit.SECONDS),Arrays.copyOfRange(png,0,3)));check(Arrays.equals(b.get(5,TimeUnit.SECONDS),Arrays.copyOfRange(png,3,6)));
            }finally{pool.shutdownNow();check(pool.awaitTermination(5,TimeUnit.SECONDS));}
            check(source.channel.position()==1);add("independent-interleaved-parallel",Map.of("first",first.state(),"second",second.state(),"source",source.state()));
        }
    }
    static void cancellation(Path file,byte[] png)throws Exception{
        try(Source source=new Source(file)){
            check(source.validate().equals("PNG"));View cancelled=source.range(0,3);check(cancelled.read()==(png[0]&255));cancelled.close();
            denied(cancelled::read);denied(cancelled::completionClaim);
            View exact=source.range(0,3);check(exact.read(new byte[3])==3);denied(exact::completionClaim);exact.close();denied(exact::completionClaim);
            View fresh=source.range(0,3);check(Arrays.equals(fresh.readAllBytes(),Arrays.copyOf(png,3)));String digest=fresh.completionClaim();fresh.close();
            try(View replay=source.range(0,3)){check(Arrays.equals(replay.readAllBytes(),Arrays.copyOf(png,3)));check(replay.completionClaim().equals(digest));}
            check(source.channel.isOpen()&&!source.invalidated);
            add("consumer-close-fresh-stream-eof",Map.of("cancelledView",cancelled.state(),"exactCountWithoutEof",exact.state(),"fresh",fresh.state(),"source",source.state(),"serverAckCalls",0));
        }
    }
    static void parentClose(Path file)throws Exception{
        try(Source source=new Source(file)){
            check(source.validate().equals("PNG"));View outstanding=source.range(0,3);outstanding.read();source.close();
            String read=denied(outstanding::read),fresh=denied(()->source.range(0,1));
            String parser=denied(()->validator.validateChannel(source.channel));denied(outstanding::completionClaim);
            check(read.equals("ClosedChannelException")&&fresh.equals(read)&&parser.equals(read));
            add("parent-close-outstanding",Map.of("view",outstanding.state(),"readException",read,"newViewException",fresh,"parserException",parser,"source",source.state()));
        }
    }
    static void closeGate(Path file)throws Exception{
        try(Source source=new Source(file)){
            check(source.validate().equals("PNG"));CountDownLatch boundary=new CountDownLatch(1),release=new CountDownLatch(1);
            View view=new View(source,0,3,()->{boundary.countDown();check(release.await(5,TimeUnit.SECONDS));});
            var pool=Executors.newSingleThreadExecutor();
            try{
                var read=pool.submit(()->denied(view::read));check(boundary.await(5,TimeUnit.SECONDS));check(source.delegateCalls.get()==0);
                source.close();release.countDown();String type=read.get(5,TimeUnit.SECONDS);check(type.equals("ClosedChannelException"));
                add("close-before-delegate-gate",Map.of("gatePhase","BEFORE_FILECHANNEL_READ","nativeBlockObserved",false,"exceptionType",type,"view",view.state(),"source",source.state()));
            }finally{release.countDown();pool.shutdownNow();check(pool.awaitTermination(5,TimeUnit.SECONDS));}
        }
    }
    static void interruptEntry(Path file)throws Exception{
        try(Source source=new Source(file)){
            check(source.validate().equals("PNG"));View completed=source.range(0,3);completed.readAllBytes();completed.completionClaim();
            View interrupted=source.range(0,3);int openedBefore=opens.get();var pool=Executors.newSingleThreadExecutor();
            String type;
            try{
                var response=pool.submit(()->{
                    Thread.currentThread().interrupt();boolean before=Thread.currentThread().isInterrupted();
                    try{String caught=denied(interrupted::read);return Map.of("exceptionType",caught,"interruptedBeforeRead",before,"interruptedAfterRead",Thread.currentThread().isInterrupted());}
                    finally{Thread.interrupted();}
                });
                var value=response.get(5,TimeUnit.SECONDS);type=(String)value.get("exceptionType");check(type.equals(ClosedByInterruptException.class.getSimpleName()));
                check(!source.channel.isOpen());
                String peer=denied(completed::read),claim=denied(completed::completionClaim),retry=denied(()->source.range(0,3));
                String parser=denied(()->validator.validateChannel(source.channel));check(opens.get()==openedBefore);
                check(peer.equals("ClosedChannelException")&&retry.equals(peer)&&parser.equals(peer)&&claim.equals(peer));
                add("preinterrupted-real-read-entry",Map.of("thread",value,"nativeBlockObserved",false,"newSourceOpensAfterFailure",0,
                    "peerException",peer,"claimException",claim,"parserRetryException",parser,"view",interrupted.state(),"source",source.state()));
            }finally{pool.shutdownNow();check(pool.awaitTermination(5,TimeUnit.SECONDS));}
        }
    }
    static void prematureEof(Path file,byte[] png)throws Exception{
        try(Source source=new Source(file)){
            check(source.validate().equals("PNG"));
            // 정규 range는 초과를 거부한다. 이 생성은 잘못된 기대 길이의 시험용 fault에만 한정한다.
            View fault=new View(source,0,png.length+1L,null);String type=denied(fault::readAllBytes);check(type.equals("EOFException"));
            check(fault.remaining==1&&fault.readBytes==png.length&&!fault.eof&&source.channel.isOpen()&&source.invalidated);
            denied(fault::completionClaim);denied(()->source.range(0,1));denied(source::validate);
            String formatOnly=validator.validateChannel(source.channel);check(formatOnly.equals("PNG"));
            add("premature-eof-declared-length-fault",Map.of("faultKind","MODEL_EXPECTED_LENGTH_PLUS_ONE","exceptionType",type,
                "view",fault.state(),"source",source.state(),"rawFormatWithoutOwnerGuard",formatOnly,"completionAllowed",false));
        }
    }
    static String json(Object value){
        if(value==null||value instanceof Number||value instanceof Boolean)return String.valueOf(value);
        if(value instanceof Map<?,?> map){List<String> fields=new ArrayList<>();map.forEach((k,v)->fields.add(json(k.toString())+":"+json(v)));return "{"+String.join(",",fields)+"}";}
        if(value instanceof List<?> list)return "["+String.join(",",list.stream().map(ChannelLifetimeTest::json).toList())+"]";
        return "\""+value.toString().replace("\\","\\\\").replace("\"","\\\"")+"\"";
    }
    static void await(Path file)throws Exception{long deadline=System.nanoTime()+5_000_000_000L;while(!Files.exists(file)){if(System.nanoTime()>deadline)throw new IOException("소유 permit 대기 초과입니다.");Thread.sleep(5);}}
    public static void main(String[] args)throws Exception{
        Path root=Path.of(args[0]).toRealPath();if(!Files.readString(root.resolve(".lifetime-owned")).equals(args[1]))throw new IOException("소유 표식이 다릅니다.");
        await(root.resolve("permit"));ImageIO.setUseCache(false);Map<String,Object> result=new LinkedHashMap<>();result.put("cases",cases);
        try{
            result.put("vendor",System.getProperty("java.vendor"));result.put("version",System.getProperty("java.runtime.version"));result.put("provider",root.getFileSystem().provider().getClass().getName());
            result.put("filesystem",Files.getFileStore(root).type());result.put("javaHomeMatches",Path.of(System.getProperty("java.home")).toRealPath().equals(Path.of(args[2]).toRealPath()));
            check(result.get("vendor").equals("Eclipse Adoptium")&&result.get("version").equals("21.0.11+10-LTS")&&result.get("filesystem").equals("NTFS")&&result.get("provider").equals("sun.nio.fs.WindowsFileSystemProvider")&&Boolean.TRUE.equals(result.get("javaHomeMatches")));
            ByteArrayOutputStream out=new ByteArrayOutputStream();check(ImageIO.write(new BufferedImage(2,3,BufferedImage.TYPE_INT_ARGB),"PNG",out));byte[] png=out.toByteArray();
            check(png.length>=3&&png.length<=65536);Path file=Files.write(root.resolve("valid.png"),png);
            result.put("pngBytes",png.length);result.put("pngSha256",sha(png));
            parserCases(root,png);independent(file,png);cancellation(file,png);parentClose(file);closeGate(file);interruptEntry(file);prematureEof(file,png);
            cases.add(Map.of("case","native-blocked-read-interrupt-or-close","status","NOT_REPRODUCED","nativeBlockObserved",false,"reason","ONLY_READ_ENTRY_AND_BEFORE_DELEGATE_BOUNDARIES_CONTROLLED"));
            cases.add(Map.of("case","actual-http-publisher-cancel","status","NOT_TESTED","networkRequests",0));
            result.put("sourceOpenCount",opens.get());result.put("status","PASS_NARROW_ONLY");
        }catch(Throwable failure){result.put("status","FAIL");result.put("failureType",failure.getClass().getSimpleName());failure.printStackTrace();}
        Path staged=root.resolve("lifetime.tmp");Files.writeString(staged,json(result));Files.move(staged,root.resolve("lifetime.json"),StandardCopyOption.ATOMIC_MOVE);
        if(!"PASS_NARROW_ONLY".equals(result.get("status")))System.exit(1);
    }
}
