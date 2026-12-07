import com.sun.net.httpserver.HttpServer;
import com.sun.nio.file.ExtendedOpenOption;
import io.rendergrid.validation.OutputFileValidator;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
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
import java.util.IdentityHashMap;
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
import java.util.concurrent.atomic.AtomicBoolean;
import javax.imageio.ImageIO;

/** 자기 소유 작은 입력에서 단일 owner 수명만 검증하는 TEST 모델이다. */
public final class ProtectedOwnerIntegrationTest {
    static final AtomicInteger opens=new AtomicInteger(),generation=new AtomicInteger(),requests=new AtomicInteger();
    static final AtomicLong logicalBytes=new AtomicLong(),sequence=new AtomicLong();
    static final List<Map<String,Object>> events=new CopyOnWriteArrayList<>(),rows=new ArrayList<>();
    static final List<Map<String,Object>> waits=new CopyOnWriteArrayList<>();
    static final AtomicReference<String> failurePhase=new AtomicReference<>();
    static final AtomicBoolean cleanupPhase=new AtomicBoolean(),cancelCalled=new AtomicBoolean();
    static final AtomicInteger clientRequestBuilds=new AtomicInteger();
    static final List<Owner> owners=new CopyOnWriteArrayList<>();
    static final List<Publisher> publishers=new CopyOnWriteArrayList<>();
    static Map<String,Object> report;
    static final long started=System.nanoTime();
    static volatile String currentPhase="PREFLIGHT";
    static void check(boolean value){if(!value)throw new AssertionError("보호 owner TEST 조건이 다릅니다.");}
    static void await(CountDownLatch latch)throws InterruptedException{check(latch.await(5,TimeUnit.SECONDS));}
    static String sha(byte[] bytes)throws Exception{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
    static void event(String name,int id,String state){event(name,id,state,Map.of());}
    static void event(String name,int id,String state,Map<String,Object> detail){
        Map<String,Object> entry=new LinkedHashMap<>(detail);entry.put("sequence",sequence.incrementAndGet());entry.put("elapsedMillis",(System.nanoTime()-started)/1_000_000d);entry.put("event",name);entry.put("generation",id);entry.put("state",state);entry.put("phase",cleanupPhase.get()?"FAILURE_CLEANUP":"EXECUTION");events.add(entry);check(events.size()<1024);
    }
    static void awaitPhase(String phase,CountDownLatch latch)throws InterruptedException,IOException{
        long start=System.nanoTime();boolean reached=false;String outcome="INTERRUPTED";
        try{reached=latch.await(5,TimeUnit.SECONDS);outcome=reached?"REACHED":"TIMEOUT";}
        finally{waits.add(Map.of("phase",phase,"outcome",outcome,"remaining",latch.getCount(),"elapsedMillis",(System.nanoTime()-start)/1_000_000d));if(!reached)failurePhase.compareAndSet(null,phase);}
        if(!reached)throw new IOException("TEST phase 대기 시간이 초과됐습니다.");
    }
    static Map<String,Object> diagnostic(){return Map.of("owners",owners.stream().map(Owner::evidence).toList(),"publishers",publishers.stream().map(Publisher::evidence).toList(),"serverHandlers",requests.get(),"clientRequestBuilds",clientRequestBuilds.get(),"logicalViewReadBytes",logicalBytes.get(),"snapshotSemantics","NONBLOCKING_BEST_EFFORT_VOLATILE");}
    static void captureFailure(){
        failurePhase.compareAndSet(null,currentPhase);report.putIfAbsent("beforeCleanupGlobal",diagnostic());
        if(cleanupPhase.compareAndSet(false,true))event("FAILURE_CLEANUP_BEGIN",0,"CONTROLLER");
    }
    @FunctionalInterface interface Action{void run()throws Exception;}
    static String denied(Action action)throws Exception{try{action.run();}catch(IOException failure){return failure.getClass().getSimpleName();}throw new AssertionError("TEST 거부가 없습니다.");}
    static void row(String name,Map<String,Object> values){Map<String,Object> out=new LinkedHashMap<>(values);out.put("case",name);out.put("status","PASS_NARROW");rows.add(out);}
    static MessageDigest digest()throws IOException{try{return MessageDigest.getInstance("SHA-256");}catch(Exception cause){throw new IOException("TEST SHA 생성 실패입니다.",cause);}}
    enum State{ACTIVE,DRAINING,INVALID,CLOSED}
    record Proof(Owner owner,int generation,long offset,long count,String hash,String kind){
        Map<String,Object> evidence(){return Map.of("generation",generation,"offset",offset,"count",count,"sha256",hash,"kind",kind,"channelIdentity",owner.identity);}
    }
    static final class Gate{final CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1),exited=new CountDownLatch(1);}
    static final class Owner implements AutoCloseable {
        final FileChannel channel;final int id=generation.incrementAndGet(),identity;
        final long size;final String pendingSha,expectedFormat;
        final Map<View,Boolean> views=new IdentityHashMap<>();final List<Map<String,Object>> consumerEvidence=new CopyOnWriteArrayList<>();
        final CountDownLatch draining=new CountDownLatch(1);
        volatile State state=State.ACTIVE;volatile String firstFailure;volatile int activeReads;volatile boolean formatBound,shaBound;
        final AtomicInteger liveViews=new AtomicInteger();
        Owner(FileChannel channel,long size,String pendingSha,String format)throws IOException{
            this.channel=channel;identity=System.identityHashCode(channel);this.size=size;this.pendingSha=pendingSha;expectedFormat=format;
            check(channel.size()==size);owners.add(this);event("OPEN_OWNER",id,state.name());
        }
        synchronized void active()throws IOException{if(state!=State.ACTIVE||!channel.isOpen())throw new IOException("TEST source가 ACTIVE가 아닙니다.");}
        synchronized void invalid(String cause){if(firstFailure==null)firstFailure=cause;if(state!=State.CLOSED)state=State.INVALID;event("SOURCE_INVALIDATE",id,state.name(),Map.of("cause",cause,"firstCause",firstFailure));notifyAll();}
        String format()throws IOException{
            synchronized(this){active();activeReads++;}try{String actual=new OutputFileValidator().validateChannel(channel);active();check(channel.isOpen()&&actual.equals(expectedFormat));
                synchronized(this){formatBound=true;}consumerEvidence.add(Map.of("kind","PRODUCT_PARSER","channelIdentity",identity,"generation",id,"format",actual,"callerPosition",channel.position()));return actual;
            }catch(IOException failure){invalid(failure.getClass().getSimpleName());throw failure;}finally{afterRead();}
        }
        synchronized View view(long offset,long count,String kind,Gate gate)throws IOException{
            active();if(!kind.equals("WHOLE_SHA")&&!shaBound)throw new IOException("TEST pending SHA 결합 전 행동입니다.");
            if(offset<0||count<1||offset>size||count>size-offset)throw new IOException("TEST range 범위가 다릅니다.");
            return register(new View(this,offset,count,kind,gate));
        }
        synchronized View register(View view){views.put(view,true);liveViews.incrementAndGet();consumerEvidence.add(Map.of("kind",view.kind,"generation",id,"channelIdentity",identity,"offset",view.offset,"count",view.count));return view;}
        synchronized void beforeRead()throws IOException{if((state!=State.ACTIVE&&state!=State.DRAINING)||!channel.isOpen())throw new IOException("TEST 읽기 source가 무효입니다.");activeReads++;}
        synchronized void afterRead(){activeReads--;notifyAll();}
        synchronized void viewClosed(View view){if(views.remove(view)!=null)liveViews.decrementAndGet();notifyAll();}
        Proof readDigest(long offset,long count,String kind)throws IOException{
            try(View view=view(offset,count,kind,null)){byte[] buffer=new byte[16];while(view.read(buffer)>=0){}return view.proof();}
        }
        Proof whole()throws IOException{
            active();if(!formatBound)throw new IOException("TEST 형식 결합 전입니다.");Proof proof=readDigest(0,size,"WHOLE_SHA");
            if(!proof.hash.equals(pendingSha)){invalid("PENDING_SHA_MISMATCH");throw new IOException("TEST pending SHA가 다릅니다.");}
            synchronized(this){shaBound=true;}return proof;
        }
        synchronized void accept(Proof proof)throws IOException{active();if(proof.owner!=this||proof.generation!=id)throw new IOException("TEST source 세대가 다릅니다.");}
        Map<String,Object> evidence(){Map<String,Object> out=new LinkedHashMap<>();out.put("generation",id);out.put("channelIdentity",identity);out.put("state",state.name());out.put("parentOpen",channel.isOpen());out.put("firstFailure",firstFailure);out.put("activeViews",liveViews.get());out.put("activeReads",activeReads);out.put("formatBound",formatBound);out.put("pendingShaBound",shaBound);out.put("consumers",new ArrayList<>(consumerEvidence));out.put("snapshotSemantics","NONBLOCKING_BEST_EFFORT_VOLATILE");return out;}
        public void close()throws IOException{
            IOException failed=null;
            synchronized(this){
                if(state==State.CLOSED)return;
                if(state==State.ACTIVE)state=State.DRAINING;event("DRAIN_START",id,state.name());draining.countDown();long until=System.nanoTime()+5_000_000_000L;
                while(!views.isEmpty()||activeReads!=0){
                    long left=until-System.nanoTime();if(left<=0){invalid("DRAIN_TIMEOUT");failed=new IOException("TEST drain 시간 초과입니다.");break;}
                    try{TimeUnit.NANOSECONDS.timedWait(this,left);}catch(InterruptedException failure){Thread.currentThread().interrupt();invalid("DRAIN_INTERRUPTED");failed=new IOException("TEST drain이 중단됐습니다.",failure);break;}
                }
            }
            try{channel.close();}catch(IOException failure){if(failed==null)failed=failure;else failed.addSuppressed(failure);}
            synchronized(this){state=State.CLOSED;event("OWNER_CLOSED",id,state.name());}
            if(failed!=null)throw failed;
        }
    }
    static final class View extends InputStream {
        final Owner owner;final long offset,count;final String kind;final Gate gate;final MessageDigest digest;
        final CountDownLatch closedSignal=new CountDownLatch(1);
        volatile long returned;volatile boolean eof,closed;volatile String failure,hash;
        View(Owner owner,long offset,long count,String kind,Gate gate)throws IOException{this.owner=owner;this.offset=offset;this.count=count;this.kind=kind;this.gate=gate;digest=digest();}
        public int read()throws IOException{byte[] one=new byte[1];return read(one,0,1)<0?-1:one[0]&255;}
        public synchronized int read(byte[] bytes,int offsetInBuffer,int length)throws IOException{
            Objects.checkFromIndexSize(offsetInBuffer,length,bytes.length);if(closed)throw new IOException("닫힌 TEST view입니다.");
            boolean entered=false;
            try{
                owner.beforeRead();entered=true;if(length==0)return 0;
                if(returned==count){if(!eof){hash=HexFormat.of().formatHex(digest.digest());eof=true;}return -1;}
                if(gate!=null&&returned==8){event("GATE_ENTERED",owner.id,owner.state.name(),Map.of("returnedBytes",returned));gate.entered.countDown();try{awaitPhase("VIEW_GATE_RELEASE",gate.release);}finally{gate.exited.countDown();}}
                int n=owner.channel.read(ByteBuffer.wrap(bytes,offsetInBuffer,(int)Math.min(length,Math.min(8,count-returned))),offset+returned);
                if(n<0)throw new EOFException();if(n==0)throw new IOException("TEST 읽기가 진행하지 못했습니다.");
                digest.update(bytes,offsetInBuffer,n);returned+=n;check(logicalBytes.addAndGet(n)<=16*1024*1024);event("VIEW_READ_RETURNED",owner.id,owner.state.name(),Map.of("viewIdentity",System.identityHashCode(this),"consumer",kind,"bytes",n,"returnedBytes",returned));return n;
            }catch(InterruptedException cause){Thread.currentThread().interrupt();failure=cause.getClass().getSimpleName();owner.invalid(failure);throw new IOException("TEST gate가 중단됐습니다.",cause);}
            catch(IOException cause){failure=cause.getClass().getSimpleName();owner.invalid(failure);throw cause;}
            finally{if(entered)owner.afterRead();}
        }
        synchronized Proof proof()throws IOException{owner.active();if(!eof||returned!=count||failure!=null)throw new IOException("TEST 완료 EOF 근거가 없습니다.");return new Proof(owner,owner.id,offset,count,hash,kind);}
        Map<String,Object> evidence(){Map<String,Object> out=new LinkedHashMap<>();out.put("viewIdentity",System.identityHashCode(this));out.put("kind",kind);out.put("returnedBytes",returned);out.put("remaining",count-returned);out.put("count",count);out.put("eof",eof);out.put("closed",closed);out.put("failureType",failure);out.put("generation",owner.id);out.put("channelIdentity",owner.identity);return out;}
        public synchronized void close(){if(!closed){closed=true;owner.viewClosed(this);closedSignal.countDown();event("VIEW_CLOSE",owner.id,owner.state.name(),Map.of("viewIdentity",System.identityHashCode(this),"returnedBytes",returned,"eof",eof));}}
    }
    static final class Publisher implements HttpRequest.BodyPublisher,AutoCloseable {
        final Owner owner;final Proof expected;final Gate gate;
        final List<View> supplied=new CopyOnWriteArrayList<>();final AtomicLong onNextBytes=new AtomicLong(),downstreamReturnedBytes=new AtomicLong();final AtomicInteger cancels=new AtomicInteger(),completes=new AtomicInteger();
        final AtomicInteger subscriptions=new AtomicInteger();final AtomicReference<String> onError=new AtomicReference<>();
        final HttpRequest.BodyPublisher delegate;
        Publisher(Owner owner,Proof proof,Gate gate)throws IOException{
            owner.accept(proof);this.owner=owner;expected=proof;this.gate=gate;
            delegate=HttpRequest.BodyPublishers.fromPublisher(HttpRequest.BodyPublishers.ofInputStream(()->{
                try{owner.accept(expected);View view=owner.view(expected.offset,expected.count,"HTTP_BODY",supplied.isEmpty()?gate:null);supplied.add(view);event("SUPPLIER",owner.id,owner.state.name(),Map.of("viewIdentity",System.identityHashCode(view)));return view;}
                catch(IOException failure){throw new UncheckedIOException(failure);}
            }),proof.count);publishers.add(this);
        }
        public long contentLength(){return delegate.contentLength();}
        public void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber){subscriptions.incrementAndGet();delegate.subscribe(new Flow.Subscriber<ByteBuffer>(){
            public void onSubscribe(Flow.Subscription subscription){subscriber.onSubscribe(new Flow.Subscription(){public void request(long n){subscription.request(n);}public void cancel(){cancels.incrementAndGet();event("SUBSCRIPTION_CANCEL",owner.id,owner.state.name());subscription.cancel();}});}
            public void onNext(ByteBuffer bytes){int count=bytes.remaining();onNextBytes.addAndGet(count);event("ON_NEXT",owner.id,owner.state.name(),Map.of("bytes",count,"downstreamCallbackBytes",onNextBytes.get()));subscriber.onNext(bytes);downstreamReturnedBytes.addAndGet(count);}
            public void onError(Throwable failure){onError.compareAndSet(null,failure.getClass().getSimpleName());event("ON_ERROR",owner.id,owner.state.name(),Map.of("exceptionType",failure.getClass().getSimpleName()));subscriber.onError(failure);}
            public void onComplete(){completes.incrementAndGet();event("ON_COMPLETE",owner.id,owner.state.name());subscriber.onComplete();}
        });}
        Map<String,Object> evidence(){Map<String,Object> value=new LinkedHashMap<>();value.put("supplierCalls",supplied.size());value.put("subscriptions",subscriptions.get());value.put("onNextBytes",onNextBytes.get());value.put("downstreamReturnedBytes",downstreamReturnedBytes.get());value.put("cancelCallbacks",cancels.get());value.put("onComplete",completes.get());value.put("onErrorType",onError.get());value.put("views",supplied.stream().map(View::evidence).toList());return value;}
        public void close(){if(gate!=null)gate.release.countDown();supplied.forEach(View::close);}
    }
    // 공유 제한 옵션은 TEST launcher만 설정한다. owner는 Path를 보관하거나 재open하지 않는다.
    static Owner open(Path file,String sha,String format,long expectedSize)throws IOException{
        FileChannel channel=FileChannel.open(file,StandardOpenOption.READ,ExtendedOpenOption.NOSHARE_WRITE,ExtendedOpenOption.NOSHARE_DELETE);opens.incrementAndGet();
        try{return new Owner(channel,expectedSize,sha,format);}catch(Throwable failure){channel.close();throw failure;}
    }
    static HttpRequest request(int port,String path,Publisher publisher){check(clientRequestBuilds.incrementAndGet()<=6);return HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(Duration.ofSeconds(5)).PUT(publisher).build();}
    static List<Proof> normal(HttpClient client,int port,Owner owner,byte[] oracle,String format)throws Exception{
        owner.channel.position(1);check(owner.format().equals(format));Proof whole=owner.whole();check(whole.hash.equals(sha(oracle))&&owner.channel.position()==1);
        List<Proof> plan=List.of(owner.readDigest(0,oracle.length/2,"PART_DIGEST"),owner.readDigest(oracle.length/2,oracle.length-oracle.length/2,"PART_DIGEST"));
        List<Map<String,Object>> transports=new ArrayList<>();
        for(Proof part:plan){
            check(part.hash.equals(sha(Arrays.copyOfRange(oracle,(int)part.offset,(int)(part.offset+part.count)))));
            try(Publisher publisher=new Publisher(owner,part,null)){
                try{
                var response=client.send(request(port,"/data",publisher),HttpResponse.BodyHandlers.ofString());check(response.statusCode()==200&&response.body().equals(part.hash));
                check(publisher.supplied.size()==1);View view=publisher.supplied.getFirst();await(view.closedSignal);owner.accept(view.proof());check(view.proof().hash.equals(part.hash));
                transports.add(publisher.evidence());
                }catch(Throwable failure){captureFailure();throw failure;}
            }
        }
        row("normal-same-channel-"+format,Map.of("format",format,"size",oracle.length,"whole",whole.evidence(),"parts",plan.stream().map(Proof::evidence).toList(),"httpStatus",200,"http",transports,"owner",owner.evidence()));return List.of(whole,plan.getFirst());
    }
    static void run(Path root,Map<String,Object> out)throws Exception{
        ImageIO.setUseCache(false);ByteArrayOutputStream bytes=new ByteArrayOutputStream();check(ImageIO.write(new BufferedImage(2,3,BufferedImage.TYPE_INT_ARGB),"PNG",bytes));byte[] png=bytes.toByteArray();
        Class<?> fixture=Class.forName("io.rendergrid.worker.OutputFormatFixture");Method exrMethod=fixture.getDeclaredMethod("exr",boolean.class);exrMethod.setAccessible(true);byte[] exr=(byte[])exrMethod.invoke(null,true);
        check(png.length<=65536&&exr.length<=65536);Path pngPath=Files.write(root.resolve("owner-png.bin"),png),exrPath=Files.write(root.resolve("owner-exr.bin"),exr);
        CountDownLatch handlerEntered=new CountDownLatch(1),prefix=new CountDownLatch(1),serverRelease=new CountDownLatch(1),serverDone=new CountDownLatch(1);List<Map<String,Object>> serverRows=new CopyOnWriteArrayList<>();out.put("server",serverRows);
        var handlerError=new AtomicReference<String>();var serverPool=Executors.newFixedThreadPool(2);var clientPool=Executors.newFixedThreadPool(2);HttpServer server=null;
        try{
            server=HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"),0),0);server.setExecutor(serverPool);
            server.createContext("/",exchange->{String path=exchange.getRequestURI().getPath();boolean isCancel=path.equals("/cancel");
                event("SERVER_HANDLER_ENTERED",0,"LISTENER",Map.of("route",isCancel?"CANCEL":"DATA"));if(isCancel)handlerEntered.countDown();
                try(exchange){
                    check(requests.incrementAndGet()<=6&&exchange.getRemoteAddress().getAddress().isLoopbackAddress());
                    if(isCancel){
                        byte[] body=exchange.getRequestBody().readNBytes(8);
                        if(body.length==8){serverRows.add(Map.of("kind","CANCEL","bodyBytes",body.length,"httpStatus","NOT_SENT"));event("SERVER_PREFIX_READ",0,"LISTENER",Map.of("bodyBytes",body.length));prefix.countDown();awaitPhase("SERVER_CANCEL_RELEASE",serverRelease);}
                        else{check(cancelCalled.get());serverRows.add(Map.of("kind","CANCEL_EOF_AFTER_CANCEL","bodyBytes",body.length,"httpStatus","NOT_SENT"));}
                        return;
                    }
                    check(path.equals("/data"));byte[] body=exchange.getRequestBody().readNBytes(65537);check(body.length<=65536);String hash=sha(body);byte[] response=hash.getBytes(StandardCharsets.US_ASCII);exchange.sendResponseHeaders(200,response.length);exchange.getResponseBody().write(response);serverRows.add(Map.of("kind","DATA","bodyBytes",body.length,"sha256",hash,"httpStatus",200));
                }catch(IOException failure){
                    if(isCancel&&cancelCalled.get()){serverRows.add(Map.of("kind","CANCEL_IO_AFTER_CANCEL","bodyBytes","UNMEASURED","httpStatus","NOT_SENT","exceptionType",failure.getClass().getSimpleName()));}
                    else handlerError.compareAndSet(null,failure.getClass().getSimpleName());
                }catch(Throwable failure){handlerError.compareAndSet(null,failure.getClass().getSimpleName());}
                finally{if(isCancel)serverDone.countDown();}
            });
            server.start();int port=server.getAddress().getPort();check(server.getAddress().getAddress().getHostAddress().equals("127.0.0.1"));out.put("listener",Map.of("bind","127.0.0.1","port",port));
            ProxySelector direct=new ProxySelector(){public List<Proxy> select(URI uri){check(uri.getHost().equals("127.0.0.1")&&uri.getPort()==port);return List.of(Proxy.NO_PROXY);}public void connectFailed(URI uri,SocketAddress address,IOException failure){throw new UncheckedIOException(failure);}};
            try(HttpClient client=HttpClient.newBuilder().executor(clientPool).proxy(direct).version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5)).build();Owner pngOwner=open(pngPath,sha(png),"PNG",png.length);Owner exrOwner=open(exrPath,sha(exr),"EXR",exr.length)){
                try{
                currentPhase="NORMAL_PNG_EXR";out.put("actualHttpAttempted",true);List<Proof> pngProof=normal(client,port,pngOwner,png,"PNG"),exrProof=normal(client,port,exrOwner,exr,"EXR");
                try(Publisher publisher=new Publisher(pngOwner,pngProof.getFirst(),new Gate())){
                    try{
                        currentPhase="CANCEL_REQUEST_AND_PRODUCER_GATE";
                        var future=client.sendAsync(request(port,"/cancel",publisher),HttpResponse.BodyHandlers.ofString());
                        awaitPhase("CANCEL_GATE_ENTERED",publisher.gate.entered);check(publisher.supplied.getFirst().returned==8);
                        // server prefix를 기다리면 producer gate와 송출의 자기 대기가 생길 수 있다. 수신은 별도 관측이다.
                        String prefixAtCancel=prefix.getCount()==0?"OBSERVED":"NOT_OBSERVED";
                        boolean handlerAtCancel=handlerEntered.getCount()==0;
                        out.put("cancelBoundary",Map.of("boundary","PRODUCER_RETURNED_8B_BEFORE_NEXT_READ","prefixBeforeCancel",prefixAtCancel,"handlerEnteredBeforeCancel",handlerAtCancel,"publisher",publisher.evidence(),"owner",pngOwner.evidence(),"gateEnteredRemaining",publisher.gate.entered.getCount(),"prefixRemaining",prefix.getCount()));
                        currentPhase="CANCEL_CALL";cancelCalled.set(true);event("CANCEL_CALL",pngOwner.id,pngOwner.state.name());check(future.cancel(true));
                        try{future.join();throw new AssertionError("취소가 성공 응답이 됐습니다.");}catch(CancellationException expected){}
                        publisher.gate.release.countDown();serverRelease.countDown();awaitPhase("CANCEL_GATE_EXITED",publisher.gate.exited);
                        if(handlerAtCancel)awaitPhase("CANCEL_HANDLER_EXITED",serverDone);
                        currentPhase="CANCEL_VIEW_OBSERVATION";View partial=publisher.supplied.getFirst();boolean transportClosed=partial.closedSignal.await(500,TimeUnit.MILLISECONDS);Map<String,Object> before=partial.evidence();partial.close();String refused=denied(partial::proof);
                        currentPhase="CANCEL_EXPLICIT_REPLAY";pngOwner.accept(pngProof.getFirst());var response=client.send(request(port,"/data",publisher),HttpResponse.BodyHandlers.ofString());check(response.statusCode()==200&&response.body().equals(pngProof.getFirst().hash));check(publisher.supplied.size()==2);View replay=publisher.supplied.get(1);awaitPhase("CANCEL_REPLAY_VIEW_CLOSED",replay.closedSignal);check(replay.proof().hash.equals(pngProof.getFirst().hash));
                        row("request-cancel-not-source-invalidation",Map.of("boundary","PRODUCER_GATE_ONLY","prefixBeforeCancel",prefixAtCancel,"transportClosedWithin500ms",transportClosed,"partialBeforeOwnerClose",before,"partialClaimException",refused,"oldWholeProofStillValid",true,"retryHttpStatus",response.statusCode(),"publisher",publisher.evidence(),"owner",pngOwner.evidence()));
                    }catch(Throwable failure){
                        failurePhase.compareAndSet(null,currentPhase);
                        out.put("beforeCleanup",Map.of("failurePhase",failurePhase.get(),"publisher",publisher.evidence(),"pngOwner",pngOwner.evidence(),"exrOwner",exrOwner.evidence(),"gateEnteredRemaining",publisher.gate.entered.getCount(),"gateReleaseRemaining",publisher.gate.release.getCount(),"gateExitedRemaining",publisher.gate.exited.getCount(),"serverPrefixRemaining",prefix.getCount(),"serverHandlers",requests.get(),"serverRows",new ArrayList<>(serverRows)));
                        captureFailure();throw failure;
                    }
                }
                currentPhase="INTERRUPT_INVALIDATION";
                try(View interrupted=exrOwner.view(0,exrOwner.size,"INTERRUPTED",null)){
                    var pool=Executors.newSingleThreadExecutor();String type;try{type=pool.submit(()->{Thread.currentThread().interrupt();try{return denied(interrupted::read);}finally{Thread.interrupted();}}).get(5,TimeUnit.SECONDS);}finally{pool.shutdownNow();check(pool.awaitTermination(5,TimeUnit.SECONDS));}
                    check(type.equals("ClosedByInterruptException"));int before=opens.get();String old=denied(()->exrOwner.accept(exrProof.getFirst()));denied(exrOwner::format);denied(exrOwner::whole);denied(()->exrOwner.readDigest(0,1,"PART_DIGEST"));denied(()->new Publisher(exrOwner,exrProof.getFirst(),null));check(before==opens.get()&&exrOwner.firstFailure.equals(type));
                    row("interrupt-invalidates-all-consumers",Map.of("exceptionType",type,"oldProofRejected",old,"httpRetrySent",false,"sourceReopens",0,"owner",exrOwner.evidence()));
                }
                currentPhase="ACTIVE_VIEW_DRAIN";View active=pngOwner.view(0,pngOwner.size,"DRAIN_ACTIVE",null);var closer=Executors.newSingleThreadExecutor();
                try{var closing=closer.submit(()->{pngOwner.close();return true;});awaitPhase("OWNER_DRAIN_STARTED",pngOwner.draining);check(pngOwner.channel.isOpen());String proofDenied=denied(()->pngOwner.accept(pngProof.getFirst()));denied(()->pngOwner.view(0,1,"NEW",null));check(active.read()>=0);active.close();check(closing.get(5,TimeUnit.SECONDS)&&!pngOwner.channel.isOpen());row("owner-drain-active-view",Map.of("proofDuringDrain",proofDenied,"activeView",active.evidence(),"owner",pngOwner.evidence()));}
                finally{active.close();closer.shutdownNow();check(closer.awaitTermination(5,TimeUnit.SECONDS));}
                currentPhase="FRESH_GENERATION_EOF";try(Owner fresh=open(pngPath,sha(png),"PNG",png.length)){
                    check(fresh.format().equals("PNG"));Proof freshWhole=fresh.whole();String old=denied(()->fresh.accept(pngProof.getFirst()));
                    // 기대 길이만 F+1로 주입한 TEST fault다. 정상 factory는 이 범위를 거부한다.
                    View fault; synchronized(fresh){fault=fresh.register(new View(fresh,0,fresh.size+1,"EOF_FAULT",null));}
                    try(fault){byte[] buffer=new byte[16];String eof=denied(()->{while(fault.read(buffer)>=0){}});check(eof.equals("EOFException"));denied(()->fresh.accept(freshWhole));denied(fresh::format);denied(fresh::whole);check(fresh.firstFailure.equals("EOFException"));row("fresh-generation-full-recheck-and-eof",Map.of("oldGenerationRejected",old,"freshWhole",freshWhole.evidence(),"exceptionType",eof,"fault",fault.evidence(),"owner",fresh.evidence()));}
                }
                check(handlerError.get()==null);
                }catch(Throwable failure){failurePhase.compareAndSet(null,currentPhase);out.putIfAbsent("beforeCleanup",Map.of("failurePhase",failurePhase.get(),"pngOwner",pngOwner.evidence(),"exrOwner",exrOwner.evidence(),"serverHandlers",requests.get(),"serverRows",new ArrayList<>(serverRows)));captureFailure();throw failure;}
            }
        }finally{serverRelease.countDown();if(server!=null)server.stop(0);serverPool.shutdownNow();clientPool.shutdownNow();check(serverPool.awaitTermination(5,TimeUnit.SECONDS)&&clientPool.awaitTermination(5,TimeUnit.SECONDS));out.put("listenerStopped",server!=null);out.put("executorsStopped",true);out.put("handlerFailureType",handlerError.get());out.put("httpRequests",requests.get());out.put("clientRequestBuilds",clientRequestBuilds.get());out.put("serverPrefixObservedAtEnd",prefix.getCount()==0);}
    }
    static String json(Object value){
        if(value==null||value instanceof Number||value instanceof Boolean)return String.valueOf(value);
        if(value instanceof Map<?,?> map){List<String> fields=new ArrayList<>();map.forEach((key,item)->fields.add(json(key.toString())+":"+json(item)));return "{"+String.join(",",fields)+"}";}
        if(value instanceof List<?> list)return "["+String.join(",",list.stream().map(ProtectedOwnerIntegrationTest::json).toList())+"]";
        return "\""+value.toString().replace("\\","\\\\").replace("\"","\\\"")+"\"";
    }
    public static void main(String[] args)throws Exception{
        Path root=Path.of(args[0]).toRealPath();check(Files.readString(root.resolve(".source-owner-owned")).equals(args[1]));long deadline=System.nanoTime()+5_000_000_000L;while(!Files.exists(root.resolve("permit"))){check(System.nanoTime()<deadline);Thread.sleep(5);}
        Map<String,Object> out=new LinkedHashMap<>();report=out;out.put("cases",rows);out.put("events",events);out.put("phaseWaits",waits);out.put("actualHttpAttempted",false);
        try{check(System.getProperty("java.vendor").equals("Eclipse Adoptium")&&System.getProperty("java.runtime.version").equals("21.0.11+10-LTS")&&Files.getFileStore(root).type().equals("NTFS")&&Path.of(System.getProperty("java.home")).toRealPath().equals(Path.of(args[2]).toRealPath()));String provider=root.getFileSystem().provider().getClass().getName();check(provider.equals("sun.nio.fs.WindowsFileSystemProvider"));out.put("runtime",Map.of("vendor",System.getProperty("java.vendor"),"version",System.getProperty("java.runtime.version"),"provider",provider,"filesystem","NTFS","javaHomeMatches",true));run(root,out);rows.add(Map.of("case","native-blocked-read","status","NOT_REPRODUCED"));rows.add(Map.of("case","drain-timeout-native-block","status","NOT_TESTED"));out.put("status","PASS_NARROW_ONLY");}
        catch(Throwable failure){failurePhase.compareAndSet(null,currentPhase);captureFailure();out.put("status","FAIL");out.put("failureType",failure.getClass().getSimpleName());failure.printStackTrace();}
        out.put("diagnosticAtEnd",diagnostic());out.put("failurePhase",failurePhase.get());out.put("sourceOpenCount",opens.get());out.put("logicalViewReadBytes",logicalBytes.get());out.put("parserReadBytes","NO_SENSOR");out.put("elapsedMillis",(System.nanoTime()-started)/1_000_000d);Path staged=root.resolve("owner.tmp");Files.writeString(staged,json(out));Files.move(staged,root.resolve("owner.json"),StandardCopyOption.ATOMIC_MOVE);if(!"PASS_NARROW_ONLY".equals(out.get("status")))System.exit(1);
    }
}
