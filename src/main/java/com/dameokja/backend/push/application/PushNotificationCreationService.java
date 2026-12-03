package com.dameokja.backend.push.application;

import com.dameokja.backend.global.util.BusinessTime;
import com.dameokja.backend.notification.domain.Notification;
import com.dameokja.backend.push.domain.PushNotification;
import com.dameokja.backend.push.domain.UserDevice;
import com.dameokja.backend.push.infrastructure.PushInboxTarget;
import com.dameokja.backend.push.infrastructure.PushJobBatchWriter;
import com.dameokja.backend.push.infrastructure.PushNotificationRepository;
import com.dameokja.backend.refrigerator.domain.Refrigerator;
import com.dameokja.backend.user.domain.User;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
@RequiredArgsConstructor
public class PushNotificationCreationService {
    // 8시 알림이 12시를 넘겨 도착하면 이미 늦은 정보이므로 서울 기준 당일 정오까지만 보낸다.
    public static final LocalTime SEND_DEADLINE = LocalTime.NOON;
    // 실험에서 냉장고 100개씩 묶어 DTO로 읽을 때 푸시 대상 조회가 16.1초에서 1.45초로 줄었다.
    static final int TARGET_CHUNK_SIZE = 100;

    private final PushNotificationRepository pushNotificationRepository;
    private final PushJobBatchWriter pushJobBatchWriter;
    private final ObjectMapper objectMapper;
    private final EntityManager entityManager;
    private final Clock clock;

    @Transactional(propagation = Propagation.MANDATORY)
    public void createExpirationJobs(List<Long> notificationIds, LocalDate businessDate) {
        LocalDateTime now = BusinessTime.now(clock);
        List<PushInboxTarget> targets = pushNotificationRepository.findInboxPushTargetsByNotificationIds(notificationIds);
        saveJobs(targets, now, businessDate.atTime(SEND_DEADLINE));
    }

    // 하루 치 알림 전체를 한 번에 읽으면 메모리를 크게 잡으므로 냉장고 100개씩 나눠 읽고 저장한다.
    @Transactional
    public int createExpirationJobs() {
        LocalDateTime now = BusinessTime.now(clock);
        LocalDate today = now.toLocalDate();
        LocalDateTime from = today.atStartOfDay();
        LocalDateTime to = today.plusDays(1).atStartOfDay();
        List<Long> refrigeratorIds = pushNotificationRepository.findExpirationNotificationRefrigeratorIds(from, to);
        int created = 0;
        for (int index = 0; index < refrigeratorIds.size(); index += TARGET_CHUNK_SIZE) {
            List<Long> chunk = refrigeratorIds.subList(index, Math.min(index + TARGET_CHUNK_SIZE, refrigeratorIds.size()));
            List<PushInboxTarget> targets = pushNotificationRepository.findInboxPushTargetsByRefrigerators(chunk, from, to);
            saveJobs(targets, now, today.atTime(SEND_DEADLINE));
            created += targets.size();
        }
        return created;
    }

    private void saveJobs(List<PushInboxTarget> targets, LocalDateTime now, LocalDateTime expiresAt) {
        List<PushNotification> jobs = targets.stream()
                .map(target -> PushNotification.inbox(
                        entityManager.getReference(Notification.class, target.notificationId()),
                        entityManager.getReference(User.class, target.userId()),
                        entityManager.getReference(UserDevice.class, target.userDeviceId()),
                        entityManager.getReference(Refrigerator.class, target.refrigeratorId()),
                        target.subscriptionVersion(), objectMapper.writeValueAsString(PushPayload.from(target)),
                        now, expiresAt))
                .toList();
        pushJobBatchWriter.insertAll(jobs, now);
    }
}
