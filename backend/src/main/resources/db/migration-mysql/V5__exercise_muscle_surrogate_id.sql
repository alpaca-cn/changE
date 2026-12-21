-- V5 (MySQL 版): 给 exercise_muscle 加代理主键 id（语义同 db/migration/V5）。
--
-- SQLite 版的做法是「建新表 → 搬数据 → DROP 旧表 → RENAME → 重建索引」；
-- MySQL 直接 ALTER 即可：删复合主键、加自增代理主键、把业务唯一性降级成唯一索引
-- ux_exercise_muscle_pair。FK 列 (exercise_id, muscle_group_id) 上原来只有复合主键做前缀，
-- 新唯一索引在同一个 ALTER 里建好，InnoDB 对 FK 的索引要求仍满足。
-- ix_exercise_muscle_muscle_group 在 V2-mysql 已建，这里不重复建。

ALTER TABLE exercise_muscle
    DROP PRIMARY KEY,
    ADD COLUMN id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY FIRST,
    ADD UNIQUE KEY ux_exercise_muscle_pair (exercise_id, muscle_group_id);
