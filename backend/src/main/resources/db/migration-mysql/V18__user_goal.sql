-- V18 (MySQL 版): 每日营养目标（语义同 db/migration/V18）。
--
-- updated_at 用 DATETIME(6) 对齐 LocalDateTime；user_id 用 BIGINT 对齐 app_user.id；
-- 数值用 DOUBLE 对齐实体里的 Double（Hibernate validate 会比对类型）。
-- CHECK 在 MySQL 8.0.16+ 才会真正执行（更早版本会忽略但语法通过），dev 为 8.4 / 生产 8.0+。

CREATE TABLE user_goal (
    id         BIGINT      NOT NULL AUTO_INCREMENT PRIMARY KEY,
    user_id    BIGINT      NOT NULL,
    kcal       DOUBLE,
    protein    DOUBLE,
    carb       DOUBLE,
    fat        DOUBLE,
    updated_at DATETIME(6) NOT NULL,
    CONSTRAINT fk_user_goal_user FOREIGN KEY (user_id) REFERENCES app_user(id) ON DELETE CASCADE,
    CONSTRAINT ux_user_goal_user UNIQUE (user_id),
    CONSTRAINT chk_user_goal_kcal CHECK (kcal IS NULL OR (kcal >= 0 AND kcal <= 10000)),
    CONSTRAINT chk_user_goal_protein CHECK (protein IS NULL OR (protein >= 0 AND protein <= 1000)),
    CONSTRAINT chk_user_goal_carb CHECK (carb IS NULL OR (carb >= 0 AND carb <= 2000)),
    CONSTRAINT chk_user_goal_fat CHECK (fat IS NULL OR (fat >= 0 AND fat <= 1000))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
