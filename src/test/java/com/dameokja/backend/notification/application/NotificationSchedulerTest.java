package com.dameokja.backend.notification.application;

import com.dameokja.backend.notification.infrastructure.ExpirationCheckRepository;
import com.dameokja.backend.refrigerator.application.RefrigeratorService;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.scheduling.annotation.Scheduled;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class NotificationSchedulerTest {
    private final RefrigeratorService refrigeratorService = mock(RefrigeratorService.class);
    private final ExpirationNotificationService expirationNotificationService = mock(ExpirationNotificationService.class);
    private final NotificationRecipientService notificationRecipientService = mock(NotificationRecipientService.class);
    private final NotificationService notificationService = mock(NotificationService.class);
    private final ExpirationTargetReader targetReader = mock(ExpirationTargetReader.class);
    private static final LocalDate SEOUL_TODAY = LocalDate.of(2026, 9, 25);

    @Test
    void runsEveryDayAtEightInSeoul() throws NoSuchMethodException {
        Scheduled scheduled = NotificationScheduler.class.getMethod("runExpirationNotificationBatch").getAnnotation(Scheduled.class);

        assertThat(scheduled.cron()).isEqualTo("${notification.expiration-batch.cron:0 0 8 * * *}");
        assertThat(scheduled.zone()).isEqualTo("Asia/Seoul");
    }

    @Test
    void runsExpirationGenerationWithPushEnabledForEachFridge() {
        when(refrigeratorService.findNotificationTargetRefrigeratorIds()).thenReturn(List.of(1L, 2L));
        stubTargets(List.of(1L, 2L));

        scheduler("2026-09-24T23:00:00Z").runExpirationNotificationBatch();

        InOrder order = inOrder(expirationNotificationService);
        order.verify(expirationNotificationService).generate(targets(1L), SEOUL_TODAY, true);
        order.verify(expirationNotificationService).generate(targets(2L), SEOUL_TODAY, true);
    }

    @Test
    void readsTargetsInChunksOfFiveHundredRefrigerators() {
        List<Long> ids = LongStream.rangeClosed(1, NotificationScheduler.READ_CHUNK_SIZE + 1).boxed().toList();
        when(refrigeratorService.findNotificationTargetRefrigeratorIds()).thenReturn(ids);
        stubTargets(ids.subList(0, NotificationScheduler.READ_CHUNK_SIZE));
        stubTargets(ids.subList(NotificationScheduler.READ_CHUNK_SIZE, ids.size()));

        scheduler("2026-09-24T23:00:00Z").runExpirationNotificationBatch();

        verify(targetReader).read(ids.subList(0, NotificationScheduler.READ_CHUNK_SIZE), SEOUL_TODAY);
        verify(targetReader).read(List.of((long) NotificationScheduler.READ_CHUNK_SIZE + 1), SEOUL_TODAY);
        verify(expirationNotificationService, times(ids.size())).generate(any(RefrigeratorExpirationTargets.class),
                eq(SEOUL_TODAY), eq(true));
    }

    @Test
    void continuesWithOtherRefrigeratorsWhenOneGenerationFails() {
        when(refrigeratorService.findNotificationTargetRefrigeratorIds()).thenReturn(List.of(1L, 2L));
        stubTargets(List.of(1L, 2L));
        doThrow(new IllegalStateException("생성 실패"))
                .when(expirationNotificationService).generate(targets(1L), SEOUL_TODAY, true);

        scheduler("2026-09-24T23:00:00Z").runExpirationNotificationBatch();

        verify(expirationNotificationService).generate(targets(2L), SEOUL_TODAY, true);
    }

    private void stubTargets(List<Long> ids) {
        when(targetReader.read(ids, SEOUL_TODAY)).thenReturn(ids.stream()
                .collect(Collectors.toMap(Function.identity(), this::targets)));
    }

    private RefrigeratorExpirationTargets targets(Long refrigeratorId) {
        return new RefrigeratorExpirationTargets(refrigeratorId, List.of(refrigeratorId), List.of());
    }

    @Test
    void abortsBeforeGenerationAndPushWhenTargetLookupFails() {
        RuntimeException failure = new IllegalStateException("대상 조회 실패");
        when(refrigeratorService.findNotificationTargetRefrigeratorIds()).thenThrow(failure);

        assertThatThrownBy(() -> scheduler("2026-09-24T23:00:00Z").runExpirationNotificationBatch())
                .isSameAs(failure);

        verifyNoInteractions(expirationNotificationService);
    }

    @Test
    void skipsGenerationWhenTargetListIsEmpty() {
        when(refrigeratorService.findNotificationTargetRefrigeratorIds()).thenReturn(List.of());

        scheduler("2026-09-24T23:00:00Z").runExpirationNotificationBatch();

        verifyNoInteractions(expirationNotificationService);
    }

    @Test
    void stillGeneratesInboxNotificationsWhenPushIsDisabled() {
        when(refrigeratorService.findNotificationTargetRefrigeratorIds()).thenReturn(List.of(1L, 2L));
        stubTargets(List.of(1L, 2L));
        Clock clock = Clock.fixed(Instant.parse("2026-09-24T23:00:00Z"), ZoneOffset.UTC);
        NotificationScheduler scheduler = new NotificationScheduler(
                refrigeratorService, expirationNotificationService, targetReader, notificationRecipientService, notificationService, clock, false, mock(ExpirationCheckRepository.class), false);

        scheduler.runExpirationNotificationBatch();

        verify(expirationNotificationService).generate(targets(1L), SEOUL_TODAY, false);
        verify(expirationNotificationService).generate(targets(2L), SEOUL_TODAY, false);
    }

    @Test
    void cleansUpAtThreeInSeoulEvenWhenPushIsDisabled() throws NoSuchMethodException {
        Scheduled scheduled = NotificationScheduler.class.getMethod("runNotificationCleanup").getAnnotation(Scheduled.class);
        assertThat(scheduled.cron()).isEqualTo("0 0 3 * * *");
        assertThat(scheduled.zone()).isEqualTo("Asia/Seoul");
        Clock clock = Clock.fixed(Instant.parse("2026-09-24T18:00:00Z"), ZoneOffset.UTC);
        NotificationScheduler scheduler = new NotificationScheduler(
                refrigeratorService, expirationNotificationService, targetReader, notificationRecipientService, notificationService, clock, false, mock(ExpirationCheckRepository.class), false);

        scheduler.runNotificationCleanup();

        InOrder order = inOrder(notificationRecipientService, notificationService);
        order.verify(notificationRecipientService).deleteExcessRecipients();
        order.verify(notificationService).deleteUnreferencedNotifications();
        verifyNoInteractions(refrigeratorService, expirationNotificationService);
    }

    @Test
    void stopsBeforeBodyCleanupWhenRecipientCleanupFails() {
        RuntimeException failure = new IllegalStateException("수신자 정리 실패");
        when(notificationRecipientService.deleteExcessRecipients()).thenThrow(failure);

        assertThatThrownBy(() -> scheduler("2026-09-24T18:00:00Z").runNotificationCleanup()).isSameAs(failure);

        verifyNoInteractions(notificationService);
    }

    // UTC Clock을 주입해도 배치 내부 시각은 서울 기준으로 계산한다.
    private NotificationScheduler scheduler(String utcInstant) {
        Clock clock = Clock.fixed(Instant.parse(utcInstant), ZoneOffset.UTC);
        return new NotificationScheduler(
                refrigeratorService, expirationNotificationService, targetReader, notificationRecipientService, notificationService, clock, true, mock(ExpirationCheckRepository.class), false);
    }
}
