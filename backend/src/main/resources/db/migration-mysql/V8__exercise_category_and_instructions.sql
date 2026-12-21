-- V8 (MySQL 版): exercise 加 category 与 instructions 两列（语义同 db/migration/V8）。
--
-- 长文本：instructions 是英文原文（最长 3214 字符）→ TEXT；实体对应
-- @JdbcTypeCode(SqlTypes.LONGVARCHAR)（Hibernate 在 MySQL 上期望 text）。
--
-- 列位置：显式 AFTER 让列顺序与 SQLite 版一致（列顺序不影响语义，但保持两边同构便于对照）。
ALTER TABLE exercise ADD COLUMN category     VARCHAR(255) AFTER archived;
ALTER TABLE exercise ADD COLUMN instructions TEXT         AFTER category;
