package com.dameokja.backend.push.application;

import com.dameokja.backend.notification.domain.Notification;
import com.dameokja.backend.notification.domain.NotificationType;
import com.dameokja.backend.push.domain.PushNotification;
import com.dameokja.backend.push.domain.PushNotificationStatus;
import com.dameokja.backend.push.domain.UserDevice;
import com.dameokja.backend.push.infrastructure.PushInboxTarget;
import com.dameokja.backend.push.infrastructure.PushJobBatchWriter;
import com.dameokja.backend.push.infrastructure.PushNotificationRepository;
import com.dameokja.backend.refrigerator.domain.Refrigerator;
import com.dameokja.backend.user.domain.User;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.stream.LongStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PushNotificationCreationServiceTest {
    private static final LocalDateTime SEND_AT = LocalDateTime.of(2026, 9, 25, 8, 0);
    private static final LocalDateTime TODAY_START = LocalDateTime.of(2026, 9, 25, 0, 0);

    private final PushNotificationRepository pushNotificationRepository = mock(PushNotificationRepository.class);
    // 서버 Clock의 시간대와 상관없이 서울 기준으로 계산하는지 보려고 UTC Clock을 쓴다. (서울 2026-09-25 08:00)
    private final Clock clock = Clock.fixed(Instant.parse("2026-09-24T23:00:00Z"), ZoneOffset.UTC);
    private final PushJobBatchWriter pushJobBatchWriter = mock(PushJobBatchWriter.class);
    private final EntityManager entityManager = mock(EntityManager.class);
    private final PushNotificationCreationService service = new PushNotificationCreationService(
            pushNotificationRepository, pushJobBatchWriter, JsonMapper.builder().build(), entityManager, clock);
    private final User recipient = mock(User.class);

    @BeforeEach
    void references() {
        when(entityManager.getReference(eq(Notification.class), any())).thenReturn(mock(Notification.class));
        when(entityManager.getReference(eq(User.class), any())).thenReturn(recipient);
        when(entityManager.getReference(eq(UserDevice.class), any())).thenReturn(mock(UserDevice.class));
        when(entityManager.getReference(eq(Refrigerator.class), any())).thenReturn(mock(Refrigerator.class));
    }

    @Test
    void createsPendingJobsForSeoulTodayTargetsWithSeoulNoonDeadline() {
        when(pushNotificationRepository.findInboxPushTargetsByNotificationIds(List.of(7L)))
                .thenReturn(List.of(target(7L)));

        service.createExpirationJobs(List.of(7L), LocalDate.of(2026, 9, 25));

        ArgumentCaptor<List<PushNotification>> saved = ArgumentCaptor.captor();
        verify(pushJobBatchWriter).insertAll(saved.capture(), eq(SEND_AT));
        assertThat(saved.getValue()).hasSize(1);
        PushNotification job = saved.getValue().getFirst();
        assertThat(job.getStatus()).isEqualTo(PushNotificationStatus.PENDING);
        assertThat(job.getUser()).isSameAs(recipient);
        assertThat(job.getSubscriptionVersion()).isEqualTo(2L);
        assertThat(job.getNextAttemptAt()).isEqualTo(SEND_AT);
        assertThat(job.getExpiresAt()).isEqualTo(LocalDateTime.of(2026, 9, 25, 12, 0));
        assertThat(job.getPayload()).isEqualTo("{\"notificationId\":7,\"refrigeratorId\":3,"
                + "\"type\":\"EXPIRING_SOON\",\"title\":\"임박 알림\",\"body\":\"우유가 곧 만료돼요\"}");
    }

    @Test
    void savesJobsThroughBatchWriterInsteadOfPerRowSave() {
        when(pushNotificationRepository.findInboxPushTargetsByNotificationIds(List.of(7L))).thenReturn(List.of());

        service.createExpirationJobs(List.of(7L), LocalDate.of(2026, 9, 25));

        verify(pushJobBatchWriter).insertAll(List.of(), SEND_AT);
        verify(pushNotificationRepository, never()).save(any());
    }

    @Test
    void readsTodayTargetsInChunksOfOneHundredRefrigerators() {
        List<Long> refrigeratorIds = LongStream.rangeClosed(1, PushNotificationCreationService.TARGET_CHUNK_SIZE + 1)
                .boxed().toList();
        when(pushNotificationRepository.findExpirationNotificationRefrigeratorIds(TODAY_START, TODAY_START.plusDays(1)))
                .thenReturn(refrigeratorIds);
        when(pushNotificationRepository.findInboxPushTargetsByRefrigerators(anyList(), eq(TODAY_START),
                eq(TODAY_START.plusDays(1)))).thenReturn(List.of(target(7L)));

        int created = service.createExpirationJobs();

        verify(pushNotificationRepository).findInboxPushTargetsByRefrigerators(
                refrigeratorIds.subList(0, PushNotificationCreationService.TARGET_CHUNK_SIZE),
                TODAY_START, TODAY_START.plusDays(1));
        verify(pushNotificationRepository).findInboxPushTargetsByRefrigerators(
                List.of((long) PushNotificationCreationService.TARGET_CHUNK_SIZE + 1), TODAY_START, TODAY_START.plusDays(1));
        assertThat(created).isEqualTo(2);
    }

    private PushInboxTarget target(Long notificationId) {
        return new PushInboxTarget(notificationId, 3L, NotificationType.EXPIRING, "임박 알림", "우유가 곧 만료돼요",
                1L, 5L, 2L);
    }
}
