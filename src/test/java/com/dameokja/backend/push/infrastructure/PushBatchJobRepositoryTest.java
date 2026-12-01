package com.dameokja.backend.push.infrastructure;

import com.dameokja.backend.push.application.AcceptedPushJob;
import com.dameokja.backend.push.application.LeasedJob;
import com.dameokja.backend.push.application.PushSendTarget;
import com.dameokja.backend.support.MySqlJpaTest;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

@Import(PushBatchJobRepository.class)
class PushBatchJobRepositoryTest extends MySqlJpaTest {
    private static final long USER = 961001L;
    private static final String TOKEN = "batch-token";
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 9, 25, 8, 0);

    @Autowired PushBatchJobRepository repository;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void seed() {
        jdbc.update("INSERT INTO users(user_id,nickname,profile_image_key) VALUES (?,'묶음','p')", USER);
        jdbc.update("INSERT INTO refrigerators(refrigerator_id,name,expired_count_month) VALUES (?,'냉장고','2026-09')", USER);
        jdbc.update("INSERT INTO refrigerator_members(refrigerator_id,user_id) VALUES (?,?)", USER, USER);
        jdbc.update("INSERT INTO notification_preferences(user_id,type,is_enabled) VALUES (?,'EXPIRATION',1)", USER);
        jdbc.update("INSERT INTO user_devices(user_device_id,endpoint,p256dh_key,auth_secret_encrypted,encryption_key_version,"
                + "vapid_key_version,created_at,updated_at,user_id) VALUES (?,'https://push.example.com/961001',"
                + "'p256dh','secret','v1','v1',NOW(6),NOW(6),?)", USER, USER);
    }

    @Test
    void findsOnlyLeasedInboxJobsTheUserCanStillReceive() {
        long sendable = inboxJob(961001L, TOKEN, NOW.plusSeconds(30));
        long otherToken = inboxJob(961002L, "other-token", NOW.plusSeconds(30));
        long expiredLease = inboxJob(961003L, TOKEN, NOW);
        long analysis = analysisJob(TOKEN);

        List<PushSendTarget> targets = find(sendable, otherToken, expiredLease, analysis);

        assertThat(targets).singleElement().satisfies(target -> {
            assertThat(target.jobId()).isEqualTo(sendable);
            assertThat(target.endpoint()).isEqualTo("https://push.example.com/961001");
            assertThat(target.userDeviceId()).isEqualTo(USER);
            assertThat(target.subscriptionVersion()).isEqualTo(1L);
            assertThat(target.authSecretEncrypted()).isEqualTo("secret".getBytes());
        });
    }

    @Test
    void excludesJobsWhoseRecipientOrSubscriptionChanged() {
        long job = inboxJob(961001L, TOKEN, NOW.plusSeconds(30));
        assertThat(find(job)).hasSize(1);

        jdbc.update("UPDATE notification_preferences SET is_enabled=0 WHERE user_id=?", USER);
        assertThat(find(job)).isEmpty();
        jdbc.update("UPDATE notification_preferences SET is_enabled=1 WHERE user_id=?", USER);

        jdbc.update("UPDATE refrigerators SET deleted_at=NOW(6) WHERE refrigerator_id=?", USER);
        assertThat(find(job)).isEmpty();
        jdbc.update("UPDATE refrigerators SET deleted_at=NULL WHERE refrigerator_id=?", USER);

        jdbc.update("UPDATE users SET status='WITHDRAWN',deleted_at=NOW(6) WHERE user_id=?", USER);
        assertThat(find(job)).isEmpty();
        jdbc.update("UPDATE users SET status='ACTIVE',deleted_at=NULL WHERE user_id=?", USER);

        jdbc.update("UPDATE user_devices SET subscription_version=2 WHERE user_device_id=?", USER);
        assertThat(find(job)).isEmpty();
        jdbc.update("UPDATE user_devices SET subscription_version=1 WHERE user_device_id=?", USER);

        jdbc.update("DELETE FROM refrigerator_members WHERE user_id=?", USER);
        assertThat(find(job)).isEmpty();
    }

    @Test
    void acceptsOnlyJobsStillHeldByTheSameLease() {
        long held = inboxJob(961001L, TOKEN, NOW.plusSeconds(30));
        long lost = inboxJob(961002L, "other-token", NOW.plusSeconds(30));

        int[] updated = repository.acceptLeasedPushJobs(List.of(
                new AcceptedPushJob(new LeasedJob(held, TOKEN), NOW),
                new AcceptedPushJob(new LeasedJob(lost, TOKEN), NOW)));

        assertThat(updated).containsExactly(1, 0);
        assertThat(jdbc.queryForMap("SELECT status,attempt_count,accepted_at,lease_token FROM push_notifications "
                + "WHERE push_notification_id=?", held))
                .containsEntry("status", "ACCEPTED").containsEntry("attempt_count", 1)
                .containsEntry("accepted_at", NOW).containsEntry("lease_token", null);
        assertThat(jdbc.queryForObject("SELECT status FROM push_notifications WHERE push_notification_id=?", String.class, lost))
                .isEqualTo("PROCESSING");
    }

    private List<PushSendTarget> find(Long... jobIds) {
        List<LeasedJob> jobs = java.util.Arrays.stream(jobIds).map(id -> new LeasedJob(id, TOKEN)).toList();
        return repository.findSendableInboxTargets(jobs, TOKEN, NOW);
    }

    private long inboxJob(long notificationId, String token, LocalDateTime leaseUntil) {
        jdbc.update("INSERT INTO notifications(notification_id,type,title,body,refrigerator_id) VALUES (?,'EXPIRED','알림','본문',?)",
                notificationId, USER);
        jdbc.update("""
                INSERT INTO push_notifications(dispatch_key,kind,user_device_id,subscription_version,payload,status,attempt_count,
                    lease_token,lease_until,expires_at,created_at,updated_at,notification_id,user_id,refrigerator_id)
                VALUES (?,'INBOX',?,1,'{}','PROCESSING',0,?,?,?,?,?,?,?,?)
                """, "INBOX:" + notificationId, USER, token, leaseUntil, NOW.withHour(12), NOW, NOW, notificationId, USER, USER);
        return lastJobId();
    }

    private long analysisJob(String token) {
        jdbc.update("""
                INSERT INTO push_notifications(dispatch_key,kind,user_device_id,subscription_version,payload,status,attempt_count,
                    lease_token,lease_until,expires_at,created_at,updated_at,user_id)
                VALUES ('ANALYSIS:batch','ANALYSIS',?,1,'{}','PROCESSING',0,?,?,?,?,?,?)
                """, USER, token, NOW.plusSeconds(30), NOW.plusHours(1), NOW, NOW, USER);
        return lastJobId();
    }

    private long lastJobId() {
        return jdbc.queryForObject("SELECT MAX(push_notification_id) FROM push_notifications", Long.class);
    }
}
