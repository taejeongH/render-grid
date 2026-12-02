package io.rendergrid.server.diagnostics;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 본문·URL·인자를 저장하지 않고 유한한 TEST span만 수집한다. */
final class TransferSpanCollector {
    record Context(String sampleId,String operation,long requestId) {}
    @FunctionalInterface interface Operation<T> {T run() throws Throwable;}
    static final ThreadLocal<Context> CONTEXT=new ThreadLocal<>();
    private final int capacity;
    private final LongSupplier clock,cpu;
    private final List<Map<String,Object>> rows=new ArrayList<>();
    private long dropped;
    TransferSpanCollector(int capacity) {
        this(capacity,System::nanoTime,()->{
            ThreadMXBean bean=ManagementFactory.getThreadMXBean();
            return bean.isCurrentThreadCpuTimeSupported() && bean.isThreadCpuTimeEnabled()?bean.getCurrentThreadCpuTime():-1;
        });
    }
    TransferSpanCollector(int capacity,LongSupplier clock,LongSupplier cpu) {
        if(capacity<1 || capacity>4096)throw new IllegalArgumentException("TEST span 용량은1~4096이어야 합니다.");
        this.capacity=capacity;this.clock=clock;this.cpu=cpu;
    }
    long now(){return clock.getAsLong();}
    long cpu(){return cpu.getAsLong();}
    <T>T span(String name,Operation<T> action) throws Throwable {
        Context context=CONTEXT.get();if(context==null)return action.run();
        long start=now(),cpuStart=cpu();boolean tx=TransactionSynchronizationManager.isActualTransactionActive();String failure=null;
        try{return action.run();}catch(Throwable error){failure=error.getClass().getSimpleName();throw error;}
        finally {add(context,name,start,cpuStart,tx,failure,null,null);}
    }
    void add(Context context,String name,long start,long cpuStart,boolean tx,String failure,Long readBytes,Long writtenBytes) {
        long end=now(),cpuEnd=cpu();Map<String,Object> row=new LinkedHashMap<>();
        row.put("sampleId",context.sampleId());row.put("operation",context.operation());row.put("requestId",context.requestId());
        row.put("span",name);row.put("elapsedMs",(end-start)/1e6);row.put("threadCpuMs",cpuStart<0 || cpuEnd<0?null:(cpuEnd-cpuStart)/1e6);
        row.put("startedMonotonicNanos",start);row.put("endedMonotonicNanos",end);
        row.put("threadId",Thread.currentThread().threadId());row.put("observedAtUtc",Instant.now().toString());
        row.put("txActiveAtSpanEntry",tx);row.put("failureType",failure);row.put("observedReadBytes",readBytes);row.put("observedWrittenBytes",writtenBytes);
        synchronized(this){if(rows.size()<capacity)rows.add(row);else dropped++;}
    }
    synchronized Map<String,Object> snapshot(){return Map.of("schemaVersion",1,"capacity",capacity,"droppedRows",dropped,"rows",new ArrayList<>(rows));}
}
