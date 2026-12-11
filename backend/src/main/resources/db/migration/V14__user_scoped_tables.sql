-- 多用户：给需要隔离的表加 user_id。
--
-- ## 不是多租户
--
-- 这里只有「一个人一个账号」，没有「组织 / 团队 / 空间」，也没有角色继承。
-- 所以只需要一个 user_id 列，不需要租户表、不需要层级权限。
-- （PaiSmart 那套组织标签 + 父子标签继承是为多租户准备的，本项目用不到。）
--
-- ## NULL 的含义
--
-- `user_id IS NULL` = **公共数据**：动作库、肌肉群、公共食物、公共知识库。
-- 非空 = 该用户私有。查询时两类都要拿到，只是权限条件不同。
--
-- ## 7 张表加列
--
-- 只列真正需要隔离的表。以下三张**不加**（全局字典，所有人共享）：
--   muscle_group / exercise / exercise_muscle

ALTER TABLE workout_session ADD COLUMN user_id INTEGER;
ALTER TABLE meal             ADD COLUMN user_id INTEGER;
ALTER TABLE body_metric      ADD COLUMN user_id INTEGER;
ALTER TABLE photo            ADD COLUMN user_id INTEGER;
ALTER TABLE chat_session     ADD COLUMN user_id INTEGER;
ALTER TABLE chat_message     ADD COLUMN user_id INTEGER;
ALTER TABLE change_log       ADD COLUMN user_id INTEGER;

-- food 特殊：公共食物库（user_id NULL）与用户自建食物共存
ALTER TABLE food ADD COLUMN user_id INTEGER;

-- 索引：所有查询都会带 `WHERE user_id = ?`，没有索引会全表扫
CREATE INDEX idx_ws_user     ON workout_session(user_id);
CREATE INDEX idx_meal_user   ON meal(user_id);
CREATE INDEX idx_metric_user ON body_metric(user_id);
CREATE INDEX idx_photo_user  ON photo(user_id);
CREATE INDEX idx_cs_user     ON chat_session(user_id);
CREATE INDEX idx_cm_user     ON chat_message(user_id);
CREATE INDEX idx_cl_user     ON change_log(user_id);
CREATE INDEX idx_food_user   ON food(user_id);
