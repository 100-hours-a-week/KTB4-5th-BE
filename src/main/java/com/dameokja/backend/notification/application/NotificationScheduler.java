package com.dameokja.backend.notification.application;

import com.dameokja.backend.global.util.BusinessTime;
import com.dameokja.backend.notification.infrastructure.ExpirationCheckRepository;
import com.dameokja.backend.refrigerator.application.RefrigeratorService;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

// 배치는 작업 생성까지만 맡고 발송·재시도는 DB 워커가 독립적으로 처리한다.
@Slf4j
@Component
public class NotificationScheduler {
    // 실험에서 냉장고 500개씩 묶어 읽을 때 DB 왕복이 25,001번에서 51번으로 줄고 읽기 시간이 75% 줄었다.
    static final int READ_CHUNK_SIZE = 500;

    private final RefrigeratorService refrigeratorService;
    private final ExpirationNotificationService expirationNotificationService;
    private final ExpirationTargetReader expirationTargetReader;
    private final NotificationRecipientService notificationRecipientService;
    private final NotificationService notificationService;
    private final Clock clock;
    private final boolean expirationPushEnabled;
    private final ExpirationCheckRepository expirationChecks;
    private final boolean expirationKafkaEnabled;

    public NotificationScheduler(RefrigeratorService refrigeratorService,
                                 ExpirationNotificationService expirationNotificationService,
                                 ExpirationTargetReader expirationTargetReader,
                                 NotificationRecipientService notificationRecipientService,
                                 NotificationService notificationService, Clock clock,
                                 @Value("${push.expiration-batch.enabled:true}") boolean expirationPushEnabled,
                                 ExpirationCheckRepository expirationChecks,
                                 @Value("${notification.expiration-kafka.enabled:false}") boolean expirationKafkaEnabled) {
        this.refrigeratorService = refrigeratorService;
        this.expirationNotificationService = expirationNotificationService;
        this.expirationTargetReader = expirationTargetReader;
        this.notificationRecipientService = notificationRecipientService;
        this.notificationService = notificationService;
        this.clock = clock;
        this.expirationPushEnabled = expirationPushEnabled;
        this.expirationChecks = expirationChecks;
        this.expirationKafkaEnabled = expirationKafkaEnabled;
    }

    @Scheduled(cron = "${notification.expiration-batch.cron:0 0 8 * * *}", zone = "Asia/Seoul")
    public void runExpirationNotificationBatch() {
        long startedAtNanos = recordBatchStart();
        LocalDate businessDate = BusinessTime.today(clock);
        List<Long> refrigeratorIds = refrigeratorService.findNotificationTargetRefrigeratorIds();
        int failedRefrigeratorCount = processRefrigerators(refrigeratorIds, businessDate);
        recordGenerationResult(startedAtNanos, refrigeratorIds.size(), failedRefrigeratorCount);
    }

    @Scheduled(cron = "0 0 3 * * *", zone = "Asia/Seoul")
    public void runNotificationCleanup() {
        int deletedRecipients = notificationRecipientService.deleteExcessRecipients();
        int deletedNotifications = notificationService.deleteUnreferencedNotifications();

        log.info("알림 보관 한도 정리를 마쳤습니다. deletedRecipients={}, deletedNotifications={}",
                deletedRecipients, deletedNotifications);
    }

    private long recordBatchStart() {
        long startedAtNanos = System.nanoTime();
        log.info("임박·만료 알림 배치를 시작합니다. startedAt={}", now());
        return startedAtNanos;
    }

    private int processRefrigerators(List<Long> refrigeratorIds, LocalDate businessDate) {
        if (expirationKafkaEnabled) {
            return reserveChecks(refrigeratorIds, businessDate);
        }
        int failedCount = 0;
        for (int from = 0; from < refrigeratorIds.size(); from += READ_CHUNK_SIZE) {
            List<Long> chunk = refrigeratorIds.subList(from, Math.min(from + READ_CHUNK_SIZE, refrigeratorIds.size()));
            failedCount += generateChunk(chunk, businessDate);
        }
        return failedCount;
    }

    //todo: 로깅을 위한 try-catch. 추후 삭제 예정
    private int reserveChecks(List<Long> refrigeratorIds, LocalDate businessDate) {
        int failedCount = 0;
        for (Long refrigeratorId : refrigeratorIds) {
            try {
                expirationChecks.reserve(businessDate, refrigeratorId);
            } catch (RuntimeException exception) {
                failedCount++;
                log.error("냉장고 알림 배치 처리에 실패했습니다. refrigeratorId={}", refrigeratorId, exception);
            }
        }
        return failedCount;
    }

    private int generateChunk(List<Long> refrigeratorIds, LocalDate businessDate) {
        Map<Long, RefrigeratorExpirationTargets> targets;
        try {
            targets = expirationTargetReader.read(refrigeratorIds, businessDate);
        } catch (RuntimeException exception) {
            log.error("냉장고 알림 대상 묶음 조회에 실패했습니다. firstRefrigeratorId={}, size={}",
                    refrigeratorIds.getFirst(), refrigeratorIds.size(), exception);
            return refrigeratorIds.size();
        }
        int failedCount = 0;
        for (Long refrigeratorId : refrigeratorIds) {
            try {
                expirationNotificationService.generate(targets.get(refrigeratorId), businessDate, expirationPushEnabled);
            } catch (RuntimeException exception) {
                failedCount++;
                log.error("냉장고 알림 배치 처리에 실패했습니다. refrigeratorId={}", refrigeratorId, exception);
            }
        }
        return failedCount;
    }

    private void recordGenerationResult(long startedAtNanos, int refrigeratorCount, int failedRefrigeratorCount) {
        long elapsedMillis = Duration.ofNanos(System.nanoTime() - startedAtNanos).toMillis();
        log.info("임박·만료 알림 배치를 마쳤습니다. refrigeratorCount={}, failedRefrigeratorCount={}, elapsedMillis={}",
                refrigeratorCount, failedRefrigeratorCount, elapsedMillis);
    }

    private LocalDateTime now() {
        return BusinessTime.now(clock);
    }
}
