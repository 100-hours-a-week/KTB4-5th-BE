-- 발송 워커의 선점 조회(status IN ('PENDING','RETRY') AND next_attempt_at <= now)가 표 전체를 훑지 않게 한다.
-- 이 인덱스가 없는 기존 DB에만 배포 전 한 번 수동 적용한다.
-- 2026-12-01 이후 schema.sql로 만든 DB에는 이미 있으므로 적용하지 않는다(중복 시 ERROR 1061).
-- 온라인 DDL로 쓰기를 막지 않는다.
ALTER TABLE push_notifications ADD INDEX ix_push_status_next_attempt (status, next_attempt_at), ALGORITHM=INPLACE, LOCK=NONE;
