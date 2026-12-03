package com.dameokja.backend.notification.application;

import com.dameokja.backend.ingredient.application.IngredientExpirationService;
import com.dameokja.backend.ingredient.infrastructure.ExpiringIngredientRow;
import com.dameokja.backend.refrigerator.application.RefrigeratorService;
import com.dameokja.backend.refrigerator.infrastructure.NotificationRecipientRow;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

// 냉장고마다 구성원·재고를 따로 조회하면 냉장고 수만큼 DB를 오가므로, 여러 냉장고를 IN 조회 두 번으로 읽는다.
@Component
@RequiredArgsConstructor
public class ExpirationTargetReader {
    private final RefrigeratorService refrigeratorService;
    private final IngredientExpirationService ingredientExpirationService;

    @Transactional(readOnly = true)
    public Map<Long, RefrigeratorExpirationTargets> read(List<Long> refrigeratorIds, LocalDate businessDate) {
        Map<Long, List<Long>> recipientIds = refrigeratorService.findNotificationRecipientIds(refrigeratorIds).stream()
                .collect(Collectors.groupingBy(NotificationRecipientRow::refrigeratorId,
                        Collectors.mapping(NotificationRecipientRow::userId, Collectors.toList())));
        Map<Long, List<ExpiringIngredientRow>> ingredients = ingredientExpirationService
                .findNotificationTargets(refrigeratorIds, businessDate).stream()
                .collect(Collectors.groupingBy(ExpiringIngredientRow::refrigeratorId));
        return refrigeratorIds.stream().collect(Collectors.toMap(Function.identity(),
                id -> new RefrigeratorExpirationTargets(id, recipientIds.getOrDefault(id, List.of()),
                        ingredients.getOrDefault(id, List.of()))));
    }
}
