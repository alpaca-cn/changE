-- V2 (MySQL 版): 训练域 6 张表。
--
-- 语义与 db/migration/V2__training.sql 逐条对应；方言差异：
--   - INTEGER PRIMARY KEY AUTOINCREMENT → BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY
--   - TEXT → VARCHAR(255)（实体 @Column 默认长度，Hibernate validate 按下发的 varchar(255) 比对）；
--     动作做法这种长文本用 TEXT（实体用 @Lob 映射，见 Exercise.instructions）
--   - REAL → DOUBLE；INTEGER 布尔/标量 → TINYINT / INT
--   - 纯日期列 TEXT + GLOB CHECK → DATE + REGEXP CHECK（MySQL 8 的 CHECK 真会拦）
--   - 部分唯一索引 WHERE source_id IS NOT NULL → 普通唯一索引：MySQL 的 UNIQUE 允许多个 NULL，
--     手工动作 source_id 全为 NULL 时不会互相冲突（已实测），语义等价。

DROP TABLE IF EXISTS schema_probe;

CREATE TABLE muscle_group (
    id              BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    name_zh         VARCHAR(255) NOT NULL,
    name_en         VARCHAR(255) NOT NULL,
    body_part       VARCHAR(255) NOT NULL,
    region_ids      VARCHAR(255),
    weekly_sets_min INT,
    weekly_sets_max INT,
    UNIQUE KEY ux_muscle_group_en (name_en)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE exercise (
    id            BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    name_en       VARCHAR(255) NOT NULL,
    name_zh       VARCHAR(255),
    equipment     VARCHAR(255),
    is_compound   BIT(1)       NOT NULL DEFAULT b'0',
    default_unit  VARCHAR(255) NOT NULL DEFAULT 'kg',
    source_id     VARCHAR(255),
    note          VARCHAR(255),
    archived      BIT(1)       NOT NULL DEFAULT b'0',
    UNIQUE KEY ux_exercise_source (source_id),
    UNIQUE KEY ux_exercise_name_en (name_en),
    KEY ix_exercise_name_zh (name_zh)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE exercise_muscle (
    exercise_id     BIGINT      NOT NULL,
    muscle_group_id BIGINT      NOT NULL,
    role            VARCHAR(255) NOT NULL,
    PRIMARY KEY (exercise_id, muscle_group_id),
    CONSTRAINT fk_exercise_muscle_exercise FOREIGN KEY (exercise_id) REFERENCES exercise (id) ON DELETE CASCADE,
    CONSTRAINT fk_exercise_muscle_muscle FOREIGN KEY (muscle_group_id) REFERENCES muscle_group (id) ON DELETE CASCADE,
    CONSTRAINT chk_exercise_muscle_role CHECK (role IN ('primary', 'secondary')),
    KEY ix_exercise_muscle_muscle_group (muscle_group_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE workout_session (
    id                     BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    session_date           DATE         NOT NULL,
    started_at             DATETIME(6),
    ended_at               DATETIME(6),
    title                  VARCHAR(255),
    perceived_state        VARCHAR(255),
    note                   VARCHAR(255),
    source_routine_day_id  BIGINT,
    CONSTRAINT chk_workout_session_date CHECK (session_date REGEXP '^[0-9]{4}-[0-9]{2}-[0-9]{2}$'),
    KEY ix_session_date (session_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE session_exercise (
    id             BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    session_id     BIGINT       NOT NULL,
    exercise_id    BIGINT       NOT NULL,
    order_index    INT          NOT NULL,
    note           VARCHAR(255),
    superset_group VARCHAR(255),
    CONSTRAINT fk_session_exercise_session FOREIGN KEY (session_id) REFERENCES workout_session (id) ON DELETE CASCADE,
    CONSTRAINT fk_session_exercise_exercise FOREIGN KEY (exercise_id) REFERENCES exercise (id),
    UNIQUE KEY ux_session_exercise_session_order (session_id, order_index),
    KEY ix_session_exercise_session (session_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE workout_set (
    id                  BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    session_exercise_id BIGINT       NOT NULL,
    set_index           INT          NOT NULL,
    set_type            VARCHAR(255) NOT NULL DEFAULT 'normal',
    weight              DOUBLE,
    repetitions         INT,
    duration_seconds    INT,
    per_side            BIT(1)       NOT NULL DEFAULT b'0',
    rir                 DOUBLE,
    rest_seconds        INT,
    completed           BIT(1)       NOT NULL DEFAULT b'0',
    target_weight       DOUBLE,
    target_reps         INT,
    CONSTRAINT fk_workout_set_session_exercise FOREIGN KEY (session_exercise_id) REFERENCES session_exercise (id) ON DELETE CASCADE,
    CONSTRAINT chk_workout_set_type CHECK (set_type IN ('normal','warmup','dropset','myo','partial','forced','tut','iso','jump')),
    CONSTRAINT chk_workout_set_weight CHECK (weight IS NULL OR weight >= 0),
    CONSTRAINT chk_workout_set_reps CHECK (repetitions IS NULL OR repetitions >= 0),
    CONSTRAINT chk_workout_set_duration CHECK (duration_seconds IS NULL OR duration_seconds > 0),
    CONSTRAINT chk_workout_set_target_weight CHECK (target_weight IS NULL OR target_weight >= 0),
    CONSTRAINT chk_workout_set_target_reps CHECK (target_reps IS NULL OR target_reps >= 0),
    UNIQUE KEY ux_workout_set_session_exercise_index (session_exercise_id, set_index)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
