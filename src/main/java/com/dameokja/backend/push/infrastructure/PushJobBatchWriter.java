package com.dameokja.backend.push.infrastructure;

import com.dameokja.backend.push.domain.PushNotification;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

// IDENTITY 키라서 JPA로는 한 행씩 INSERT가 나가므로, 대량 발송 작업은 JDBC 묶음으로 저장한다.
@Repository
@RequiredArgsConstructor
public class PushJobBatchWriter {
    // 실험에서 1,000행 묶음이 저장 시간과 한 번에 잡는 메모리 사이의 균형이 가장 좋았다.
    static final int BATCH_SIZE = 1_000;

    private static final String INSERT_SQL = """
            INSERT INTO push_notifications (dispatch_key, kind, user_device_id, subscription_version, payload,
                status, attempt_count, next_attempt_at, expires_at, created_at, updated_at,
                notification_id, user_id, refrigerator_id)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private final JdbcTemplate jdbc;

    // 호출한 쪽 트랜잭션에 묶여야 중간 묶음이 실패했을 때 앞 묶음까지 함께 되돌린다.
    @Transactional(propagation = Propagation.MANDATORY)
    public void insertAll(List<PushNotification> jobs, LocalDateTime now) {
        if (jobs.isEmpty()) {
            return;
        }
        Timestamp createdAt = Timestamp.valueOf(now);
        jdbc.batchUpdate(INSERT_SQL, jobs, BATCH_SIZE, (statement, job) -> bind(statement, job, createdAt));
    }

    private void bind(PreparedStatement statement, PushNotification job, Timestamp createdAt) throws SQLException {
        statement.setString(1, job.getDispatchKey());
        statement.setString(2, job.getKind().name());
        statement.setLong(3, job.getUserDevice().getId());
        statement.setLong(4, job.getSubscriptionVersion());
        statement.setString(5, job.getPayload());
        statement.setString(6, job.getStatus().name());
        statement.setInt(7, job.getAttemptCount());
        statement.setTimestamp(8, Timestamp.valueOf(job.getNextAttemptAt()));
        statement.setTimestamp(9, Timestamp.valueOf(job.getExpiresAt()));
        statement.setTimestamp(10, createdAt);
        statement.setTimestamp(11, createdAt);
        setNullableId(statement, 12, job.getNotification() == null ? null : job.getNotification().getId());
        statement.setLong(13, job.getUser().getId());
        setNullableId(statement, 14, job.getRefrigerator() == null ? null : job.getRefrigerator().getId());
    }

    private void setNullableId(PreparedStatement statement, int index, Long id) throws SQLException {
        if (id == null) {
            statement.setNull(index, Types.BIGINT);
            return;
        }
        statement.setLong(index, id);
    }
}
