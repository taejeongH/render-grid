-- 삭제된 도메인과 독립적으로 미확정 객체의 소유 근거를 보존한다. 자동 정리 대상이 아니다.
CREATE TABLE held_result_transfer (
    transfer_id UUID PRIMARY KEY,
    job_id BIGINT NOT NULL CHECK (job_id > 0),
    project_id BIGINT NOT NULL CHECK (project_id > 0),
    snapshot_schema_version INTEGER NOT NULL DEFAULT 1 CHECK (snapshot_schema_version = 1),
    source_snapshot JSONB NOT NULL,
    state VARCHAR NOT NULL CHECK (state = 'HELD'),
    reason VARCHAR NOT NULL CHECK (reason = 'DOMAIN_DELETION'),
    held_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_held_transfer_snapshot CHECK (
        jsonb_typeof(source_snapshot) = 'object'
        AND source_snapshot->>'id' IS NOT NULL
        AND source_snapshot->>'id' = transfer_id::text
    )
);
