package io.rendergrid.server.integration;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntSupplier;

/** TEST에서 실제 Project Lock 직후 첫 TX만 유한하게 보류한다. Lock 자체와 도메인 판단은 교체하지 않는다. */
final class CompetingAdoptionProbe implements AutoCloseable {
    @FunctionalInterface interface Operation {Object run() throws Throwable;}
    final CountDownLatch bothEntered=new CountDownLatch(2),firstLocked=new CountDownLatch(1);
    private final CountDownLatch release=new CountDownLatch(1);
    private final Map<String,Integer> backendPids=new ConcurrentHashMap<>();
    private final AtomicReference<String> firstActor=new AtomicReference<>();
    private volatile boolean enabled,cancelled;
    void arm(){enabled=true;}
    Object around(String actor,IntSupplier backend,Operation realLock) throws Throwable {
        if(!enabled || !("A".equals(actor) || "B".equals(actor)))return realLock.run();
        if(backendPids.putIfAbsent(actor,backend.getAsInt())==null)bothEntered.countDown();
        Object result=realLock.run();
        if(firstActor.compareAndSet(null,actor)){
            firstLocked.countDown();
            if(!release.await(5,TimeUnit.SECONDS)){close();throw new IOException("TEST Project Lock 관측 대기 상한 초과");}
        }
        if(cancelled)throw new IOException("검증 중단으로 채택 트랜잭션을 보류합니다.");
        return result;
    }
    Map<String,Integer> backends(){return Map.copyOf(backendPids);}
    String firstActor(){return firstActor.get();}
    void releaseLock(){release.countDown();}
    @Override public void close(){cancelled=true;release.countDown();enabled=false;}
}
