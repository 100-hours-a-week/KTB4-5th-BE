package com.dameokja.backend.notification.application;

import com.dameokja.backend.ingredient.infrastructure.ExpiringIngredientRow;
import java.util.List;
import java.util.Map;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

class ExpirationTargetReaderTest extends NotificationGenerationTestSupport {
    private static final long SECOND_FRIDGE = 970002L;
    private static final long EMPTY_FRIDGE = 970003L;
    private static final long SECOND_USER = 970002L;

    @Autowired ExpirationTargetReader reader;

    @Test
    void readsSeveralRefrigeratorsWithOneQueryEachForMembersAndIngredients() {
        refrigerator(SECOND_FRIDGE);
        member(SECOND_USER, SECOND_FRIDGE, true);
        refrigerator(EMPTY_FRIDGE);
        ingredient(970101L, FRIDGE, "우유", 1);
        ingredient(970102L, SECOND_FRIDGE, "두부", -1, SECOND_USER);
        ingredient(970103L, SECOND_FRIDGE, "버터", 30, SECOND_USER);
        Statistics statistics = entityManager.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        statistics.clear();

        Map<Long, RefrigeratorExpirationTargets> targets =
                reader.read(List.of(FRIDGE, SECOND_FRIDGE, EMPTY_FRIDGE), TODAY);

        assertThat(statistics.getPrepareStatementCount()).isEqualTo(2);
        assertThat(targets.get(FRIDGE).recipientIds()).containsExactly(USER);
        assertThat(targets.get(FRIDGE).ingredients()).extracting(ExpiringIngredientRow::name).containsExactly("우유");
        assertThat(targets.get(SECOND_FRIDGE).recipientIds()).containsExactly(SECOND_USER);
        assertThat(targets.get(SECOND_FRIDGE).ingredients()).extracting(ExpiringIngredientRow::name).containsExactly("두부");
        assertThat(targets.get(EMPTY_FRIDGE).recipientIds()).isEmpty();
        assertThat(targets.get(EMPTY_FRIDGE).ingredients()).isEmpty();
    }
}
