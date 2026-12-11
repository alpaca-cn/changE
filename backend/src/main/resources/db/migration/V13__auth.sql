-- 账号体系。
--
-- ## 为什么现在用 SQLite 语法
--
-- P1 的目标是「注册 → 登录 → 刷新 → 登出」跑通，与用哪个数据库无关。
-- 而现有 12 个迁移与 441 个后端测试都建立在 SQLite 上，此刻切 MySQL
-- 会把测试全推翻，收益为零。
--
-- 切 MySQL 是独立的一步（部署前做）：那时把这套迁移整体改写成 MySQL 方言，
-- 一次性改完，不搞两套并存 —— 两套方言同时维护必然会有一步忘记同步。
--
-- ## 表设计
--
-- refresh token 存 Redis 不存这里：它需要 TTL、需要「用过即废」，
-- 那是 Redis 的强项。这里只存用户与验证码之外的东西。

CREATE TABLE app_user (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    email         TEXT    NOT NULL,
    -- BCrypt 的哈希。长度 60，但留余量给将来换算法（如 Argon2）
    password_hash TEXT    NOT NULL,
    nickname      TEXT,
    -- USER / ADMIN。用 TEXT 而不是整数：日志与 SQL 里能直接看懂
    role          TEXT    NOT NULL DEFAULT 'USER',
    enabled       INTEGER NOT NULL DEFAULT 1,
    created_at    TEXT    NOT NULL
);

-- 邮箱唯一。**不区分大小写**：用户把 A@b.com 和 a@b.com 当同一个，
-- 若建唯一索引时区分大小写，就会出现两个账号而「找回密码」找不到。
-- SQLite 的 NOCASE 排序规则实现这一点。
CREATE UNIQUE INDEX ux_app_user_email ON app_user(email COLLATE NOCASE);
