-- 원본은 기존 인계 스냅샷 하나뿐이다. 이전 인계나 늦게 도착한 관측은 대상으로 올리지 않는다.
ALTER TABLE held_result_transfer ADD COLUMN confirmed_cleanup_target BOOLEAN NOT NULL DEFAULT FALSE;

-- Java String.isBlank()와 같은 공백 집합을 사용한다. 식별자 원문은 변경하지 않는다.
CREATE FUNCTION has_identifier_text(identifier text) RETURNS boolean
LANGUAGE sql IMMUTABLE STRICT AS $$
    SELECT btrim(identifier, U&'\0009\000A\000B\000C\000D\001C\001D\001E\001F\0020\1680\2000\2001\2002\2003\2004\2005\2006\2008\2009\200A\2028\2029\205F\3000') <> ''
$$;

-- NULL로 인한 CHECK 통과를 막는다. 결합이 깨졌다면 삭제 트랜잭션 전체를 되돌린다.
CREATE FUNCTION matches_confirmed_output(src jsonb, result jsonb) RETURNS boolean
LANGUAGE sql STABLE STRICT AS $$
    SELECT jsonb_typeof(src) = 'object' AND jsonb_typeof(result) = 'object'
        AND NOT EXISTS (
            SELECT 1 FROM unnest(ARRAY['id','bucket','object_key','version_id','storage_target_fingerprint',
                'upload_authorized_until','worker_whole_sha256','file_format','storage_checksum_value']) field
            WHERE jsonb_typeof(src->field) IS DISTINCT FROM 'string')
        AND NOT EXISTS (
            SELECT 1 FROM unnest(ARRAY['result_transfer_id','storage_bucket','storage_object_key',
                'storage_version_id','sha256','file_format','storage_checksum_value']) field
            WHERE jsonb_typeof(result->field) IS DISTINCT FROM 'string')
        AND NOT EXISTS (
            SELECT 1 FROM unnest(ARRAY[src->'task_id',src->'attempt_id',src->'expected_size',
                result->'id',result->'task_id',result->'attempt_id',result->'file_size']) value
            WHERE jsonb_typeof(value) IS DISTINCT FROM 'number' OR value::text !~ '^[1-9][0-9]*$')
        AND src->>'state' = 'VERIFIED'
        AND src->>'worker_whole_sha256' ~ '^[0-9a-fA-F]{64}$'
        AND src->>'file_format' IN ('PNG','EXR')
        AND src->>'upload_authorized_until' ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}([.][0-9]+)?(Z|[+-][0-9]{2}:[0-9]{2})$'
        AND pg_input_is_valid(src->>'upload_authorized_until', 'timestamp with time zone')
        AND src->>'storage_target_fingerprint' ~ '^[0-9a-f]{64}$'
        AND src->>'upload_authorized_until' IS NOT NULL
        AND result->>'storage_backend' = 'S3'
        AND result->>'id' IS NOT NULL
        AND result->>'result_transfer_id' = src->>'id'
        AND result->>'task_id' = src->>'task_id'
        AND result->>'attempt_id' = src->>'attempt_id'
        AND result->>'storage_bucket' = src->>'bucket'
        AND result->>'storage_object_key' = src->>'object_key'
        AND result->>'storage_version_id' = src->>'version_id'
        AND has_identifier_text(src->>'bucket')
        AND has_identifier_text(src->>'object_key')
        AND has_identifier_text(src->>'version_id') AND btrim(src->>'version_id') <> 'null'
        AND result->>'file_format' = src->>'file_format'
        AND result->>'file_size' = src->>'expected_size'
        AND result->>'sha256' = src->>'worker_whole_sha256'
        AND src->>'storage_checksum_algorithm' = 'SHA256'
        AND result->'storage_checksum_type' = src->'storage_checksum_type'
        AND result->>'storage_checksum_value' = src->>'storage_checksum_value'
        AND ((src->>'upload_mode' = 'PUT'
                AND src->>'multipart_upload_id' IS NULL
                AND encode(decode(src->>'worker_whole_sha256', 'hex'), 'base64') = src->>'storage_checksum_value'
                AND result->>'verification_proof' = src->>'verification_proof'
                AND ((src->>'verification_proof' = 'AUTHORIZED_SINGLE_PUT' AND src->'storage_checksum_type' = 'null'::jsonb)
                    OR (src->>'verification_proof' = 'STORAGE_CHECKSUM' AND src->>'storage_checksum_type' = 'FULL_OBJECT')))
            OR (src->>'upload_mode' = 'MULTIPART'
                AND src->>'multipart_operation' = 'COMPLETED'
                AND src->>'storage_checksum_type' = 'COMPOSITE'
                AND jsonb_typeof(src->'multipart_upload_id') = 'string'
                AND has_identifier_text(src->>'multipart_upload_id')
                AND jsonb_typeof(src->'multipart_receipt') = 'string'
                AND jsonb_typeof(src->'multipart_plan') = 'string'
                AND jsonb_typeof(src->'multipart_completion_manifest') = 'string'
                AND src->>'verification_proof' = 'STORAGE_CHECKSUM'
                AND result->>'verification_proof' = 'TRUSTED_WORKER_MULTIPART'
                AND (src->>'multipart_receipt')::jsonb->>'checksumType' = 'COMPOSITE'
                AND (src->>'multipart_receipt')::jsonb->>'operation' = 'COMPLETE'
                AND (src->>'multipart_receipt')::jsonb->>'uploadId' = src->>'multipart_upload_id'
                AND (src->>'multipart_receipt')::jsonb->>'versionId' = src->>'version_id'
                AND (src->>'multipart_receipt')::jsonb->>'checksum' = src->>'storage_checksum_value'))
$$;

ALTER TABLE held_result_transfer ADD CONSTRAINT ck_confirmed_cleanup_target CHECK (
    NOT confirmed_cleanup_target
    OR matches_confirmed_output(source_snapshot, source_snapshot->'confirmed_output') IS TRUE
);

-- 긴 원문은 스냅샷에만 둔다. 해시 충돌도 기존 행을 덮지 않고 인계 전체를 거부한다.
CREATE UNIQUE INDEX uq_confirmed_cleanup_version ON held_result_transfer (
    (source_snapshot->>'storage_target_fingerprint'), md5(source_snapshot->>'bucket'),
    md5(source_snapshot->>'object_key'), md5(source_snapshot->>'version_id')
) WHERE confirmed_cleanup_target;

-- 일반 인계는 키 단위로, 확정 근거는 버전 단위로 좁힌 뒤 반드시 원문을 대조한다.
CREATE INDEX ix_held_key_target ON held_result_transfer (md5(source_snapshot->>'object_key'), confirmed_cleanup_target);
CREATE INDEX ix_held_output_version ON held_result_transfer (
    md5(source_snapshot->'confirmed_output'->>'storage_object_key'),
    md5(source_snapshot->'confirmed_output'->>'storage_version_id'))
    WHERE source_snapshot->'confirmed_output' IS NOT NULL;

-- 조회 시점의 보호 상태일 뿐 삭제 권한은 없다. 다른 전송에 잘못 연결된 출력도 위치로 검사한다.
CREATE VIEW confirmed_output_cleanup AS
WITH targets AS (
    SELECT transfer_id, job_id, project_id, source_snapshot->'confirmed_output'->>'id' AS output_id,
           source_snapshot->>'storage_target_fingerprint' AS storage_target_fingerprint,
           source_snapshot->>'bucket' AS bucket, source_snapshot->>'object_key' AS object_key,
           source_snapshot->>'version_id' AS version_id
    FROM held_result_transfer WHERE confirmed_cleanup_target
)
SELECT t.*,
    EXISTS (SELECT 1 FROM render_output o
            WHERE o.result_transfer_id = t.transfer_id
               OR (o.storage_bucket, o.storage_object_key, o.storage_version_id) = (t.bucket, t.object_key, t.version_id))
    -- 같은 키의 진행 중인 전송은 다른 버전을 관측했어도 쓰기 종료를 증명하지 않는다.
    OR EXISTS (SELECT 1 FROM result_transfer r
               WHERE r.id = t.transfer_id OR (r.bucket = t.bucket AND r.object_key = t.object_key))
    OR EXISTS (SELECT 1 FROM held_result_transfer h
               WHERE h.transfer_id <> t.transfer_id
                 AND NOT h.confirmed_cleanup_target
                 AND md5(h.source_snapshot->>'object_key') = md5(t.object_key)
                 AND h.source_snapshot->>'bucket' = t.bucket AND h.source_snapshot->>'object_key' = t.object_key)
    OR EXISTS (SELECT 1 FROM held_result_transfer h
               WHERE h.transfer_id <> t.transfer_id AND h.source_snapshot->'confirmed_output' IS NOT NULL
                 AND md5(h.source_snapshot->'confirmed_output'->>'storage_object_key') = md5(t.object_key)
                 AND md5(h.source_snapshot->'confirmed_output'->>'storage_version_id') = md5(t.version_id)
                 AND (h.source_snapshot->'confirmed_output'->>'storage_bucket',
                      h.source_snapshot->'confirmed_output'->>'storage_object_key',
                      h.source_snapshot->'confirmed_output'->>'storage_version_id') = (t.bucket, t.object_key, t.version_id))
    AS reference_blocked,
    FALSE AS can_delete
FROM targets t;
