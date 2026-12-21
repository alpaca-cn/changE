-- V13 (MySQL 版): 账号体系（语义同 db/migration/V13）。
--
-- 邮箱唯一且**不区分大小写**：MySQL 的 utf8mb4_0900_ai_ci 排序规则本身就是大小写不敏感的，
-- 所以 ux_app_user_email 与 SQLite 的 COLLATE NOCASE 唯一索引语义一致（A@b.com 与 a@b.com
-- 视为同一账号，已实测撞唯一键）。
-- enabled 用 BIT(1)：Hibernate 把 boolean 映射成 bit(1)，ddl-auto=validate 会按此比对。

CREATE TABLE app_user (
    id            BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    email         VARCHAR(190) NOT NULL,
    password_hash VARCHAR(100) NOT NULL,
    nickname      VARCHAR(50),
    role          VARCHAR(20)  NOT NULL DEFAULT 'USER',
    enabled       BIT(1)       NOT NULL DEFAULT b'1',
    created_at    DATETIME(6)  NOT NULL,
    UNIQUE KEY ux_app_user_email (email)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
