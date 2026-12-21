-- V4 (MySQL 版): 餐记录与其余辅助表（meal / meal_item / body_metric / chat_session /
-- chat_message / change_log）。语义同 db/migration/V4。
--
-- 长文本列：chat_message.content / tool_calls、change_log.before_json / after_json 用 TEXT
-- （实体对应 @Lob / 不加长度，Hibernate validate 期望 text）；其余默认长度按实体 @Column 默认
-- 255 或显式 length。
CREATE TABLE meal (
    id        BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    meal_date DATE         NOT NULL,
    slot      VARCHAR(255) NOT NULL,
    eaten_at  DATETIME(6),
    note      VARCHAR(255),
    photo_id  BIGINT,
    CONSTRAINT fk_meal_photo FOREIGN KEY (photo_id) REFERENCES photo (id) ON DELETE SET NULL,
    CONSTRAINT chk_meal_date CHECK (meal_date REGEXP '^[0-9]{4}-[0-9]{2}-[0-9]{2}$'),
    CONSTRAINT chk_meal_slot CHECK (slot IN ('breakfast','lunch','dinner','snack')),
    KEY ix_meal_date (meal_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE meal_item (
    id          BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    meal_id     BIGINT       NOT NULL,
    food_id     BIGINT       NOT NULL,
    order_index INT          NOT NULL,
    amount      DOUBLE       NOT NULL,
    unit_name   VARCHAR(255),
    grams       DOUBLE       NOT NULL,
    origin      VARCHAR(255) NOT NULL DEFAULT 'manual',
    CONSTRAINT fk_meal_item_meal FOREIGN KEY (meal_id) REFERENCES meal (id) ON DELETE CASCADE,
    CONSTRAINT fk_meal_item_food FOREIGN KEY (food_id) REFERENCES food (id),
    CONSTRAINT chk_meal_item_amount CHECK (amount > 0),
    CONSTRAINT chk_meal_item_grams CHECK (grams > 0),
    CONSTRAINT chk_meal_item_origin CHECK (origin IN ('manual','photo','agent','takeout')),
    KEY ix_meal_item_meal (meal_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE body_metric (
    id          BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    measured_on DATE         NOT NULL,
    metric_type VARCHAR(255) NOT NULL,
    value       DOUBLE       NOT NULL,
    unit        VARCHAR(255) NOT NULL,
    note        VARCHAR(255),
    CONSTRAINT chk_body_metric_date CHECK (measured_on REGEXP '^[0-9]{4}-[0-9]{2}-[0-9]{2}$'),
    KEY ix_body_metric_type_date (metric_type, measured_on)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE chat_session (
    id         BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    title      VARCHAR(255),
    created_at DATETIME(6)  NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE chat_message (
    id         BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    session_id BIGINT       NOT NULL,
    role       VARCHAR(255) NOT NULL,
    content    TEXT,
    tool_calls TEXT,
    created_at DATETIME(6)  NOT NULL,
    CONSTRAINT fk_chat_message_session FOREIGN KEY (session_id) REFERENCES chat_session (id) ON DELETE CASCADE,
    CONSTRAINT chk_chat_message_role CHECK (role IN ('user','assistant','tool')),
    KEY ix_chat_message_session (session_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE change_log (
    id              BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    changed_at      DATETIME(6)  NOT NULL,
    origin          VARCHAR(255) NOT NULL,
    action          VARCHAR(255) NOT NULL,
    target_table    VARCHAR(255) NOT NULL,
    target_id       BIGINT       NOT NULL,
    before_json     TEXT,
    after_json      TEXT,
    chat_session_id BIGINT,
    undone          BIT(1)       NOT NULL DEFAULT b'0',
    CONSTRAINT chk_change_log_origin CHECK (origin IN ('user','agent')),
    CONSTRAINT chk_change_log_action CHECK (action IN ('insert','update')),
    CONSTRAINT chk_change_log_update CHECK (action <> 'update' OR before_json IS NOT NULL),
    KEY ix_change_log_target (target_table, target_id),
    KEY ix_change_log_time (changed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
