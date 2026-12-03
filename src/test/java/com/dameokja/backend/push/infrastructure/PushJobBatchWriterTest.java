package com.dameokja.backend.push.infrastructure;

import com.dameokja.backend.notification.domain.Notification;
import com.dameokja.backend.push.domain.PushNotification;
import com.dameokja.backend.push.domain.UserDevice;
import com.dameokja.backend.refrigerator.domain.Refrigerator;
import com.dameokja.backend.refrigerator.infrastructure.RefrigeratorRepository;
import com.dameokja.backend.support.MySqlJpaTest;
import com.dameokja.backend.user.domain.User;
import com.dameokja.backend.user.infrastructure.UserRepository;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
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
// 테스트 트랜잭션을 끄고 묶음 저장이 실제로 커밋·롤백되는지 확인한다.
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PushJobBatchWriterTest extends MySqlJpaTest {
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 9, 25, 8, 0);
    private static final LocalDateTime EXPIRES_AT = LocalDateTime.of(2026, 9, 25, 12, 0);
    private static final long FIRST_NOTIFICATION_ID = 950001L;
    private static final String PAYLOAD = "{\"title\": \"알림\"}";

    @Autowired UserRepository userRepository;
    @Autowired RefrigeratorRepository refrigeratorRepository;
    @Autowired UserDeviceRepository userDeviceRepository;
    @Autowired PushJobBatchWriter writer;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;

    private User recipient;
    private UserDevice device;
    private Refrigerator refrigerator;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM push_notifications");
        jdbc.update("DELETE FROM notifications WHERE notification_id >= ?", FIRST_NOTIFICATION_ID);
        recipient = userRepository.save(new User("회원", "default.png"));
        refrigerator = refrigeratorRepository.save(new Refrigerator("냉장고", "2026-09"));
        device = userDeviceRepository.save(new UserDevice(recipient, "https://push.example.com/batch",
                "p256dh", "encrypted".getBytes(), "enc-v1", "vapid-v1"));
    }

    @Test
    void insertsJobsAcrossSeveralBatchesWithSameValuesAsEntitySave() {
        int count = PushJobBatchWriter.BATCH_SIZE * 2 + 1;
        List<PushNotification> jobs = jobs(count);

        new TransactionTemplate(transactions).executeWithoutResult(status -> writer.insertAll(jobs, NOW));

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM push_notifications", Integer.class)).isEqualTo(count);
        assertThat(jdbc.queryForMap("""
                SELECT dispatch_key, kind, status, attempt_count, user_id, refrigerator_id, next_attempt_at
                FROM push_notifications WHERE notification_id = ?""", FIRST_NOTIFICATION_ID))
                .containsEntry("dispatch_key", "INBOX:" + FIRST_NOTIFICATION_ID)
                .containsEntry("kind", "INBOX")
                .containsEntry("status", "PENDING")
                .containsEntry("attempt_count", 0)
                .containsEntry("user_id", recipient.getId())
                .containsEntry("refrigerator_id", refrigerator.getId())
                .containsEntry("next_attempt_at", NOW);
    }

    @Test
    void rollsBackEarlierBatchesWhenLaterBatchFails() {
        List<PushNotification> jobs = new ArrayList<>(jobs(PushJobBatchWriter.BATCH_SIZE + 1));
        jobs.add(jobs.getFirst());

        assertThatThrownBy(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> writer.insertAll(jobs, NOW)))
                .isInstanceOf(DataIntegrityViolationException.class);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM push_notifications", Integer.class)).isZero();
    }

    @Test
    void requiresCallerTransaction() {
        assertThatThrownBy(() -> writer.insertAll(jobs(1), NOW))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    private List<PushNotification> jobs(int count) {
        return IntStream.range(0, count)
                .mapToObj(index -> PushNotification.inbox(notification(FIRST_NOTIFICATION_ID + index), recipient,
                        device, PAYLOAD, NOW, EXPIRES_AT))
                .toList();
    }

    private Notification notification(long id) {
        jdbc.update("INSERT INTO notifications(notification_id,type,title,body,refrigerator_id) "
                + "VALUES (?,'EXPIRED','알림','테스트',?)", id, refrigerator.getId());
        return entityManager.find(Notification.class, id);
    }
}
