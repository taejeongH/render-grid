package io.rendergrid.server.integration;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** 두 source의 adopt 요청만 같은 신호로 해제한다. 재전송은 두 번째 source로 세지 않는다. */
final class CompetingAdoptionGate implements AutoCloseable {
    final CountDownLatch bothArrived=new CountDownLatch(2);
    private final CountDownLatch release=new CountDownLatch(1);
    private final Map<String,String> arrivals=new LinkedHashMap<>();
    private boolean closed;
    private String releasedAt;
    boolean await(String actor) throws IOException,InterruptedException {
        synchronized(this){
            if(!Set.of("A","B").contains(actor))throw new IllegalArgumentException("알 수 없는 검증 source입니다.");
            if(closed)return false;
            if(!arrivals.containsKey(actor)){arrivals.put(actor,Instant.now().toString());bothArrived.countDown();}
        }
        if(!release.await(10,TimeUnit.SECONDS))throw new IOException("두 후보 adopt gate 대기 상한 초과");
        synchronized(this){return !closed;}
    }
    synchronized void releaseTogether(){
        if(bothArrived.getCount()!=0)throw new IllegalStateException("두 source가 도착하기 전에는 해제할 수 없습니다.");
        if(releasedAt==null)releasedAt=Instant.now().toString();release.countDown();
    }
    synchronized Map<String,Object> snapshot(){return Map.of("arrivals",new LinkedHashMap<>(arrivals),"releasedAt",releasedAt==null?"NOT_RELEASED":releasedAt,"closed",closed);}
    @Override public synchronized void close(){closed=true;release.countDown();}
}
