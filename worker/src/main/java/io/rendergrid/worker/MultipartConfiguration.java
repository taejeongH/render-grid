package io.rendergrid.worker;

import java.util.Map;

/** 운영 초기값을 정하지 않고 명시한 TEST 조건만 허용한다. */
record MultipartConfiguration(boolean enabled,long thresholdBytes,long partBytes) {
    static MultipartConfiguration disabled(){return new MultipartConfiguration(false,0,0);}
    MultipartConfiguration {
        if(enabled&&(thresholdBytes<1||partBytes<5L*1024*1024||partBytes>5L*1024*1024*1024))
            throw new IllegalArgumentException("Multipart TEST에는 양수 threshold와 5MiB~5GiB 파트 크기가 필요합니다.");
    }
    static MultipartConfiguration fromEnvironment(Map<String,String> environment,boolean s3Enabled){
        String flag=environment.getOrDefault("WORKER_S3_MULTIPART_TEST_ENABLED","false");
        if(!flag.equals("true")&&!flag.equals("false"))throw new IllegalArgumentException("WORKER_S3_MULTIPART_TEST_ENABLED는 true 또는 false여야 합니다.");
        if(!Boolean.parseBoolean(flag))return disabled();
        if(!s3Enabled)throw new IllegalArgumentException("Multipart TEST에는 S3 직접 전송 TEST 활성화가 필요합니다.");
        try{return new MultipartConfiguration(true,Long.parseLong(environment.get("WORKER_S3_MULTIPART_THRESHOLD_BYTES")),Long.parseLong(environment.get("WORKER_S3_MULTIPART_PART_BYTES")));}
        catch(NumberFormatException failure){throw new IllegalArgumentException("Multipart TEST threshold와 part bytes를 정수로 직접 지정해야 합니다.",failure);}
    }
}
