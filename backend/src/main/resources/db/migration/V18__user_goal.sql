-- V18（P9）：每日营养目标（每个用户一行）。
--
-- ## 为什么单独一张表，而不是给 app_user 加四列
--
-- 目标是「业务偏好」而不是「账号属性」：将来加饮水、步数、训练频率等目标时，
-- 新列全堆在 app_user 上会让账号表越来越胖；单独一张表也方便整行删除（清空目标）。
-- 而 user_id 唯一 = 天然「每人一份」，不会出现两行目标打架。
--
-- ## 为什么数值用 REAL 且可空
--
-- 可空 = 用户没设这个目标（界面就不画进度条，而不是画一个 0 的假目标）。
-- 整数也可以，但热量允许 2100.5 这种半天算出来的值，蛋白允许 120.5 克；统一 REAL。
--
-- ## kcal 与宏量分开存
--
-- 不存「由宏量算出热量」：用户可能只设热量不设宏量，或者按 4/4/9 算出的值与
-- 他填的热量不一致。两者都是用户明示的目标，原样存，不互相推导。

CREATE TABLE user_goal (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    user_id       INTEGER NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
    kcal          REAL,
    protein       REAL,
    carb          REAL,
    fat           REAL,
    updated_at    TEXT    NOT NULL,
    -- 范围守卫：负数目标没有意义；上限防手滑（比如把 2000 打成 200000）。
    -- 蛋白 300 克、碳水 800 克、脂肪 300 克是给大体重训练者的宽松上限，不是「推荐值」。
    CHECK (kcal IS NULL OR (kcal >= 0 AND kcal <= 10000)),
    CHECK (protein IS NULL OR (protein >= 0 AND protein <= 1000)),
    CHECK (carb IS NULL OR (carb >= 0 AND carb <= 2000)),
    CHECK (fat IS NULL OR (fat >= 0 AND fat <= 1000))
);

-- 每人只能有一行。取目标时按 user_id 查，唯一索引同时防止并发保存出两行。
CREATE UNIQUE INDEX ux_user_goal_user ON user_goal(user_id);
