import com.sun.net.httpserver.HttpServer;
import com.sun.nio.file.ExtendedOpenOption;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** 자기 loopback HTTP와 공유 channel의 수명만 관측한다. 제품 전송·ACK 모델이 아니다. */
public final class HttpChannelLifetimeTest {
    static final int OFFSET=37, COUNT=32768, PREFIX=512;
    static final AtomicLong logicalBytes=new AtomicLong(), sequence=new AtomicLong();
    static final AtomicInteger opens=new AtomicInteger(), requests=new AtomicInteger();
    static final List<Map<String,Object>> events=new CopyOnWriteArrayList<>(), rows=new ArrayList<>();
    static void check(boolean condition){if(!condition)throw new AssertionError("HTTP 수명 TEST 조건이 다릅니다.");}
    static void await(CountDownLatch latch)throws InterruptedException{check(latch.await(5,TimeUnit.SECONDS));}
    static void event(String kind,String actor){events.add(Map.of("sequence",sequence.incrementAndGet(),"kind",kind,"actor",actor));check(events.size()<128);}
    static String hash(byte[] bytes)throws Exception{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
    @FunctionalInterface interface Action{void run()throws Exception;}
    static String denied(Action action)throws Exception{try{action.run();}catch(IOException failure){return failure.getClass().getSimpleName();}throw new AssertionError("TEST 거부가 없습니다.");}

    static final class Gate {
        final CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1),exited=new CountDownLatch(1);
    }
    static final class Source implements AutoCloseable {
        final FileChannel channel;
        final AtomicReference<String> firstFailure=new AtomicReference<>();
        Source(Path file)throws IOException{
            channel=FileChannel.open(file,StandardOpenOption.READ,ExtendedOpenOption.NOSHARE_WRITE,ExtendedOpenOption.NOSHARE_DELETE);opens.incrementAndGet();
        }
        void active()throws IOException{
            if(!channel.isOpen())throw new ClosedChannelException();
            if(firstFailure.get()!=null)throw new IOException("TEST source가 무효화됐습니다.");
        }
        void invalidate(String reason){firstFailure.compareAndSet(null,reason);}
        View view(String name,Gate gate)throws IOException{active();check(channel.size()>=OFFSET+COUNT);return new View(this,name,gate);}
        Map<String,Object> state(){Map<String,Object> value=new LinkedHashMap<>();value.put("channelOpen",channel.isOpen());value.put("firstFailure",firstFailure.get());value.put("valid",channel.isOpen()&&firstFailure.get()==null);return value;}
        public void close()throws IOException{invalidate("OWNER_CLOSE");channel.close();}
    }
    static final class View extends InputStream {
        final Source source;final String name;final Gate gate;final MessageDigest digest;
        final CountDownLatch closedSignal=new CountDownLatch(1);
        volatile boolean closed,eof;volatile String failure;volatile long returned;
        volatile String completedHash;long remaining=COUNT,position=OFFSET;
        View(Source source,String name,Gate gate)throws IOException{
            this.source=source;this.name=name;this.gate=gate;
            try{digest=MessageDigest.getInstance("SHA-256");}catch(Exception cause){throw new IOException("TEST digest 생성 실패입니다.",cause);}
        }
        public int read()throws IOException{byte[] one=new byte[1];return read(one,0,1)<0?-1:one[0]&255;}
        public synchronized int read(byte[] bytes,int offset,int length)throws IOException{
            Objects.checkFromIndexSize(offset,length,bytes.length);
            if(closed)throw new IOException("닫힌 TEST view입니다.");
            try{
                source.active();if(length==0)return 0;
                if(remaining==0){if(!eof){completedHash=HexFormat.of().formatHex(digest.digest());eof=true;event("EOF",name);}return -1;}
                // latch는 native read 이전이며 block된 파일 I/O라고 해석하지 않는다.
                if(gate!=null&&returned==PREFIX){gate.entered.countDown();try{await(gate.release);}finally{gate.exited.countDown();}}
                if(closed)throw new IOException("소비 취소된 TEST view입니다.");
                int limit=(int)Math.min(length,Math.min(remaining,PREFIX));
                int count=source.channel.read(ByteBuffer.wrap(bytes,offset,limit),position);
                if(count<=0)throw new IOException("TEST 원본 range가 끝나거나 진행하지 못했습니다.");
                digest.update(bytes,offset,count);returned+=count;position+=count;remaining-=count;
                check(logicalBytes.addAndGet(count)<=16*1024*1024);return count;
            }catch(InterruptedException cause){Thread.currentThread().interrupt();failure=cause.getClass().getSimpleName();source.invalidate(failure);throw new IOException("TEST read gate가 중단됐습니다.",cause);}
            catch(IOException cause){failure=cause.getClass().getSimpleName();source.invalidate(failure);throw cause;}
        }
        synchronized String claim()throws IOException{source.active();if(!eof||remaining!=0||returned!=COUNT||failure!=null)throw new IOException("TEST 완료 근거가 없습니다.");return completedHash;}
        public synchronized void close(){if(!closed){closed=true;event("STREAM_CLOSE",name);closedSignal.countDown();}}
        synchronized Map<String,Object> state(){Map<String,Object> value=new LinkedHashMap<>();value.put("name",name);value.put("returnedBytes",returned);value.put("remaining",remaining);value.put("eof",eof);value.put("closed",closed);value.put("failureType",failure);return value;}
    }
    static final class Trace {
        final int id;final AtomicLong bytes=new AtomicLong();final AtomicInteger buffers=new AtomicInteger(),cancels=new AtomicInteger();
        volatile boolean complete;volatile String error;
        Trace(int id){this.id=id;}
        Map<String,Object> state(){Map<String,Object> value=new LinkedHashMap<>();value.put("subscription",id);value.put("onNextBytes",bytes.get());value.put("onNextBuffers",buffers.get());value.put("cancelCalls",cancels.get());value.put("onComplete",complete);value.put("onErrorType",error);return value;}
    }
    static final class Publisher implements HttpRequest.BodyPublisher,AutoCloseable {
        final Source source;final String name;final Gate firstGate;
        final List<View> views=new CopyOnWriteArrayList<>();final List<Trace> traces=new CopyOnWriteArrayList<>();
        final HttpRequest.BodyPublisher delegate;
        Publisher(Source source,String name,Gate gate){
            this.source=source;this.name=name;firstGate=gate;
            delegate=HttpRequest.BodyPublishers.fromPublisher(HttpRequest.BodyPublishers.ofInputStream(()->{
                try{View view=source.view(name+"-"+(views.size()+1),views.isEmpty()?firstGate:null);views.add(view);event("SUPPLIER",view.name);return view;}
                catch(IOException failure){throw new UncheckedIOException(failure);}
            }),COUNT);
        }
        public long contentLength(){return delegate.contentLength();}
        public void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber){
            Trace trace=new Trace(traces.size()+1);traces.add(trace);event("SUBSCRIBE",name);
            delegate.subscribe(new Flow.Subscriber<ByteBuffer>(){
                public void onSubscribe(Flow.Subscription subscription){subscriber.onSubscribe(new Flow.Subscription(){
                    public void request(long count){subscription.request(count);}
                    public void cancel(){trace.cancels.incrementAndGet();event("SUBSCRIPTION_CANCEL",name);subscription.cancel();}
                });}
                public void onNext(ByteBuffer bytes){trace.bytes.addAndGet(bytes.remaining());trace.buffers.incrementAndGet();subscriber.onNext(bytes);}
                public void onError(Throwable failure){trace.error=failure.getClass().getSimpleName();event("ON_ERROR",name);subscriber.onError(failure);}
                public void onComplete(){trace.complete=true;event("ON_COMPLETE",name);subscriber.onComplete();}
            });
        }
        Map<String,Object> state(){return Map.of("supplierCalls",views.size(),"views",views.stream().map(View::state).toList(),"subscriptions",traces.stream().map(Trace::state).toList());}
        public void close(){if(firstGate!=null)firstGate.release.countDown();views.forEach(View::close);}
    }
    static HttpRequest request(int port,String path,Publisher publisher){
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(Duration.ofSeconds(5)).PUT(publisher).build();
    }
    static void add(String name,Map<String,Object> details){Map<String,Object> value=new LinkedHashMap<>(details);value.put("case",name);value.put("status","PASS_NARROW");rows.add(value);}

    static void run(Path root,Map<String,Object> result)throws Exception{
        byte[] fixture=new byte[65536];for(int i=0;i<fixture.length;i++)fixture[i]=(byte)(i*31+7);
        Path file=Files.write(root.resolve("http-owned.bin"),fixture);String expected=hash(Arrays.copyOfRange(fixture,OFFSET,OFFSET+COUNT));
        result.put("fixtureKind","SYNTHETIC_BINARY_NOT_RENDER_OUTPUT");result.put("fixtureBytes",fixture.length);result.put("fixtureSha256",hash(fixture));result.put("rangeSha256",expected);result.put("offset",OFFSET);result.put("count",COUNT);
        CountDownLatch prefixReceived=new CountDownLatch(1),serverRelease=new CountDownLatch(1),serverDone=new CountDownLatch(1);
        AtomicLong serverBytes=new AtomicLong();AtomicReference<String> handlerFailure=new AtomicReference<>();
        List<Map<String,Object>> serverRecords=new CopyOnWriteArrayList<>();result.put("serverRecords",serverRecords);
        var serverPool=Executors.newFixedThreadPool(2);var clientPool=Executors.newFixedThreadPool(2);
        HttpServer server=null;
        try{
            server=HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"),0),0);server.setExecutor(serverPool);
            server.createContext("/",exchange->{
                String path=exchange.getRequestURI().getPath();int number=requests.incrementAndGet();
                try(exchange){
                    check(number<=4&&exchange.getRemoteAddress().getAddress().isLoopbackAddress());
                    if(path.equals("/cancel")){
                        byte[] prefix=exchange.getRequestBody().readNBytes(PREFIX);check(prefix.length==PREFIX);serverBytes.addAndGet(prefix.length);
                        serverRecords.add(Map.of("route","CANCEL","bodyReadBytes",prefix.length,"responseStatus","NOT_SENT"));event("SERVER_PREFIX","CANCEL");prefixReceived.countDown();
                        await(serverRelease);return;
                    }
                    check(path.equals("/accept"));byte[] body=exchange.getRequestBody().readNBytes(COUNT+1);check(body.length==COUNT);serverBytes.addAndGet(body.length);
                    String actual=hash(body);check(actual.equals(expected));byte[] response=actual.getBytes(StandardCharsets.US_ASCII);
                    exchange.sendResponseHeaders(200,response.length);exchange.getResponseBody().write(response);
                    serverRecords.add(Map.of("route","ACCEPT","bodyReadBytes",body.length,"sha256",actual,"responseStatus",200));
                }catch(Throwable failure){handlerFailure.compareAndSet(null,failure.getClass().getSimpleName());}
                finally{if(path.equals("/cancel"))serverDone.countDown();}
            });
            server.start();int port=server.getAddress().getPort();check(port>0&&server.getAddress().getAddress().getHostAddress().equals("127.0.0.1"));
            result.put("listener",Map.of("bind","127.0.0.1","port",port,"ownedInTestJvm",true));
            ProxySelector direct=new ProxySelector(){
                public List<Proxy> select(URI uri){check(uri.getHost().equals("127.0.0.1")&&uri.getPort()==port);return List.of(Proxy.NO_PROXY);}
                public void connectFailed(URI uri,SocketAddress address,IOException failure){throw new UncheckedIOException(failure);}
            };
            try(HttpClient client=HttpClient.newBuilder().executor(clientPool).proxy(direct).version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5)).build();
                Source normalSource=new Source(file);Publisher normal=new Publisher(normalSource,"NORMAL",null);
                Source cancelSource=new Source(file);Publisher cancelled=new Publisher(cancelSource,"CANCEL",new Gate())){
                try{
                result.put("actualHttpAttempted",true);
                for(int attempt=0;attempt<2;attempt++){
                    var response=client.send(request(port,"/accept",normal),HttpResponse.BodyHandlers.ofString());check(response.statusCode()==200&&response.body().equals(expected));
                    View view=normal.views.get(attempt);await(view.closedSignal);check(view.claim().equals(expected)&&normalSource.channel.isOpen());
                }
                check(normal.views.size()==2&&normal.views.get(0)!=normal.views.get(1));
                add("real-http-success-and-explicit-resubscribe",Map.of("httpStatus",200,"attempts",2,"samePublisher",true,"source",normalSource.state(),"publisher",normal.state()));

                var future=client.sendAsync(request(port,"/cancel",cancelled),HttpResponse.BodyHandlers.ofString());
                await(cancelled.firstGate.entered);await(prefixReceived);check(cancelled.views.size()==1&&cancelled.views.get(0).returned==PREFIX);
                event("FUTURE_CANCEL","OWNER");check(future.cancel(true));
                String cancelledType;try{future.join();throw new AssertionError("취소된 future가 성공했습니다.");}catch(CancellationException expectedFailure){cancelledType=expectedFailure.getClass().getSimpleName();}
                cancelled.firstGate.release.countDown();serverRelease.countDown();await(cancelled.firstGate.exited);await(serverDone);
                View partial=cancelled.views.get(0);boolean closedBeforeOwner=partial.closedSignal.await(500,TimeUnit.MILLISECONDS);
                Map<String,Object> partialBeforeOwner=partial.state(),sourceBeforeOwner=cancelSource.state();
                event("OWNER_VIEW_CLOSE",partial.name);partial.close();String partialClaim=denied(partial::claim);
                Map<String,Object> details=new LinkedHashMap<>();details.put("cancelPhase","SERVER_PREFIX_READ_AND_BEFORE_SECOND_FILE_READ");details.put("futureException",cancelledType);
                details.put("streamClosedBeforeOwner",closedBeforeOwner);details.put("closeObservationMillis",500);details.put("viewBeforeOwnerClose",partialBeforeOwner);details.put("sourceBeforeOwnerClose",sourceBeforeOwner);details.put("partialClaimException",partialClaim);
                if(cancelSource.channel.isOpen()&&cancelSource.firstFailure.get()==null){
                    var response=client.send(request(port,"/accept",cancelled),HttpResponse.BodyHandlers.ofString());check(response.statusCode()==200&&response.body().equals(expected));
                    check(cancelled.views.size()==2);View replay=cancelled.views.get(1);await(replay.closedSignal);check(replay.claim().equals(expected));details.put("explicitReplayHttpStatus",response.statusCode());details.put("replayDisposition","EXPLICIT_NEW_REQUEST_SAME_PUBLISHER_AND_SOURCE");
                }else{details.put("explicitReplayHttpStatus","NOT_SENT");details.put("replayDisposition","HELD_MODEL_NO_REOPEN");denied(()->cancelSource.view("DENIED",null));}
                details.put("publisher",cancelled.state());details.put("source",cancelSource.state());add("real-http-partial-future-cancel-and-owner-policy",details);

                View completed=normal.views.get(1),peerView=normalSource.view("OPEN_PEER",null),interrupted=normalSource.view("OWNED_INTERRUPT",null);int before=opens.get();
                var interruptPool=Executors.newSingleThreadExecutor();String first;
                try{first=interruptPool.submit(()->{Thread.currentThread().interrupt();try{return denied(interrupted::read);}finally{Thread.interrupted();}}).get(5,TimeUnit.SECONDS);}
                finally{interruptPool.shutdownNow();check(interruptPool.awaitTermination(5,TimeUnit.SECONDS));}
                check(first.equals(ClosedByInterruptException.class.getSimpleName()));String oldClaim=denied(completed::claim),peer=denied(peerView::read),newView=denied(()->normalSource.view("DENIED",null));
                check(oldClaim.equals("ClosedChannelException")&&peer.equals(oldClaim)&&newView.equals(oldClaim)&&normalSource.firstFailure.get().equals(first)&&opens.get()==before);
                add("real-read-entry-invalidates-old-http-completion-model",Map.of("firstException",first,"firstFailureRetained",normalSource.firstFailure.get(),"oldClaimException",oldClaim,"peerException",peer,"newViewException",newView,"source",normalSource.state(),"sourceReopens",0,"nativeBlockedReadObserved",false));
                }finally{result.put("normalPublisherFinal",normal.state());result.put("cancelPublisherFinal",cancelled.state());result.put("normalSourceBeforeOwnerClose",normalSource.state());result.put("cancelSourceBeforeOwnerClose",cancelSource.state());}
            }
            check(handlerFailure.get()==null);result.put("handlerFailure",handlerFailure.get());result.put("serverRecords",serverRecords);result.put("serverBodyReadBytes",serverBytes.get());result.put("httpRequests",requests.get());
        }finally{
            result.put("httpRequests",requests.get());result.put("serverBodyReadBytes",serverBytes.get());result.put("handlerFailure",handlerFailure.get());
            serverRelease.countDown();if(server!=null)server.stop(0);serverPool.shutdownNow();clientPool.shutdownNow();
            check(serverPool.awaitTermination(5,TimeUnit.SECONDS)&&clientPool.awaitTermination(5,TimeUnit.SECONDS));result.put("listenerStopped",server!=null);result.put("executorsStopped",true);
        }
    }
    static String json(Object value){
        if(value==null||value instanceof Number||value instanceof Boolean)return String.valueOf(value);
        if(value instanceof Map<?,?> map){List<String> fields=new ArrayList<>();map.forEach((key,item)->fields.add(json(key.toString())+":"+json(item)));return "{"+String.join(",",fields)+"}";}
        if(value instanceof List<?> list)return "["+String.join(",",list.stream().map(HttpChannelLifetimeTest::json).toList())+"]";
        return "\""+value.toString().replace("\\","\\\\").replace("\"","\\\"")+"\"";
    }
    public static void main(String[] args)throws Exception{
        Path root=Path.of(args[0]).toRealPath();check(Files.readString(root.resolve(".http-lifetime-owned")).equals(args[1]));
        long deadline=System.nanoTime()+5_000_000_000L;while(!Files.exists(root.resolve("permit"))){check(System.nanoTime()<deadline);Thread.sleep(5);}
        Map<String,Object> result=new LinkedHashMap<>();result.put("cases",rows);result.put("events",events);long started=System.nanoTime();
        try{
            check(System.getProperty("java.vendor").equals("Eclipse Adoptium")&&System.getProperty("java.runtime.version").equals("21.0.11+10-LTS")&&Files.getFileStore(root).type().equals("NTFS"));
            check(Path.of(System.getProperty("java.home")).toRealPath().equals(Path.of(args[2]).toRealPath()));
            String provider=root.getFileSystem().provider().getClass().getName();check(provider.equals("sun.nio.fs.WindowsFileSystemProvider"));
            result.put("runtime",Map.of("vendor",System.getProperty("java.vendor"),"version",System.getProperty("java.runtime.version"),"provider",provider,"filesystem","NTFS","javaHomeMatches",true));
            result.put("actualHttpAttempted",false);run(root,result);
            rows.add(Map.of("case","native-blocked-read-interrupt","status","NOT_REPRODUCED"));result.put("status","PASS_NARROW_ONLY");
        }catch(Throwable failure){result.put("status","FAIL");result.put("failureType",failure.getClass().getSimpleName());failure.printStackTrace();}
        result.put("logicalFileReadBytes",logicalBytes.get());result.put("sourceOpens",opens.get());result.put("elapsedMillis",(System.nanoTime()-started)/1_000_000d);
        Path staged=root.resolve("http-lifetime.tmp");Files.writeString(staged,json(result));Files.move(staged,root.resolve("http-lifetime.json"),StandardCopyOption.ATOMIC_MOVE);
        if(!"PASS_NARROW_ONLY".equals(result.get("status")))System.exit(1);
    }
}
