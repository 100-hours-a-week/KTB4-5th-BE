package com.dameokja.backend.notification.application;

import com.dameokja.backend.notification.domain.Notification;
import com.dameokja.backend.notification.domain.NotificationChanged;
import com.dameokja.backend.notification.domain.NotificationRecipient;
import com.dameokja.backend.notification.infrastructure.NotificationRecipientCleanupRepository;
import com.dameokja.backend.notification.infrastructure.NotificationRecipientRepository;
import com.dameokja.backend.user.domain.User;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class NotificationRecipientService {
    private static final int NOTIFICATION_KEEP_LIMIT = 99;
    // 순위 계산 한 번에 다루는 회원 수와, 한 번에 지우고 커밋하는 행 수다.
    static final int CLEANUP_USER_PAGE_SIZE = 500;
    static final int CLEANUP_DELETE_CHUNK_SIZE = 1_000;

    private final NotificationRecipientRepository notificationRecipientRepository;
    private final NotificationRecipientCleanupRepository cleanupRepository;
    private final ApplicationEventPublisher eventPublisher;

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
     * 대신 중간에 실패하면 이미 커밋한 묶음은 지워진 채로 남는다. 남은 행은 다음 날 정리에서 다시 지운다.
     */
    public int deleteExcessRecipients() {
        int deletedCount = 0;
        long afterUserId = 0;
        List<Long> userIds;
        do {
            userIds = cleanupRepository.findRecipientUserIdsAfter(afterUserId, CLEANUP_USER_PAGE_SIZE);
            if (userIds.isEmpty()) {
                break;
            }
            List<Long> excessIds = cleanupRepository.findExcessRecipientIds(userIds.getFirst(), userIds.getLast(),
                    NOTIFICATION_KEEP_LIMIT);
            for (int from = 0; from < excessIds.size(); from += CLEANUP_DELETE_CHUNK_SIZE) {
                deletedCount += cleanupRepository.deleteByIds(
                        excessIds.subList(from, Math.min(excessIds.size(), from + CLEANUP_DELETE_CHUNK_SIZE)));
            }
            afterUserId = userIds.getLast();
        } while (userIds.size() == CLEANUP_USER_PAGE_SIZE);
        return deletedCount;
    }
}
