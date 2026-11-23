-- 삭제 요청과 파일 정리를 분리하고 분석의 파일 사용 기록은 결과 저장과 별도로 관리한다.
ALTER TABLE project ADD COLUMN deletion_requested_at TIMESTAMPTZ;
ALTER TABLE project ADD COLUMN deletion_prepared BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE job_deletion_file ADD COLUMN project_id BIGINT;
CREATE INDEX idx_job_deletion_file_project ON job_deletion_file(project_id);
CREATE TABLE project_deletion_file (
    project_id BIGINT NOT NULL,
    storage_kind VARCHAR(32) NOT NULL CHECK (storage_kind IN ('PROJECT', 'OUTPUT')),
    relative_path TEXT NOT NULL,
    PRIMARY KEY (project_id, storage_kind, relative_path)
);
CREATE TABLE project_analysis_use (
    id UUID PRIMARY KEY,
    project_id BIGINT NOT NULL REFERENCES project(id),
    owner_pid BIGINT NOT NULL,
    owner_started_at TIMESTAMPTZ NOT NULL,
    phase VARCHAR(16) NOT NULL CHECK (phase IN ('PREPARING', 'LAUNCHING', 'RUNNING')),
    process_pid BIGINT,
    process_started_at TIMESTAMPTZ,
    CHECK ((process_pid IS NULL AND process_started_at IS NULL)
        OR (process_pid IS NOT NULL AND process_started_at IS NOT NULL))
);
CREATE INDEX idx_project_analysis_use_project ON project_analysis_use(project_id);
