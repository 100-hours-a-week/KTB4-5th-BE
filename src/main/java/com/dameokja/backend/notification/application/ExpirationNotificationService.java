package com.dameokja.backend.notification.application;

import com.dameokja.backend.global.util.BusinessTime;
import com.dameokja.backend.ingredient.infrastructure.ExpiringIngredientRow;
import com.dameokja.backend.notification.domain.Notification;
import com.dameokja.backend.notification.infrastructure.NotificationRepository;
import com.dameokja.backend.push.application.PushNotificationCreationService;
import com.dameokja.backend.refrigerator.domain.Refrigerator;
import com.dameokja.backend.user.domain.User;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ExpirationNotificationService {
    private final ExpirationTargetReader targetReader;
    private final EntityManager entityManager;
    private final ExpirationNotificationFactory notificationFactory;
    private final NotificationRepository notificationRepository;
    private final NotificationRecipientService notificationRecipientService;
    private final PushNotificationCreationService pushNotificationCreationService;
    private final Clock clock;

    @Transactional
    public void generate(Long refrigeratorId, boolean pushEnabled) {
        generate(refrigeratorId, BusinessTime.today(clock), pushEnabled);
    }

    @Transactional
    public void generate(Long refrigeratorId, LocalDate businessDate, boolean pushEnabled) {
        generate(targetReader.read(List.of(refrigeratorId), businessDate).get(refrigeratorId), businessDate, pushEnabled);
    }

    // 묶어 읽은 결과를 받아 쓰기만 냉장고마다 트랜잭션으로 나눈다. 한 냉장고의 실패가 다른 냉장고를 되돌리지 않는다.
    @Transactional
    public void generate(RefrigeratorExpirationTargets targets, LocalDate businessDate, boolean pushEnabled) {
        if (targets.recipientIds().isEmpty()) {
            return;
        }
        Refrigerator refrigerator = entityManager.getReference(Refrigerator.class, targets.refrigeratorId());
        Map<Long, List<ExpiringIngredientRow>> ingredientsByOwner = targets.ingredients().stream()
                .collect(Collectors.groupingBy(ExpiringIngredientRow::ownerId));
        List<Long> notificationIds = new ArrayList<>();
        for (Long recipientId : targets.recipientIds()) {
            List<ExpiringIngredientRow> ownedIngredients = ingredientsByOwner.getOrDefault(recipientId, List.of());
            for (Notification notification : createNotifications(refrigerator, ownedIngredients, businessDate)) {
                notificationIds.add(saveNotification(notification, entityManager.getReference(User.class, recipientId)));
            }
        }
        if (pushEnabled && !notificationIds.isEmpty()) {
            pushNotificationCreationService.createExpirationJobs(notificationIds, businessDate);
        }
    }

    private List<Notification> createNotifications(Refrigerator refrigerator, List<ExpiringIngredientRow> ingredients,
            LocalDate businessDate) {
        List<ExpiringIngredientRow> expiringSoonIngredients = new ArrayList<>();
        List<ExpiringIngredientRow> expiredIngredients = new ArrayList<>();
        for (ExpiringIngredientRow ingredient : ingredients) {
            if (ingredient.expirationDate().isBefore(businessDate)) {
                expiredIngredients.add(ingredient);
            } else {
                expiringSoonIngredients.add(ingredient);
            }
        }

        List<Notification> notifications = new ArrayList<>();
        if (!expiringSoonIngredients.isEmpty()) {
            notifications.add(notificationFactory.create(refrigerator, expiringSoonIngredients, businessDate));
        }
        if (!expiredIngredients.isEmpty()) {
            notifications.add(notificationFactory.create(refrigerator, expiredIngredients, businessDate));
        }
        return notifications;
    }

    private Long saveNotification(Notification notification, User owner) {
        Notification savedNotification = notificationRepository.save(notification);
        notificationRecipientService.saveRecipients(savedNotification, List.of(owner));
        return savedNotification.getId();
    }
}
