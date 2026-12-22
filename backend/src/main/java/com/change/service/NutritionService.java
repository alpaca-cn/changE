package com.change.service;

import com.change.calc.Nutrition;
import com.change.calc.NutritionCalculator;
import com.change.calc.PortionConverter;
import com.change.domain.Food;
import com.change.domain.Meal;
import com.change.domain.MealItem;
import com.change.repo.FoodPortionRepo;
import com.change.repo.FoodRepo;
import com.change.repo.MealItemRepo;
import com.change.repo.MealRepo;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 写一餐、读一餐、算当天摄入。
 *
 * <h2>三条口径（本类要守住的东西）</h2>
 *
 * <p><b>一、克数由后端算。</b>调用方（前端）给的是「多少份 + 什么单位」——
 * {@code amount} 与 {@code unitName}，**不给克数**。克数在这里用
 * {@link PortionConverter#toGrams} 把 {@code amount × 每单位克数} 算出来。
 * 让界面自己算就等于把「1 碗 = 150 克」抄一份到前端，两边一旦不一致，
 * 写进去的就是错的克数，而**热量永远是实时算的、没有快照可以兜底**。
 *
 * <p><b>二、热量永远实时算，绝不回存。</b>{@code meal_item} 上连 kcal 列都没有
 * （V4 的注释原文：{@code -- 注意：这里没有 kcal 字段，故意的。}）。这里算出来的合计
 * 只出现在**返回值**里，供界面显示；库里只有「食物 + 份量 + 克数」，
 * 所以改份量、换食物、修食物的营养值之后，任何一个数字都是新的。
 *
 * <p><b>三、grams 存未定标的值。</b>{@code calc/package-info} 约定二：
 * 定标（两位小数）属于显示层，先舍再累加会引入有方向性的系统偏差，
 * 而且会让「按份量录」与「按克录」两条路径算出的热量不再一致。
 *
 * <h2>审计</h2>
 *
 * <p>三层逐行写 {@code change_log}（{@code origin='user'}），与 {@link WorkoutService}
 * 同一套思路：父行与子行**都**记，只记父行的话，回退父行会级联删掉子行而日志里
 * 没有东西让它们回来。
 */
@Service
public class NutritionService {

    private static final String USER_ORIGIN = "user";

    /** 一个条目要写的数据。{@code unitName} 为 null（或空）表示 {@code amount} 已经是克。 */
    public record ItemInput(Long foodId, double amount, String unitName) {
    }

    /** 一次用餐。{@code items} 至少一条。 */
    public record MealInput(LocalDate mealDate, String slot, LocalDateTime eatenAt, String note,
                            List<ItemInput> items) {
    }

    /** 写入结果。{@code nutrition} 是**实时算出来**的合计，不落库。 */
    public record Result(long mealId, int items, Nutrition nutrition) {
    }

    /** 读回来的一个条目。带食物名与**实时算出**的这份份量的营养值。 */
    public record ItemDetail(long mealItemId, long foodId, String nameZh, int orderIndex,
                             double amount, String unitName, double grams, Nutrition nutrition) {
    }

    /** 读回来的一餐。{@code nutrition} 是它所有条目之和。 */
    public record MealDetail(long id, LocalDate mealDate, String slot, LocalDateTime eatenAt,
                             String note, List<ItemDetail> items, Nutrition nutrition) {
    }

    /** 某一天的合计。{@code date} 原样带回，省得调用方自己记「这是问的哪一天」。 */
    public record DailyNutrition(LocalDate date, Nutrition nutrition, int meals, int items) {
    }

    private final MealRepo meals;
    private final MealItemRepo items;
    private final FoodRepo foods;
    private final FoodPortionRepo portions;
    private final ChangeLogService changeLog;

    public NutritionService(MealRepo meals, MealItemRepo items, FoodRepo foods,
                            FoodPortionRepo portions, ChangeLogService changeLog) {
        this.meals = meals;
        this.items = items;
        this.foods = foods;
        this.portions = portions;
        this.changeLog = changeLog;
    }

    /**
     * 记一餐。
     *
     * <p><b>一个事务。</b>餐与它的条目任何一步失败就整批回滚：半写入的一餐比没记更糟——
     * 用户以为记好了，其实少了几个条目，而且他不会知道少了哪个。
     */
    @Transactional
        /**
     * 用户来源的写入（老签名，保持不动）。
     *
     * <p>转调带 origin 的版本。留这个重载是为了不让现有调用方与测试为了一个
     * 参数全面改动；语义与以前完全一致。
     */
    public Result recordMeal(MealInput input) {
        return recordMeal(input, USER_ORIGIN);
    }

    /** 带来源的版本：智能体写数据时传 "agent"。 */
    public Result recordMeal(MealInput input, String origin) {
        requireValid(input);

        long userId = com.change.security.CurrentUser.requireId();

        Meal meal = new Meal();
        meal.userId = userId;
        meal.mealDate = input.mealDate();
        meal.slot = input.slot();
        meal.eatenAt = input.eatenAt();
        meal.note = input.note();
        meals.saveAndFlush(meal);
        changeLog.recordInsert("meal", meal.id, mealSnapshot(meal), origin, null);

        int count = 0;
        List<Nutrition> perItem = new ArrayList<>();
        for (int i = 0; i < input.items().size(); i++) {
            ItemInput in = input.items().get(i);
            Food food = foods.findById(in.foodId())
                    .orElseThrow(() -> new IllegalArgumentException("找不到食物 id " + in.foodId()));

            double grams = PortionConverter.toGrams(in.amount(), blankToNull(in.unitName()), unitsOf(food.id));

            MealItem item = new MealItem();
            item.mealId = meal.id;
            item.foodId = food.id;
            item.orderIndex = i;
            item.amount = in.amount();
            item.unitName = blankToNull(in.unitName());
            item.grams = grams;
            item.origin = "manual";
            items.saveAndFlush(item);
            changeLog.recordInsert("meal_item", item.id, itemSnapshot(item), origin, null);

            perItem.add(NutritionCalculator.forGrams(per100(food), grams));
            count++;
        }
        return new Result(meal.id, count, NutritionCalculator.sum(perItem));
    }

    /** 一餐的完整内容；找不到返回 {@link Optional#empty()}（调用方翻译成 404）。 */
    public Optional<MealDetail> mealDetail(long mealId) {
        return meals.findById(mealId)
                .map(meal -> detail(meal, items.findByMealIdOrderByOrderIndexAsc(meal.id)));
    }

    /**
     * 某一天的餐，按录入顺序。
     *
     * <p>条目**一次取回**再按 mealId 分组，而不是每餐查一次：一餐 5 个条目、
     * 一天 4 餐就是 20 次往返，而它们本来是一条查询。
     */
    public List<MealDetail> mealsOn(LocalDate date) {
        // **必须带用户条件。** 原来用的是不带条件的那个，
        // 于是「今天吃了什么」会把所有人的餐都列出来 —— 不报错，只是多。
        List<Meal> dayMeals = meals.findByUserIdAndMealDateOrderByIdAsc(
                com.change.security.CurrentUser.requireId(), date);
        if (dayMeals.isEmpty()) {
            return List.of();
        }
        List<Long> mealIds = dayMeals.stream().map(m -> m.id).toList();
        Map<Long, List<MealItem>> itemsByMeal =
                items.findByMealIdInOrderByMealIdAscOrderIndexAsc(mealIds).stream()
                        .collect(Collectors.groupingBy(i -> i.mealId, LinkedHashMap::new, Collectors.toList()));

        return dayMeals.stream()
                .map(m -> detail(m, itemsByMeal.getOrDefault(m.id, List.of())))
                .toList();
    }

    /**
     * 某一天的合计（热量 + 三大营养素 + 纤维 + 钠）。
     *
     * <p><b>空的一天返回全 0，不是 404。</b>「今天还没吃」与「查不到今天」是两回事：
     * 前者是刚启用时的常态，返回 404 会让用户以为程序坏了。
     *
     * <p>合计由 {@link NutritionCalculator#sum} 做（空列表 → 全 0），
     * 不在这里手写累加——那样「六项分别加」这件事会有第二份实现。
     */
    public DailyNutrition daily(LocalDate date) {
        List<MealDetail> dayMeals = mealsOn(date);
        Nutrition total = NutritionCalculator.sum(dayMeals.stream().map(MealDetail::nutrition).toList());
        int itemCount = dayMeals.stream().mapToInt(d -> d.items().size()).sum();
        return new DailyNutrition(date, total, dayMeals.size(), itemCount);
    }

    /** 组装一餐的详情：食物名 + 每个条目的营养值 + 合计。 */
    private MealDetail detail(Meal meal, List<MealItem> mealItems) {
        Map<Long, Food> foodById = foods
                .findAllById(mealItems.stream().map(i -> i.foodId).distinct().toList())
                .stream()
                .collect(Collectors.toMap(f -> f.id, f -> f));

        List<ItemDetail> details = new ArrayList<>();
        List<Nutrition> each = new ArrayList<>();
        for (MealItem item : mealItems) {
            Food food = foodById.get(item.foodId);
            if (food == null) {
                // 库里 meal_item.food_id 是指向 food(id) 的裸外键（没有 ON DELETE CASCADE），
                // 且连接启用了 foreign_keys——所以这条**不可达**。真到了这里说明数据被绕过
                // 外键改过了；静默按 0 算会让这一餐少算一份热量，宁可响亮地报出来。
                throw new IllegalStateException(
                        "数据不一致：meal_item " + item.id + " 指向了不存在的食物 " + item.foodId);
            }
            Nutrition n = NutritionCalculator.forGrams(per100(food), item.grams);
            details.add(new ItemDetail(item.id, item.foodId, food.nameZh, item.orderIndex,
                    item.amount, item.unitName, item.grams, n));
            each.add(n);
        }
        return new MealDetail(meal.id, meal.mealDate, meal.slot, meal.eatenAt, meal.note,
                List.copyOf(details), NutritionCalculator.sum(each));
    }

    /** 某食物的份量单位表，转成 {@code calc} 层认的形状。 */
    private List<PortionConverter.Unit> unitsOf(long foodId) {
        return portions.findByFoodId(foodId).stream()
                .map(p -> new PortionConverter.Unit(p.unitName, p.grams))
                .toList();
    }

    /**
     * 食物的每 100 克基准值。变量名带 per100 前缀是 {@code calc} 包的约定。
     *
     * <p>{@code public} 是给 {@link FoodQueryService} 用的：**只有这一处**知道
     * 「{@code food} 的六列 ↔ {@code Nutrition} 的六个分量」这个对应关系。
     * 让它多一份拷贝就等于多一个「某列接错了而没人发现」的机会——六个 double 参数
     * 挨在一起，写反两个位置不会有任何编译错误。
     */
    public static Nutrition per100(Food food) {
        return new Nutrition(food.kcalPer100, food.proteinPer100, food.carbPer100,
                food.fatPer100, food.fiberPer100, food.sodiumPer100);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private static void requireValid(MealInput input) {
        if (input == null) {
            throw new IllegalArgumentException("用餐内容不能为空");
        }
        if (input.mealDate() == null) {
            throw new IllegalArgumentException("用餐日期不能为空");
        }
        // 在服务层先拦：不然非法的 slot 会撞 meal.slot 的 CHECK 变成 500，
        // 而它其实是一个该回 400 的输入错误。
        if (input.slot() == null || !Meal.VALID_SLOTS.contains(input.slot())) {
            throw new IllegalArgumentException("餐次不合法：" + input.slot()
                    + "（合法值 " + Meal.VALID_SLOTS + "）");
        }
        if (input.items() == null || input.items().isEmpty()) {
            throw new IllegalArgumentException("一餐至少要有一个条目");
        }
        for (ItemInput in : input.items()) {
            if (in == null || in.foodId() == null) {
                throw new IllegalArgumentException("每个条目都必须带 foodId");
            }
            // amount > 0 由 PortionConverter 与库里的 CHECK (amount > 0) 双重保证，
            // 这里不重复判——重复的校验会让人以为少写一处就漏了。
        }
    }

    /**
     * 改一餐的餐次（比如记成午餐的那条其实是晚餐）。
     *
     * <p>只动 {@code slot} 一个字段，但**照样写一条变更日志** —— 改餐次会改变
     * 「今天早/午/晚各吃了多少」的分布，那是用户会想撤销的操作。
     *
     * @throws IllegalArgumentException 这一餐不存在，或餐次不在合法值里
     */
    @Transactional
    public void moveMeal(long mealId, String slot) {
        moveMeal(mealId, slot, USER_ORIGIN);
    }

    /** 带来源的改餐次：智能体改时传 agent，撤销时才分得清是谁动的。 */
    @Transactional
    public void moveMeal(long mealId, String slot, String origin) {
        Meal meal = meals.findById(mealId)
                .orElseThrow(() -> new IllegalArgumentException("找不到这一餐：" + mealId));

        // 越权核对：别人的餐一律当作不存在（404 而不是 403）
        if (meal.userId != null
                && meal.userId != com.change.security.CurrentUser.requireId()) {
            throw new IllegalArgumentException("找不到这一餐：" + meal.id);
        }

        if (slot == null || !Meal.VALID_SLOTS.contains(slot)) {
            throw new IllegalArgumentException("餐次不合法：" + slot
                    + "（合法值 " + Meal.VALID_SLOTS + "）");
        }
        if (slot.equals(meal.slot)) {
            return;   // 没变就别写日志，否则撤销历史里会多一条什么也没改的记录
        }
        Map<String, Object> before = mealSnapshot(meal);
        meal.slot = slot;
        meals.saveAndFlush(meal);
        changeLog.recordUpdate("meal", mealId, before, mealSnapshot(meal), origin, null);
    }

    // ── P7：修改已有饮食（智能体工具用；单步一个变更日志，可撤销）──

    /**
     * 改一餐里的一个条目：换食物、改份量/单位。
     *
     * <p>{@code null} = 不动该字段。传了 {@code foodId} 或 {@code unitName} 就必须重算克数
     * （不同食物的份量单位不同，旧克数不能沿用）；只改 {@code amount} 时沿用原单位重算。
     * 只写一条 meal_item 的 update 日志，撤销能把食物、份量、克数一起写回。
     */
    @Transactional
    public void updateMealItem(long itemId, Long foodId, Double amount, String unitName, String origin) {
        MealItem item = items.findById(itemId)
                .orElseThrow(() -> new IllegalArgumentException("找不到这个条目：" + itemId));
        Meal meal = mealOf(item.mealId);
        if (meal.userId != null && meal.userId != com.change.security.CurrentUser.requireId()) {
            throw new IllegalArgumentException("找不到这个条目：" + itemId);
        }
        if (foodId == null && amount == null && unitName == null) {
            throw new IllegalArgumentException("至少给一个要改的字段（foodId / amount / unitName）");
        }
        Map<String, Object> before = itemSnapshot(item);

        long targetFoodId = foodId == null ? item.foodId : foodId;
        Food food = foods.findById(targetFoodId)
                .orElseThrow(() -> new IllegalArgumentException("找不到食物 id " + targetFoodId));
        double targetAmount = amount == null ? item.amount : amount;
        String targetUnit = unitName == null ? item.unitName : blankToNull(unitName);
        double targetGrams = PortionConverter.toGrams(targetAmount, targetUnit, unitsOf(targetFoodId));

        item.foodId = food.id;
        item.amount = targetAmount;
        item.unitName = targetUnit;
        item.grams = targetGrams;
        items.saveAndFlush(item);
        changeLog.recordUpdate("meal_item", itemId, before, itemSnapshot(item), origin, null);
    }

    /**
     * 给已有的一餐追加一个条目。新条目的 order_index 取当前最大值 + 1。
     *
     * @return 新条目 id
     */
    @Transactional
    public long addMealItem(long mealId, long foodId, double amount, String unitName, String origin) {
        Meal meal = mealOf(mealId);
        if (meal.userId != null && meal.userId != com.change.security.CurrentUser.requireId()) {
            throw new IllegalArgumentException("找不到这一餐：" + mealId);
        }
        Food food = foods.findById(foodId)
                .orElseThrow(() -> new IllegalArgumentException("找不到食物 id " + foodId));
        String unit = blankToNull(unitName);
        double grams = PortionConverter.toGrams(amount, unit, unitsOf(food.id));
        List<MealItem> existing = items.findByMealIdOrderByOrderIndexAsc(mealId);
        int nextOrder = existing.isEmpty() ? 0 : existing.get(existing.size() - 1).orderIndex + 1;

        MealItem item = new MealItem();
        item.mealId = mealId;
        item.foodId = food.id;
        item.orderIndex = nextOrder;
        item.amount = amount;
        item.unitName = unit;
        item.grams = grams;
        item.origin = "manual";
        items.saveAndFlush(item);
        changeLog.recordInsert("meal_item", item.id, itemSnapshot(item), origin, null);
        return item.id;
    }

    /**
     * 改一餐的备注 / 日期（{@code null} = 不改；备注空串 = 清空）。
     * 只写一条 meal 的 update 日志。
     */
    @Transactional
    public void updateMeal(long mealId, String note, LocalDate mealDate, String origin) {
        Meal meal = mealOf(mealId);
        if (meal.userId != null && meal.userId != com.change.security.CurrentUser.requireId()) {
            throw new IllegalArgumentException("找不到这一餐：" + mealId);
        }
        Map<String, Object> before = mealSnapshot(meal);
        if (note != null) {
            meal.note = blankToNull(note);
        }
        if (mealDate != null) {
            meal.mealDate = mealDate;
        }
        Map<String, Object> after = mealSnapshot(meal);
        if (before.equals(after)) {
            return;
        }
        meals.saveAndFlush(meal);
        changeLog.recordUpdate("meal", mealId, before, after, origin, null);
    }

    private Meal mealOf(long mealId) {
        return meals.findById(mealId)
                .orElseThrow(() -> new IllegalArgumentException("找不到这一餐：" + mealId));
    }

    /**
     * 删除一餐，连它的条目一起。
     *
     * <p><b>先删条目再删餐</b>：条目挂在餐上，真实的写入顺序是「先餐后条目」，
     * 撤销走的是逆序，所以日志要按「先条目后餐」记，撤销时才会先还原餐、
     * 再还原条目。
     *
     * <p><b>日志是「可审计」，不是「可撤销」。</b> 通用回放故意拒绝删除
     * （ChangeLogService.undo 会抛：「回退它需要重建整行，包括主键」）。
     * 所以删掉的一餐在日志里留得住痕迹，但**点撤销恢复不
        // 越权核对：别人的餐一律当作不存在（404 而不是 403）
        if (meal.userId != null
                && meal.userId != com.change.security.CurrentUser.requireId()) {
            throw new IllegalArgumentException("找不到这一餐：" + meal.id);
        }
了** ——
     * 这是当前的设计边界，不要在这里误以为能反悔。
     */
    @Transactional
    public void deleteMeal(long mealId) {
        Meal meal = meals.findById(mealId)
                .orElseThrow(() -> new IllegalArgumentException("找不到这一餐：" + mealId));

        // 越权核对：别人的餐一律当作不存在（404 而不是 403）
        if (meal.userId != null
                && meal.userId != com.change.security.CurrentUser.requireId()) {
            throw new IllegalArgumentException("找不到这一餐：" + meal.id);
        }

        for (MealItem item : items.findByMealIdOrderByOrderIndexAsc(mealId)) {
            changeLog.recordDelete("meal_item", item.id, itemSnapshot(item), USER_ORIGIN, null);
            items.delete(item);
        }
        changeLog.recordDelete("meal", mealId, mealSnapshot(meal), USER_ORIGIN, null);
        meals.delete(meal);
    }

    private static Map<String, Object> mealSnapshot(Meal m) {
        Map<String, Object> map = new LinkedHashMap<>();
        // 日期/时间戳一律 toString()：ChangeLogService 用的是裸 ObjectMapper
        // （没注册 JavaTimeModule），放 LocalDate 会在**记日志时**抛异常，
        // 把一次正常的记录整个弄失败。
        map.put("meal_date", m.mealDate.toString());
        map.put("slot", m.slot);
        map.put("eaten_at", m.eatenAt == null ? null : m.eatenAt.toString());
        map.put("note", m.note);
        map.put("photo_id", m.photoId);
        return map;
    }

    private static Map<String, Object> itemSnapshot(MealItem i) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("meal_id", i.mealId);
        map.put("food_id", i.foodId);
        map.put("order_index", i.orderIndex);
        map.put("amount", i.amount);
        map.put("unit_name", i.unitName);
        map.put("grams", i.grams);
        map.put("origin", i.origin);
        return map;
    }
}
