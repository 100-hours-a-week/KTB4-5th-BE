package com.dameokja.backend.push.infrastructure;

import com.dameokja.backend.notification.domain.Notification;
import com.dameokja.backend.notification.domain.NotificationType;
import com.dameokja.backend.push.domain.PushNotification;
import com.dameokja.backend.push.domain.UserDevice;
import com.dameokja.backend.support.MySqlJpaTest;
import java.time.LocalDateTime;
import java.util.List;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

class PushTargetQueryTest extends MySqlJpaTest {
    private static final LocalDateTime SEOUL_TODAY_START = LocalDateTime.of(2026, 9, 25, 0, 0);
    private static final LocalDateTime SEND_AT = LocalDateTime.of(2026, 9, 25, 8, 0);

    @Autowired PushNotificationRepository pushNotificationRepository;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void seed() {
        jdbc.update("INSERT INTO users(user_id,nickname,profile_image_key) VALUES "
                + "(950001,'푸시대상','p'),(950002,'수신끔','p'),(950003,'구독해제','p')");
        jdbc.update("INSERT INTO refrigerators(refrigerator_id,name,expired_count_month) VALUES (950001,'냉장고','2026-09')");
        // 레시피 설정은 만료 푸시 대상에 영향을 주지 않아야 한다. (둘 다 켬: 중복 없음, 만료만 끔: 제외)
        jdbc.update("INSERT INTO notification_preferences(user_id,type,is_enabled) VALUES "
                + "(950001,'EXPIRATION',1),(950001,'RECIPE',1),(950002,'EXPIRATION',0),(950002,'RECIPE',1),"
                + "(950003,'EXPIRATION',1),(950003,'RECIPE',0)");
        device(950001, 950001, "ACTIVE");
        device(950002, 950001, "ACTIVE");
        device(950003, 950002, "ACTIVE");
        device(950004, 950003, "DISABLED");
        notification(950001, "EXPIRED", "2026-09-25 08:00:00");
        notification(950002, "EXPIRING", "2026-09-25 08:00:00");
        notification(950003, "MEMBER_JOINED", "2026-09-25 08:00:00");
        notification(950004, "EXPIRED", "2026-09-24 08:00:00");
        notification(950005, "MEMBER_LEFT", "2026-09-25 08:00:00");
        notification(950006, "MEMBER_KICKED", "2026-09-25 08:00:00");
    }

    @Test
    void findsTodayExpirationNotificationsForEnabledRecipientsActiveDevices() {
        assertThat(findTargets())
                .extracting(PushInboxTarget::notificationId, PushInboxTarget::userDeviceId)
                .containsExactlyInAnyOrder(tuple(950001L, 950001L), tuple(950001L, 950002L),
                        tuple(950002L, 950001L), tuple(950002L, 950002L));
    }

    @Test
    void excludesTargetWhoseJobAlreadyExistsForCurrentSubscriptionVersion() {
        Notification notification = entityManager.find(Notification.class, 950001L);
        UserDevice device = entityManager.find(UserDevice.class, 950001L);
        pushNotificationRepository.save(PushNotification.inbox(
                notification, device.getUser(), device, "{}", SEND_AT, SEND_AT.withHour(12)));
        entityManager.flush();

        assertThat(findTargets())
                .extracting(PushInboxTarget::notificationId, PushInboxTarget::userDeviceId)
                .containsExactlyInAnyOrder(tuple(950001L, 950002L), tuple(950002L, 950001L), tuple(950002L, 950002L));
    }

    // 작업 생성에 쓰는 값(알림 문구·냉장고 ID, 구독 버전·소유자)을 한 번의 조회에서 값으로 받는다.
    @Test
    void loadsEverythingNeededForJobCreationInOneQuery() {
        flushAndClear();
        Statistics statistics = entityManager.getEntityManagerFactory()
                .unwrap(SessionFactory.class).getStatistics();
        statistics.clear();

        assertThat(findTargets()).filteredOn(target -> target.notificationId() == 950001L
                        && target.userDeviceId() == 950001L)
                .singleElement()
                .isEqualTo(new PushInboxTarget(950001L, 950001L, NotificationType.EXPIRED, "알림", "본문",
                        950001L, 950001L, 1L));
        assertThat(statistics.getPrepareStatementCount()).isEqualTo(1);
        assertThat(statistics.getEntityLoadCount()).isZero();
    }

    @Test
    void findsTargetsOnlyForRequestedRefrigeratorsAndTheirRefrigeratorIds() {
        assertThat(pushNotificationRepository.findExpirationNotificationRefrigeratorIds(
                SEOUL_TODAY_START, SEOUL_TODAY_START.plusDays(1))).containsExactly(950001L);
        assertThat(pushNotificationRepository.findInboxPushTargetsByRefrigerators(List.of(950001L),
                SEOUL_TODAY_START, SEOUL_TODAY_START.plusDays(1))).hasSize(4);
        assertThat(pushNotificationRepository.findInboxPushTargetsByRefrigerators(List.of(950002L),
                SEOUL_TODAY_START, SEOUL_TODAY_START.plusDays(1))).isEmpty();
    }

    private List<PushInboxTarget> findTargets() {
        return pushNotificationRepository.findInboxPushTargets(
                SEOUL_TODAY_START, SEOUL_TODAY_START.plusDays(1));
    }

    private void device(long deviceId, long userId, String status) {
        jdbc.update("INSERT INTO user_devices(user_device_id,endpoint,p256dh_key,auth_secret_encrypted,"
                + "encryption_key_version,vapid_key_version,status,created_at,updated_at,user_id) "
                + "VALUES (?,?,'p256dh','secret','v1','v1',?,NOW(6),NOW(6),?)",
                deviceId, "https://push.example.com/" + deviceId, status, userId);
    }

    // 서울 8시에 알림·수신자 저장이 완료된 상태에서 푸시 대상을 조회하기 위한 데이터다.
    private void notification(long notificationId, String type, String createdAt) {
        jdbc.update("INSERT INTO notifications(notification_id,type,title,body,refrigerator_id,created_at,updated_at) "
                + "VALUES (?,?,'알림','본문',950001,?,?)", notificationId, type, createdAt, createdAt);
        jdbc.update("INSERT INTO notification_recipients(notification_id,user_id) VALUES (?,950001),(?,950002),(?,950003)",
                notificationId, notificationId, notificationId);
    }
}
