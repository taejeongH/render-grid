-- Job 삭제와 같은 트랜잭션에 정리 목록을 남겨 파일 정리 실패 후 재요청을 지원한다.
-- 삭제된 Job을 참조하므로 외래 키를 두지 않는다.
CREATE TABLE job_deletion_file (
    job_id BIGINT NOT NULL,
    storage_kind VARCHAR NOT NULL CHECK (storage_kind IN ('PROJECT', 'OUTPUT')),
    relative_path VARCHAR NOT NULL,
    PRIMARY KEY (job_id, storage_kind, relative_path)
);
