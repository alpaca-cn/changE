-- V7 (MySQL 版): 17 块肌群的种子数据。**生成物**：与 db/migration/V7__muscle_group_seed.sql 逐行同值。
--
-- 为什么单独一份而不是共用：SQLite 版的 MuscleGroupSeedTest 逐字节比对那份 SQLite 原文；
-- MySQL 版这里只做方言包装（BIGINT 主键由 AUTO_INCREMENT 发号，列顺序与 SQLite 一致）。
-- 两边的 17 行数据必须一致，由 MySqlSchemaParityTest 在真 MySQL 上按 name_en 逐行比对。
--
-- region_ids 的初始值（下划线占位名）与 SQLite 版一致；V10 / V12-mysql 会换成真实区域 id。

INSERT INTO muscle_group (name_zh, name_en, body_part, region_ids, weekly_sets_min, weekly_sets_max) VALUES
    ('胸部', 'chest', '躯干前侧', 'chest_left,chest_right', 10, 20),
    ('腹直肌', 'abdominals', '躯干前侧', 'abdominals', 8, 16),
    ('背阔肌', 'lats', '躯干后侧', 'lats_left,lats_right', 10, 20),
    ('中背部', 'middle back', '躯干后侧', 'middle_back', 8, 16),
    ('下背部', 'lower back', '躯干后侧', 'lower_back', 4, 10),
    ('斜方肌', 'traps', '躯干后侧', 'traps', 6, 14),
    ('肩部', 'shoulders', '上肢', 'shoulders_left,shoulders_right', 8, 18),
    ('肱二头肌', 'biceps', '上肢', 'biceps_left,biceps_right', 6, 14),
    ('肱三头肌', 'triceps', '上肢', 'triceps_left,triceps_right', 6, 14),
    ('前臂', 'forearms', '上肢', 'forearms', 4, 10),
    ('股四头肌', 'quadriceps', '下肢', 'quadriceps_left,quadriceps_right', 10, 20),
    ('腘绳肌', 'hamstrings', '下肢', 'hamstrings_left,hamstrings_right', 8, 16),
    ('臀肌', 'glutes', '下肢', 'glutes_left,glutes_right', 8, 16),
    ('小腿', 'calves', '下肢', 'calves_left,calves_right', 6, 14),
    ('内收肌', 'adductors', '下肢', 'adductors', 4, 10),
    ('外展肌', 'abductors', '下肢', 'abductors', 4, 10),
    ('颈部', 'neck', '颈', 'neck', NULL, NULL);
