package com.dameokja.backend.ingredient.infrastructure;

import com.dameokja.backend.refrigerator.domain.Refrigerator;
import com.dameokja.backend.refrigerator.infrastructure.RefrigeratorRepository;
import com.dameokja.backend.support.MySqlJpaTest;
import com.dameokja.backend.user.domain.User;
import com.dameokja.backend.user.infrastructure.UserRepository;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

class ExpiringIngredientQueryTest extends MySqlJpaTest {
    private static final LocalDate THROUGH = LocalDate.of(2026, 9, 28);

    @Autowired IngredientRepository ingredientRepository;
    @Autowired UserRepository userRepository;
    @Autowired RefrigeratorRepository refrigeratorRepository;
    @Autowired JdbcTemplate jdbc;

    private Long ownerId;
    private Long refrigeratorId;

    @BeforeEach
    void setUp() {
        ownerId = userRepository.save(new User("회원", "default.png")).getId();
        refrigeratorId = refrigeratorRepository.save(new Refrigerator("냉장고", "2026-09")).getId();
        entityManager.flush();
        insert("두부", THROUGH);
        insert("우유", THROUGH.minusDays(3));
        insert("버터", THROUGH.plusDays(1));
    }

    @Test
    void readsOnlyNotificationValuesInExpirationOrder() {
        List<ExpiringIngredientRow> rows = ingredientRepository.findExpirationNotificationTargets(List.of(refrigeratorId), THROUGH);

        assertThat(rows).containsExactly(
                new ExpiringIngredientRow(refrigeratorId, ownerId, "우유", THROUGH.minusDays(3)),
                new ExpiringIngredientRow(refrigeratorId, ownerId, "두부", THROUGH));
    }

    @Test
    void answersFromCoveringIndexWithoutReadingRows() {
        Map<String, Object> plan = jdbc.queryForMap("""
                EXPLAIN SELECT owner_id, name, expiration_date FROM ingredients
                WHERE refrigerator_id IN (?) AND expiration_date <= ? ORDER BY refrigerator_id, expiration_date, ingredient_id
                """, refrigeratorId, THROUGH);

        assertThat(plan.get("key")).isEqualTo("ix_ingredients_refrigerator_expiration_notice");
        assertThat((String) plan.get("Extra")).contains("Using index");
    }

    private void insert(String name, LocalDate expirationDate) {
        jdbc.update("""
                INSERT INTO ingredients (refrigerator_id, owner_id, name, category, quantity, expiration_date, registration_source)
                VALUES (?, ?, ?, 'OTHER', 1, ?, 'DIRECT')
                """, refrigeratorId, ownerId, name, expirationDate);
    }
}
