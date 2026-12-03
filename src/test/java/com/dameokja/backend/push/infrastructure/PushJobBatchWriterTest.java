package com.dameokja.backend.push.infrastructure;

import com.dameokja.backend.notification.domain.Notification;
import com.dameokja.backend.push.domain.PushNotification;
import com.dameokja.backend.push.domain.UserDevice;
import com.dameokja.backend.support.MySqlJpaTest;
import com.dameokja.backend.user.domain.User;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.LongStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Import(PushJobBatchWriter.class)
// 테스트 트랜잭션을 끄고 묶음 저장이 실제로 커밋·롤백되는지 확인한다. 커밋된 데이터는 매번 지운다.
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PushJobBatchWriterTest extends MySqlJpaTest {
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 9, 25, 8, 0);
    private static final LocalDateTime EXPIRES_AT = LocalDateTime.of(2026, 9, 25, 12, 0);
    private static final long USER_ID = 980001L;
    private static final long REFRIGERATOR_ID = 980001L;
    private static final long FIRST_NOTIFICATION_ID = 980001L;
    private static final String PAYLOAD = "{\"title\": \"알림\"}";

    @Autowired PushJobBatchWriter writer;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;

    private User recipient;
    private UserDevice device;

    @BeforeEach
    void setUp() {
        jdbc.update("INSERT INTO users(user_id,nickname,profile_image_key) VALUES (?,'묶음저장회원','test')", USER_ID);
        jdbc.update("INSERT INTO refrigerators(refrigerator_id,name,expired_count_month) VALUES (?,'묶음저장냉장고','2026-09')",
                REFRIGERATOR_ID);
        jdbc.update("INSERT INTO user_devices(endpoint,p256dh_key,auth_secret_encrypted,encryption_key_version,"
                + "vapid_key_version,status,created_at,updated_at,user_id) "
                + "VALUES ('https://push.example.com/batch-writer','p256dh','secret','v1','v1','ACTIVE',NOW(6),NOW(6),?)",
                USER_ID);
        Long deviceId = jdbc.queryForObject("SELECT user_device_id FROM user_devices WHERE user_id = ?", Long.class, USER_ID);
        recipient = entityManager.find(User.class, USER_ID);
        device = entityManager.find(UserDevice.class, deviceId);
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM push_notifications WHERE user_id = ?", USER_ID);
        jdbc.update("DELETE FROM notifications WHERE refrigerator_id = ?", REFRIGERATOR_ID);
        jdbc.update("DELETE FROM user_devices WHERE user_id = ?", USER_ID);
        jdbc.update("DELETE FROM refrigerators WHERE refrigerator_id = ?", REFRIGERATOR_ID);
        jdbc.update("DELETE FROM users WHERE user_id = ?", USER_ID);
    }

    @Test
    void insertsJobsAcrossSeveralBatchesWithSameValuesAsEntitySave() {
        int count = PushJobBatchWriter.BATCH_SIZE * 2 + 1;
        List<PushNotification> jobs = jobs(count);

        new TransactionTemplate(transactions).executeWithoutResult(status -> writer.insertAll(jobs, NOW));

        assertThat(countJobs()).isEqualTo(count);
        assertThat(jdbc.queryForMap("""
                SELECT dispatch_key, kind, status, attempt_count, user_id, refrigerator_id, next_attempt_at
                FROM push_notifications WHERE notification_id = ?""", FIRST_NOTIFICATION_ID))
                .containsEntry("dispatch_key", "INBOX:" + FIRST_NOTIFICATION_ID)
                .containsEntry("kind", "INBOX")
                .containsEntry("status", "PENDING")
                .containsEntry("attempt_count", 0)
                .containsEntry("user_id", USER_ID)
                .containsEntry("refrigerator_id", REFRIGERATOR_ID)
                .containsEntry("next_attempt_at", NOW);
    }

    @Test
    void rollsBackEarlierBatchesWhenLaterBatchFails() {
        List<PushNotification> jobs = new ArrayList<>(jobs(PushJobBatchWriter.BATCH_SIZE + 1));
        jobs.add(jobs.getFirst());

        assertThatThrownBy(() -> new TransactionTemplate(transactions)
                .executeWithoutResult(status -> writer.insertAll(jobs, NOW)))
                .isInstanceOf(DataIntegrityViolationException.class);

        assertThat(countJobs()).isZero();
    }

    @Test
    void requiresCallerTransaction() {
        assertThatThrownBy(() -> writer.insertAll(jobs(1), NOW))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    private int countJobs() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM push_notifications WHERE user_id = ?", Integer.class, USER_ID);
    }

    private List<PushNotification> jobs(int count) {
        return LongStream.range(0, count)
                .mapToObj(index -> PushNotification.inbox(notification(FIRST_NOTIFICATION_ID + index), recipient,
                        device, PAYLOAD, NOW, EXPIRES_AT))
                .toList();
    }

    private Notification notification(long id) {
        jdbc.update("INSERT INTO notifications(notification_id,type,title,body,refrigerator_id) "
                + "VALUES (?,'EXPIRED','알림','테스트',?)", id, REFRIGERATOR_ID);
        return entityManager.find(Notification.class, id);
    }
}
