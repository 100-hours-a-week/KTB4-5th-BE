package com.dameokja.backend.push.infrastructure;

import com.dameokja.backend.push.application.AcceptedPushJob;
import com.dameokja.backend.push.application.LeasedJob;
import com.dameokja.backend.push.application.PushSendTarget;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

// 묶음 발송기 전용 조회·저장. 단건 경로(findLeasedPushJob·canReceiveExpirationPush·findMatchingSubscription,
// acceptLeasedPushJob)와 같은 조건을 묶음 단위 SQL 한 번으로 실행한다.
@Repository
@RequiredArgsConstructor
public class PushBatchJobRepository {
    private static final String SENDABLE_INBOX_TARGETS = """
            SELECT p.push_notification_id, p.lease_token, p.payload, p.expires_at, p.lease_until,
                   d.user_device_id, d.subscription_version, d.endpoint, d.p256dh_key, d.auth_secret_encrypted
            FROM push_notifications p
                JOIN user_devices d ON d.user_device_id = p.user_device_id
                JOIN users u ON u.user_id = p.user_id
            WHERE p.push_notification_id IN (%s)
                AND p.kind = 'INBOX'
                AND p.status = 'PROCESSING' AND p.lease_token = ? AND p.lease_until > ?
                AND d.status = 'ACTIVE' AND d.subscription_version = p.subscription_version AND d.user_id = p.user_id
                AND u.status = 'ACTIVE'
                AND EXISTS (SELECT 1 FROM refrigerator_members m
                        JOIN refrigerators r ON r.refrigerator_id = m.refrigerator_id
                        JOIN notification_preferences np ON np.user_id = m.user_id
                    WHERE m.user_id = p.user_id AND m.refrigerator_id = p.refrigerator_id AND m.ended_at IS NULL
                        AND r.deleted_at IS NULL AND np.type = 'EXPIRATION' AND np.is_enabled = 1)
            """;
    private static final String ACCEPT_LEASED_JOB = """
            UPDATE push_notifications
            SET status = 'ACCEPTED', attempt_count = attempt_count + 1, accepted_at = ?,
                next_attempt_at = NULL, lease_token = NULL, lease_until = NULL, updated_at = ?
            WHERE push_notification_id = ? AND status = 'PROCESSING' AND lease_token = ? AND lease_until > ?
            """;

    private final JdbcTemplate jdbc;

    /**
     * 같은 선점 토큰으로 잡은 작업 중 지금 보낼 수 있는 받은편지함 푸시만 돌려준다.
     * 빠진 작업(분석 완료 푸시, 자격 상실, 구독 변경, 선점 만료)은 호출자가 단건 경로로 사유를 판단한다.
     */
    public List<PushSendTarget> findSendableInboxTargets(List<LeasedJob> jobs, String leaseToken, LocalDateTime now) {
        if (jobs.isEmpty()) {
            return List.of();
        }
        List<Object> params = new ArrayList<>(jobs.size() + 2);
        jobs.forEach(job -> params.add(job.jobId()));
        params.add(leaseToken);
        params.add(Timestamp.valueOf(now));
        String placeholders = String.join(",", Collections.nCopies(jobs.size(), "?"));
        return jdbc.query(SENDABLE_INBOX_TARGETS.formatted(placeholders), (row, index) -> new PushSendTarget(
                row.getLong("push_notification_id"),
                row.getString("lease_token"),
                row.getString("payload"),
                row.getTimestamp("expires_at").toLocalDateTime(),
                row.getTimestamp("lease_until").toLocalDateTime(),
                row.getLong("user_device_id"),
                row.getLong("subscription_version"),
                row.getString("endpoint"),
                row.getString("p256dh_key"),
                row.getBytes("auth_secret_encrypted")), params.toArray());
    }

    /**
     * 수락 결과를 JDBC 배치 한 번으로 저장한다. 행마다 단건 경로와 같은 토큰 조건을 건다.
     * 호출자의 트랜잭션 안에서 실행해야 묶음 전체가 한 번에 커밋된다.
     * @return 작업마다의 변경 건수(0이면 선점을 잃어 건너뛴 작업)
     */
    public int[] acceptLeasedPushJobs(List<AcceptedPushJob> accepted) {
        return jdbc.batchUpdate(ACCEPT_LEASED_JOB, accepted, accepted.size(), (statement, result) -> {
            Timestamp acceptedAt = Timestamp.valueOf(result.acceptedAt());
            statement.setTimestamp(1, acceptedAt);
            statement.setTimestamp(2, acceptedAt);
            statement.setLong(3, result.job().jobId());
            statement.setString(4, result.job().leaseToken());
            statement.setTimestamp(5, acceptedAt);
        })[0];
    }
}
