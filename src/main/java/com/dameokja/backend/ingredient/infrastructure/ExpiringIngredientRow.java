package com.dameokja.backend.ingredient.infrastructure;

import java.time.LocalDate;

// 알림 문구에 필요한 값만 담는다. 엔티티로 읽으면 쓰지 않는 컬럼과 변경 감지용 스냅샷까지 만든다.
public record ExpiringIngredientRow(Long refrigeratorId, Long ownerId, String name, LocalDate expirationDate) {
}
