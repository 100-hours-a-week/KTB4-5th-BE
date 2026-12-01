-- 발송 워커의 선점 조회(status IN ('PENDING','RETRY') AND next_attempt_at <= now)가 표 전체를 훑지 않게 한다.
-- 배포 전에 한 번 수동 적용한다. 온라인 DDL로 쓰기를 막지 않는다.
ALTER TABLE push_notifications ADD INDEX ix_push_status_next_attempt (status, next_attempt_at), ALGORITHM=INPLACE, LOCK=NONE;
