package com.change.service;

import com.change.domain.UserGoal;
import com.change.repo.UserGoalRepo;
import com.change.security.CurrentUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/**
 * 每日营养目标（P9）：读、整体保存、清空。
 *
 * <h2>口径</h2>
 *
 * <ul>
 *   <li><b>每个用户一份。</b>所有方法只碰当前登录用户自己的行，不接收 userId 参数
 *       （从 {@link CurrentUser} 取），不存在「查别人的目标」的入口。</li>
 *   <li><b>可空 = 没设。</b>四项都是 {@link Double}，{@code null} 原样保留；</li>
 *   <li><b>保存是整行覆盖（PUT 语义）</b>：请求里没给/给了 null 的项 = 清掉那一项。
 *       界面每次都把四个输入框整份提交，不用「只改了一项」的 PATCH 语义去猜。</li>
 *   <li><b>范围</b>：负数和离谱的大数在服务层拒绝（中文原因），DDL 的 CHECK 再兜一道。</li>
 * </ul>
 */
@Service
public class GoalService {

    /** 每项的上限。与 V18 的 CHECK 逐字一致（改这里要同步改 DDL，PlansTest 会对比）。 */
    public static final double MAX_KCAL = 10_000;
    public static final double MAX_PROTEIN = 1_000;
    public static final double MAX_CARB = 2_000;
    public static final double MAX_FAT = 1_000;

    private final UserGoalRepo goals;

    public GoalService(UserGoalRepo goals) {
        this.goals = goals;
    }

    /** 返回给前端的形状。全部可空：没设的项是 null（JSON 里写 null，不省略键）。 */
    public record GoalView(Double kcal, Double protein, Double carb, Double fat, LocalDateTime updatedAt) {
        public static final GoalView EMPTY = new GoalView(null, null, null, null, null);
    }

    /** 保存请求：四个都可空（null = 清掉这一项）。 */
    public record GoalInput(Double kcal, Double protein, Double carb, Double fat) {
    }

    /** 当前用户的目标；从没设过返回 {@code null} 值字段的全空视图（不 404）。 */
    @Transactional(readOnly = true)
    public GoalView current() {
        long userId = CurrentUser.requireId();
        return goals.findByUserId(userId).map(GoalService::toView).orElse(GoalView.EMPTY);
    }

    /**
     * 整行保存当前用户的目标。
     *
     * @throws IllegalArgumentException 某项为负数、非有限值或超过上限
     */
    @Transactional
    public GoalView save(GoalInput input) {
        long userId = CurrentUser.requireId();
        GoalInput in = input == null ? new GoalInput(null, null, null, null) : input;
        Double kcal = check(in.kcal(), "热量", MAX_KCAL);
        Double protein = check(in.protein(), "蛋白质", MAX_PROTEIN);
        Double carb = check(in.carb(), "碳水", MAX_CARB);
        Double fat = check(in.fat(), "脂肪", MAX_FAT);

        UserGoal row = goals.findByUserId(userId).orElseGet(() -> {
            UserGoal g = new UserGoal();
            g.userId = userId;
            return g;
        });
        row.kcal = kcal;
        row.protein = protein;
        row.carb = carb;
        row.fat = fat;
        row.updatedAt = LocalDateTime.now();
        goals.save(row);
        return toView(row);
    }

    /** 清空当前用户的目标（删除整行）。没有设过也照常成功。 */
    @Transactional
    public void clear() {
        goals.deleteByUserId(CurrentUser.requireId());
    }

    private static Double check(Double value, String label, double max) {
        if (value == null) {
            return null;
        }
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException(label + "目标必须是有限数值");
        }
        if (value < 0) {
            throw new IllegalArgumentException(label + "目标不能为负数（不想设可以留空）");
        }
        if (value > max) {
            throw new IllegalArgumentException(label + "目标太大了（最多 " + (int) max + "），留空表示不设这一项");
        }
        // 四舍五入到一位小数：用户填 2100.25 存成 2100.3，避免一堆小数在进度条上抖动
        return Math.round(value * 10.0) / 10.0;
    }

    private static GoalView toView(UserGoal g) {
        return new GoalView(g.kcal, g.protein, g.carb, g.fat, g.updatedAt);
    }
}
