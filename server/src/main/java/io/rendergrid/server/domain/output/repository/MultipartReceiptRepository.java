package io.rendergrid.server.domain.output.repository;

import java.util.UUID;
import java.util.Map;
import java.util.Set;
import java.nio.charset.StandardCharsets;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

/** 도메인 삭제 후 도착한 서버 관측도 기존 HELD 소유권 안에만 덧붙인다. 객체 처분은 하지 않는다. */
@Repository
public class MultipartReceiptRepository {
    private final JdbcTemplate jdbcTemplate;
    public MultipartReceiptRepository(JdbcTemplate jdbcTemplate){this.jdbcTemplate=jdbcTemplate;}
    public boolean retain(UUID transferId,String bucket,String key,String operation,String receipt) {
        // 관측 projection의 상한이다. 초과해도 객체·기존 HELD 근거를 지우지 않고 보존 실패를 전파한다.
        if(receipt==null || receipt.getBytes(StandardCharsets.UTF_8).length>64*1024)throw new IllegalArgumentException("Multipart 후속 관측이 보존 상한을 넘었습니다.");
        Map<?,?> fields=JsonMapper.builder().build().readValue(receipt,Map.class);
        if(fields==null || !Set.of("operation","uploadId","disposition","failureType","versionId","checksum","checksumType","listParts").containsAll(fields.keySet()))
            throw new IllegalArgumentException("Multipart 후속 관측 필드가 유효하지 않습니다.");
        return jdbcTemplate.update("""
                UPDATE held_result_transfer
                SET source_snapshot = jsonb_set(source_snapshot, '{late_multipart_receipt}', CAST(? AS jsonb), true)
                WHERE transfer_id = ? AND source_snapshot->>'bucket' = ? AND source_snapshot->>'object_key' = ?
                  AND source_snapshot->>'multipart_operation' = ?
                  AND (NOT jsonb_exists(source_snapshot, 'late_multipart_receipt')
                    OR source_snapshot->'late_multipart_receipt' = CAST(? AS jsonb))
                """,receipt,transferId,bucket,key,operation,receipt)>0;
    }
}
