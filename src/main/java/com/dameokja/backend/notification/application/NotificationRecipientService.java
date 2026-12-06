package com.dameokja.backend.notification.application;

import com.dameokja.backend.notification.domain.Notification;
import com.dameokja.backend.notification.domain.NotificationChanged;
import com.dameokja.backend.notification.domain.NotificationRecipient;
import com.dameokja.backend.notification.infrastructure.NotificationRecipientCleanupRepository;
import com.dameokja.backend.notification.infrastructure.NotificationRecipientRepository;
import com.dameokja.backend.user.domain.User;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
public class NotificationRecipientService {
    private static final int NOTIFICATION_KEEP_LIMIT = 99;

    private final NotificationRecipientRepository notificationRecipientRepository;
    private final NotificationRecipientCleanupRepository cleanupRepository;
    private final ApplicationEventPublisher eventPublisher;
    // 순위 계산 한 번에 다루는 회원 수
    private final int cleanupUserPageSize;
    // 한 번에 지우고 바로 커밋하는 수신 기록 수
    private final int cleanupDeleteChunkSize;

    public NotificationRecipientService(NotificationRecipientRepository notificationRecipientRepository,
            NotificationRecipientCleanupRepository cleanupRepository, ApplicationEventPublisher eventPublisher,
            @Value("${notification.cleanup.user-page-size:500}") int cleanupUserPageSize,
            @Value("${notification.cleanup.delete-chunk-size:1000}") int cleanupDeleteChunkSize) {
        this.notificationRecipientRepository = notificationRecipientRepository;
        this.cleanupRepository = cleanupRepository;
        this.eventPublisher = eventPublisher;
        this.cleanupUserPageSize = cleanupUserPageSize;
        this.cleanupDeleteChunkSize = cleanupDeleteChunkSize;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void saveRecipients(Notification notification, List<User> users) {
        List<NotificationRecipient> recipients = users.stream()
                .map(user -> new NotificationRecipient(notification, user))
                .toList();
        notificationRecipientRepository.saveAll(recipients);
        users.stream()
                .map(user -> new NotificationChanged(
                        user.getId(),
                        notification.getRefrigerator().getId()))
                .forEach(eventPublisher::publishEvent);
    }

    /**
     * 회원 500명 단위로 보관 한도를 넘은 수신 기록을 찾고, 1,000개씩 지우며 바로 커밋한다.
     * 전체를 한 트랜잭션으로 지우던 방식은 정리하는 동안 읽음 처리 요청을 수십 초 막았다.
     *
     * 원자성은 묶음 단위다. 한 회원 범위가 실패해도 기록을 남기고 다음 범위를 계속 정리한다.
     * 실패한 범위의 남은 행은 다음 날 정리가 다시 지운다.
     *
     * 순위를 계산한 뒤 지우기 전 사이에 남길 기록이 다른 요청으로 지워지면(냉장고 탈퇴 등),
     * 한도 경계의 기록 하나가 함께 지워질 수 있다. 삭제 문장에서 순위를 다시 계산하면 그동안 다시 행을 잠가
     * 이 변경의 목적(사용자 요청을 막지 않음)을 잃으므로 이 드문 경우는 허용한다.
     */
    public int deleteExcessRecipients() {
        int deletedCount = 0;
        int failedPageCount = 0;
        long afterUserId = 0;
        List<Long> userIds;
        do {
            userIds = cleanupRepository.findRecipientUserIdsAfter(afterUserId, cleanupUserPageSize);
            if (userIds.isEmpty()) {
                break;
            }
            try {
                deletedCount += deleteExcessRecipients(userIds.getFirst(), userIds.getLast());
            } catch (RuntimeException exception) {
                failedPageCount++;
                log.error("알림 보관 한도 정리 중 회원 범위 하나를 건너뜁니다. fromUserId={}, toUserId={}",
                        userIds.getFirst(), userIds.getLast(), exception);
            }
            afterUserId = userIds.getLast();
        } while (userIds.size() == cleanupUserPageSize);
        if (failedPageCount > 0) {
            log.error("알림 보관 한도 정리에서 실패한 회원 범위가 있습니다. failedPageCount={}, deletedRecipients={}",
                    failedPageCount, deletedCount);
        }
        return deletedCount;
    }

    private int deleteExcessRecipients(long fromUserId, long toUserId) {
        List<Long> excessIds = cleanupRepository.findExcessRecipientIds(fromUserId, toUserId, NOTIFICATION_KEEP_LIMIT);
        int deletedCount = 0;
        for (int from = 0; from < excessIds.size(); from += cleanupDeleteChunkSize) {
            deletedCount += cleanupRepository.deleteByIds(
                    excessIds.subList(from, Math.min(excessIds.size(), from + cleanupDeleteChunkSize)));
        }
        return deletedCount;
    }
}
