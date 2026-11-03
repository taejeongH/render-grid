ALTER TABLE worker DROP CONSTRAINT worker_status_check;
ALTER TABLE worker ADD CONSTRAINT worker_status_check CHECK (status IN ('IDLE', 'BUSY', 'OFFLINE'));
