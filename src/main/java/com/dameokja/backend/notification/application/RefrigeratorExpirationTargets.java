package com.dameokja.backend.notification.application;

import com.dameokja.backend.ingredient.infrastructure.ExpiringIngredientRow;
import java.util.List;

// 냉장고 하나의 만료 알림을 만드는 데 필요한 수신자와 재고다. 여러 냉장고를 한 번에 읽은 결과를 냉장고별로 나눈 것이다.
public record RefrigeratorExpirationTargets(Long refrigeratorId, List<Long> recipientIds,
        List<ExpiringIngredientRow> ingredients) {

    static RefrigeratorExpirationTargets empty(Long refrigeratorId) {
        return new RefrigeratorExpirationTargets(refrigeratorId, List.of(), List.of());
    }
}
