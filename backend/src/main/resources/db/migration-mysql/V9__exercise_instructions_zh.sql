-- V9 (MySQL 版): 动作分步做法（中文），最长 838 字符 → TEXT（语义同 db/migration/V9）。
-- 实体对应 @JdbcTypeCode(SqlTypes.LONGVARCHAR)。
ALTER TABLE exercise ADD COLUMN instructions_zh TEXT AFTER instructions;
