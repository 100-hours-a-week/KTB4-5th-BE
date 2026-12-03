-- 만료 알림 문구 조회가 본문 행을 다시 읽지 않도록 등록자·이름까지 담은 인덱스로 바꾼다.
-- 기존 인덱스의 앞 컬럼을 그대로 포함하므로 냉장고별 만료일 조회와 냉장고 외래 키도 새 인덱스를 쓴다.
ALTER TABLE ingredients
    DROP INDEX ix_ingredients_refrigerator_expiration,
    ADD INDEX ix_ingredients_refrigerator_expiration_notice (refrigerator_id, expiration_date, ingredient_id, owner_id, name),
    ALGORITHM=INPLACE, LOCK=NONE;
