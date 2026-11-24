-- 기존 Job은 NULL로 남겨 다운로드 파일명 호환성을 유지한다.
ALTER TABLE job ADD COLUMN output_prefix VARCHAR(64);
