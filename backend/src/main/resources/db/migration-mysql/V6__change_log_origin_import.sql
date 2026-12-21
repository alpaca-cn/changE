-- V6 (MySQL 版): change_log.origin 增加 'import'，action 增加 'delete'，after_json 放宽成可空，
-- 并把三条 action 快照规则补成 insert/update/delete 各一条（语义同 db/migration/V6）。
--
-- MySQL 8 改 CHECK 用 DROP CHECK + ADD CONSTRAINT（约束名取自 V4-mysql 的命名）；
-- after_json 由 NOT NULL 放宽成可空用 MODIFY COLUMN。

ALTER TABLE change_log
    DROP CHECK chk_change_log_origin,
    DROP CHECK chk_change_log_action,
    DROP CHECK chk_change_log_update;

ALTER TABLE change_log
    MODIFY COLUMN after_json TEXT NULL,
    ADD CONSTRAINT chk_change_log_origin CHECK (origin IN ('user','agent','import')),
    ADD CONSTRAINT chk_change_log_action CHECK (action IN ('insert','update','delete')),
    ADD CONSTRAINT chk_change_log_insert CHECK (action <> 'insert' OR after_json IS NOT NULL),
    ADD CONSTRAINT chk_change_log_update CHECK (action <> 'update' OR (before_json IS NOT NULL AND after_json IS NOT NULL)),
    ADD CONSTRAINT chk_change_log_delete CHECK (action <> 'delete' OR (before_json IS NOT NULL AND after_json IS NULL));
