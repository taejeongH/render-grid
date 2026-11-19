-- 연속 가용 기간은 다음 유효한 슬롯 보고에서 시작한다. 기존 Heartbeat 시각을 유휴 시작으로 추정하지 않는다.
ALTER TABLE worker ADD COLUMN idle_since TIMESTAMP WITH TIME ZONE;
