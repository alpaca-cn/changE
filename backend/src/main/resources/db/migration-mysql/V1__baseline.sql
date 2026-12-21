-- V1 (MySQL 版): 基线。只建一张探针表，用来验证 Flyway 真的跑起来了。
-- 与 db/migration/V1__baseline.sql 语义相同，仅方言不同（INNODB / utf8mb4 / DATETIME(6)）。
CREATE TABLE IF NOT EXISTS schema_probe (
    id         BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    note       VARCHAR(255) NOT NULL,
    created_at DATETIME(6)  NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

INSERT INTO schema_probe (note, created_at)
VALUES ('baseline', '2026-10-14 00:00:00');
