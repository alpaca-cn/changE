-- V14 (MySQL 版): 多用户 —— 给需要隔离的表加 user_id（语义同 db/migration/V14）。
-- NULL = 公共数据（动作库、公共食物、公共知识库）；非空 = 该用户私有。
-- 三张全局字典表（muscle_group / exercise / exercise_muscle）不加。

ALTER TABLE workout_session ADD COLUMN user_id BIGINT;
ALTER TABLE meal            ADD COLUMN user_id BIGINT;
ALTER TABLE body_metric     ADD COLUMN user_id BIGINT;
ALTER TABLE photo           ADD COLUMN user_id BIGINT;
ALTER TABLE chat_session    ADD COLUMN user_id BIGINT;
ALTER TABLE chat_message    ADD COLUMN user_id BIGINT;
ALTER TABLE change_log      ADD COLUMN user_id BIGINT;
ALTER TABLE food            ADD COLUMN user_id BIGINT;

CREATE INDEX idx_ws_user     ON workout_session(user_id);
CREATE INDEX idx_meal_user   ON meal(user_id);
CREATE INDEX idx_metric_user ON body_metric(user_id);
CREATE INDEX idx_photo_user  ON photo(user_id);
CREATE INDEX idx_cs_user     ON chat_session(user_id);
CREATE INDEX idx_cm_user     ON chat_message(user_id);
CREATE INDEX idx_cl_user     ON change_log(user_id);
CREATE INDEX idx_food_user   ON food(user_id);
