package com.dameokja.backend.refrigerator.infrastructure;

// 알림 생성은 수신자 ID만 쓰므로 구성원·회원·냉장고 엔티티를 함께 불러오지 않는다.
public record NotificationRecipientRow(Long refrigeratorId, Long userId) {
}
