package com.dameokja.backend.notification.application;

import com.dameokja.backend.global.util.BusinessTime;
import com.dameokja.backend.ingredient.application.IngredientExpirationService;
import com.dameokja.backend.ingredient.infrastructure.ExpiringIngredientRow;
import com.dameokja.backend.notification.domain.Notification;
import com.dameokja.backend.notification.infrastructure.NotificationRepository;
import com.dameokja.backend.push.application.PushNotificationCreationService;
import com.dameokja.backend.refrigerator.application.RefrigeratorService;
import com.dameokja.backend.refrigerator.domain.Refrigerator;
import com.dameokja.backend.refrigerator.domain.RefrigeratorMember;
import com.dameokja.backend.user.domain.User;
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
    private final RefrigeratorService refrigeratorService;
    private final IngredientExpirationService ingredientExpirationService;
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
        List<RefrigeratorMember> members = refrigeratorService.findNotificationRecipients(refrigeratorId);
        if (members.isEmpty()) {
            return;
        }

        Refrigerator refrigerator = members.getFirst().getRefrigerator();

        List<ExpiringIngredientRow> ingredients =
                ingredientExpirationService.findNotificationTargets(refrigeratorId, businessDate);
        Map<Long, List<ExpiringIngredientRow>> ingredientsByOwner = ingredients.stream()
                .collect(Collectors.groupingBy(ExpiringIngredientRow::ownerId));
        List<Long> notificationIds = new ArrayList<>();
        for (RefrigeratorMember member : members) {
            User owner = member.getUser();
            List<ExpiringIngredientRow> ownedIngredients = ingredientsByOwner.getOrDefault(owner.getId(), List.of());
            List<Notification> notifications = createNotifications(refrigerator, ownedIngredients, businessDate);
            for (Notification notification : notifications) {
                notificationIds.add(saveNotification(notification, owner));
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
