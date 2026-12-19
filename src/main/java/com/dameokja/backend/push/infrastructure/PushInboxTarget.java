package com.dameokja.backend.push.infrastructure;

import com.dameokja.backend.notification.domain.NotificationType;

// 발송 작업을 만드는 데 필요한 값만 담는다. 알림·구독 엔티티를 통째로 읽으면 쓰지 않는 컬럼과 스냅샷까지 만든다.
public record PushInboxTarget(Long notificationId, Long refrigeratorId, NotificationType type, String title, String body,
        Long userId, Long userDeviceId, Long subscriptionVersion) {
}
