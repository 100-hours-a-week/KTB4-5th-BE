package com.dameokja.backend.notification.infrastructure;

import java.util.Collections;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

// 새벽 보관 한도 정리를 회원 범위 단위로 나눠 실행한다.
// 표 전체를 한 문장·한 트랜잭션으로 지우면 그동안 지울 행의 잠금이 유지되어 읽음 처리 같은 요청이 멈춘다.
@Repository
@RequiredArgsConstructor
public class NotificationRecipientCleanupRepository {
    // 2026-12-01 전 한 문장 정리(DELETE ... JOIN ROW_NUMBER)와 같은 보관 순서다.
    // (회원, 냉장고) 묶음 안에서 안 읽은 것 → 최신 알림 → 큰 알림 ID 순으로 남긴다.
    private static final String EXCESS_RECIPIENT_IDS = """
            SELECT notification_recipient_id FROM (
                SELECT r.notification_recipient_id,
                       ROW_NUMBER() OVER (
                           PARTITION BY r.user_id, n.refrigerator_id
                           ORDER BY (r.read_at IS NOT NULL), n.created_at DESC, n.notification_id DESC
                       ) AS retention_rank
                FROM notification_recipients r
                JOIN notifications n ON n.notification_id = r.notification_id
                WHERE r.user_id BETWEEN ? AND ?
            ) ranked
            WHERE ranked.retention_rank > ?
            """;

    private final JdbcTemplate jdbc;

    /** 수신 기록이 있는 회원 ID를 오름차순으로 afterUserId 다음부터 limit명 돌려준다. */
    public List<Long> findRecipientUserIdsAfter(long afterUserId, int limit) {
        return jdbc.queryForList("""
                SELECT DISTINCT user_id FROM notification_recipients
                WHERE user_id > ? ORDER BY user_id LIMIT ?
                """, Long.class, afterUserId, limit);
    }

    /** 회원 범위 안에서 보관 한도를 넘은 수신 기록 ID. 회원 단위로 순위를 매기므로 범위를 나눠도 결과가 같다. */
    public List<Long> findExcessRecipientIds(long fromUserId, long toUserId, int retentionLimit) {
        return jdbc.queryForList(EXCESS_RECIPIENT_IDS, Long.class, fromUserId, toUserId, retentionLimit);
    }

    /** 호출자 트랜잭션 없이 부르면 문장마다 바로 커밋되어 잠금을 오래 잡지 않는다. */
    public int deleteByIds(List<Long> recipientIds) {
        if (recipientIds.isEmpty()) {
            return 0;
        }
        String placeholders = String.join(",", Collections.nCopies(recipientIds.size(), "?"));
        return jdbc.update("DELETE FROM notification_recipients WHERE notification_recipient_id IN (" + placeholders + ")",
                recipientIds.toArray());
    }
}
