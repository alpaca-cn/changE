-- V3 (MySQL 版): 食物库与照片 3 张表（food / food_portion / photo）。语义同 db/migration/V3。
CREATE TABLE food (
    id             BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    name_zh        VARCHAR(255) NOT NULL,
    name_en        VARCHAR(255),
    source         VARCHAR(255) NOT NULL,
    kcal_per100    DOUBLE       NOT NULL DEFAULT 0,
    protein_per100 DOUBLE       NOT NULL DEFAULT 0,
    carb_per100    DOUBLE       NOT NULL DEFAULT 0,
    fat_per100     DOUBLE       NOT NULL DEFAULT 0,
    fiber_per100   DOUBLE       NOT NULL DEFAULT 0,
    sodium_per100  DOUBLE       NOT NULL DEFAULT 0,
    CONSTRAINT chk_food_source CHECK (source IN ('manual','cn-food-table','agent','takeout')),
    KEY ix_food_name_zh (name_zh)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE food_portion (
    id        BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    food_id   BIGINT       NOT NULL,
    unit_name VARCHAR(255) NOT NULL,
    grams     DOUBLE       NOT NULL,
    CONSTRAINT fk_food_portion_food FOREIGN KEY (food_id) REFERENCES food (id) ON DELETE CASCADE,
    CONSTRAINT chk_food_portion_grams CHECK (grams > 0),
    UNIQUE KEY ux_food_portion (food_id, unit_name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE photo (
    id       BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    taken_on DATE         NOT NULL,
    rel_path VARCHAR(255) NOT NULL,
    sha256   VARCHAR(255) NOT NULL,
    width    INT,
    height   INT,
    kind     VARCHAR(255) NOT NULL,
    note     VARCHAR(255),
    CONSTRAINT chk_photo_taken_on CHECK (taken_on REGEXP '^[0-9]{4}-[0-9]{2}-[0-9]{2}$'),
    CONSTRAINT chk_photo_kind CHECK (kind IN ('food','body','other')),
    UNIQUE KEY ux_photo_sha (sha256),
    KEY ix_photo_kind_date (kind, taken_on)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
