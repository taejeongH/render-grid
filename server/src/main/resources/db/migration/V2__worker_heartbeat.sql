-- Worker 상태와 최근 가용 자원 보고값을 저장한다. 기존 임의 상태값은 자동 변환하지 않는다.
ALTER TABLE worker ADD CONSTRAINT worker_status_check CHECK (status IN ('IDLE', 'BUSY'));
ALTER TABLE worker ADD COLUMN available_slots INTEGER CHECK (available_slots BETWEEN 0 AND 1);
ALTER TABLE worker ADD COLUMN cpu_usage_percent DOUBLE PRECISION CHECK (cpu_usage_percent BETWEEN 0 AND 100);
ALTER TABLE worker ADD COLUMN memory_available_bytes BIGINT CHECK (memory_available_bytes >= 0);
