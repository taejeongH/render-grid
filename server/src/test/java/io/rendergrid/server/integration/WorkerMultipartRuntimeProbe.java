package io.rendergrid.server.integration;

import io.rendergrid.server.domain.output.service.S3MultipartGateway;
import io.rendergrid.server.domain.output.service.S3PutGateway;
import io.rendergrid.server.domain.task.service.TaskAssignmentService;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** TEST 정상 실행의 호출 수만 관측한다. 요청 본문·URL·인증 정보는 기록하지 않는다. */
final class WorkerMultipartRuntimeProbe {
    private static final Map<String,AtomicInteger> COUNTS=new ConcurrentHashMap<>();
    private static final AtomicInteger EMPTY_CLAIMS=new AtomicInteger();
    static final String TRANSFER_VERSION_COLUMN="version_id AS storage_version_id";
    private WorkerMultipartRuntimeProbe(){}
    static Object wrap(Object bean){
        boolean storage=bean instanceof S3MultipartGateway||bean instanceof S3PutGateway;
        if(!storage&&!(bean instanceof TaskAssignmentService))return bean;
        var proxy=new ProxyFactory(bean);proxy.setProxyTargetClass(true);
        proxy.addAdvice((MethodInterceptor)call->{
            String name=call.getMethod().getName();
            if(storage&&Set.of("requireVersioning","create","list","complete","abort","headVersion","getVersion").contains(name)){
                if(TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("저장소 호출이 DB 트랜잭션 안입니다.");
                COUNTS.computeIfAbsent(name,key->new AtomicInteger()).incrementAndGet();
            }
            Object result=call.proceed();
            if(!storage&&name.equals("claim")&&result instanceof Optional<?> optional&&optional.isEmpty())EMPTY_CLAIMS.incrementAndGet();
            return result;
        });return proxy.getProxy();
    }
    static int emptyClaims(){return EMPTY_CLAIMS.get();}
    static Map<String,Integer> storageCounts(){
        var result=new LinkedHashMap<String,Integer>();COUNTS.forEach((key,value)->result.put(key,value.get()));return result;
    }
}
