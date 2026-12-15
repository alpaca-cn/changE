package com.change.security;

import com.change.domain.AppUser;
import com.change.repo.AppUserRepo;
import com.change.service.BodyMetricService;
import com.change.service.NutritionService;
import com.change.service.WorkoutService;
import com.change.service.WeeklyVolumeService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 多用户隔离的哨兵。
 *
 * ## 这个测试为什么必须存在
 *
 * 加 `user_id` 列很容易；**让每一条查询都带上它**很难。而漏掉的表现是**静默的**：
 * 不报错、不崩溃，只是返回了别人的数据 —— 或者反过来，自己的数据莫名消失。
 *
 * 上面那些「带过滤」的改动，任何一处写错（条件漏了、参数顺序错了、
 * `WHERE` 放错子查询层级）都不会被编译器和类型系统发现。只有用**两个真实用户
 * 互相访问**才能验出来。
 *
 * ## 每一个用例都是在模拟一次攻击
 *
 * 「用户 A 能不能拿到用户 B 的数据」——如果能，这个用例就红。
 */
@SpringBootTest
@ActiveProfiles("test")
@Transactional
class UserIsolationTest {

    @Autowired AppUserRepo users;
    @Autowired WorkoutService workouts;
    @Autowired NutritionService nutrition;
    @Autowired BodyMetricService metrics;
    @Autowired WeeklyVolumeService volumes;
    @Autowired JdbcTemplate jdbc;

    private AppUser alice;
    private AppUser bob;

    @BeforeEach
    void setUp() {
        alice = newUser("alice-isolation@test.local");
        bob = newUser("bob-isolation@test.local");
    }

    @AfterEach
    void tearDown() {
        // 不清理 SecurityContext 会污染下一个用例（它是 ThreadLocal）
        SecurityContextHolder.clearContext();
    }

    private AppUser newUser(String email) {
        AppUser u = new AppUser();
        u.email = email;
        u.passwordHash = "$2a$10$notarealhashnotarealhashnotarealhashnotarealhashnotareal";
        u.role = AppUser.ROLE_USER;
        u.enabled = true;
        u.createdAt = java.time.LocalDateTime.now();
        return users.save(u);
    }

    /** 切到某个用户身份。模拟 JwtAuthFilter 认证成功后的状态。 */
    private void as(AppUser u) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        u, null, List.of(new SimpleGrantedAuthority("ROLE_" + u.role))));
    }

    // ── 训练 ──────────────────────────────────────────────────

    @Test
    @DisplayName("A 记的训练，B 在「最近训练」里看不到")
    void recent_sessions_are_scoped_per_user() {
        long exerciseId = existingExerciseId();

        as(alice);
        workouts.recordSession(sessionInput(exerciseId, LocalDate.now()));

        as(bob);
        assertThat(workouts.recentSessions())
                .as("B 不应该看到 A 的训练")
                .isEmpty();

        as(alice);
        assertThat(workouts.recentSessions())
                .as("A 自己的应该在")
                .hasSize(1);
    }

    @Test
    @DisplayName("B 拿着 A 的训练 id 查详情，得到空（当作不存在）")
    void session_detail_is_scoped_per_user() {
        long exerciseId = existingExerciseId();

        as(alice);
        var result = workouts.recordSession(sessionInput(exerciseId, LocalDate.now()));
        long aliceSessionId = result.sessionId();

        as(bob);
        assertThat(workouts.sessionDetail(aliceSessionId))
                .as("越权查询必须返回 empty，由上层变成 404 —— 不能告诉对方「存在但不是你的」")
                .isEmpty();
    }

    @Test
    @DisplayName("周容量只统计自己的训练")
    void weekly_volume_is_scoped_per_user() {
        long exerciseId = existingExerciseId();
        LocalDate today = LocalDate.now();

        as(alice);
        workouts.recordSession(sessionInput(exerciseId, today));

        as(bob);
        double bobsTotal = volumes.weekly(today).muscles().stream()
                .mapToDouble(WeeklyVolumeService.MuscleVolume::sets)
                .sum();
        assertThat(bobsTotal)
                .as("B 本周容量必须是 0：A 的组不能算进 B 的")
                .isZero();

        as(alice);
        double alicesTotal = volumes.weekly(today).muscles().stream()
                .mapToDouble(WeeklyVolumeService.MuscleVolume::sets)
                .sum();
        assertThat(alicesTotal)
                .as("A 自己记的组应当被算进去")
                .isGreaterThan(0);
    }

    // ── 饮食 ──────────────────────────────────────────────────

    @Test
    @DisplayName("A 记的餐，B 按日期查不到")
    void meals_are_scoped_per_user() {
        long foodId = newFood("隔离测试食物");

        as(alice);
        nutrition.recordMeal(mealInput(foodId, LocalDate.now()));

        as(bob);
        assertThat(nutrition.mealsOn(LocalDate.now()))
                .as("B 不应该看到 A 的餐")
                .isEmpty();
    }

    @Test
    @DisplayName("B 拿着 A 的餐 id 改餐次，被当作不存在")
    void move_meal_of_another_user_is_rejected() {
        long foodId = newFood("隔离测试食物");

        as(alice);
        nutrition.recordMeal(mealInput(foodId, LocalDate.now()));
        long aliceMealId = jdbc.queryForObject("SELECT MAX(id) FROM meal", Long.class);

        as(bob);
        // 期望抛异常（当作不存在），而不是真的把 A 的餐改掉
        org.assertj.core.api.Assertions
                .assertThatThrownBy(() -> nutrition.moveMeal(aliceMealId, "dinner"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("B 删不掉 A 的餐")
    void delete_meal_of_another_user_is_rejected() {
        long foodId = newFood("隔离测试食物");

        as(alice);
        nutrition.recordMeal(mealInput(foodId, LocalDate.now()));
        long aliceMealId = jdbc.queryForObject("SELECT MAX(id) FROM meal", Long.class);

        as(bob);
        org.assertj.core.api.Assertions
                .assertThatThrownBy(() -> nutrition.deleteMeal(aliceMealId))
                .isInstanceOf(IllegalArgumentException.class);

        // 反向确认：A 的餐还在
        as(alice);
        assertThat(nutrition.mealDetail(aliceMealId)).isPresent();
    }

    // ── 身体数据 ──────────────────────────────────────────────

    @Test
    @DisplayName("身体数据的类型概览只算自己的")
    void body_metric_types_are_scoped_per_user() {
        as(alice);
        metrics.record(new BodyMetricService.MetricInput("2026-12-01", "weight", 70.5, "kg", null));

        as(bob);
        assertThat(metrics.types())
                .as("B 没有任何身体数据，概览应当是空的")
                .isEmpty();

        as(alice);
        assertThat(metrics.types())
                .as("A 自己的应当有一条")
                .isNotEmpty();
    }

    // ── 辅助 ──────────────────────────────────────────────────

    /**
     * 建一个动作，**并挂上一块肌肉**（全局字典，不归属任何人）。
     *
     * <p>为什么必须挂肌肉：周容量的 SQL 要 JOIN `exercise_muscle` 才知道
     * 这组训练算到哪块肌群。只建动作不建关联的话，容量永远是 0 ——
     * 而那不是 bug，是数据不全。
     *
     * <p>为什么不用「取现成的」：测试 profile 下动作库不一定导入过，
     * 依赖环境数据的测试会在别人机器上无缘无故地红。
     */
    private long existingExerciseId() {
        jdbc.update("INSERT INTO exercise(name_en, is_compound, default_unit, archived)"
                + " VALUES (?, 1, ?, 0)", "isolation-test-exercise", "kg");
        long exerciseId = jdbc.queryForObject("SELECT last_insert_rowid()", Long.class);

        // 主肌群挂一块（muscle_group 是全局字典，一定有数据）
        Long muscleId = jdbc.queryForObject(
                "SELECT MIN(id) FROM muscle_group", Long.class);
        assertThat(muscleId).as("肌群字典应当有数据").isNotNull();
        jdbc.update("INSERT INTO exercise_muscle(exercise_id, muscle_group_id, role)"
                + " VALUES (?, ?, 'primary')", exerciseId, muscleId);

        return exerciseId;
    }

    private long newFood(String nameZh) {
        jdbc.update("INSERT INTO food(name_zh, source, kcal_per100, protein_per100, carb_per100,"
                + " fat_per100, fiber_per100, sodium_per100)"
                + " VALUES (?, 'manual', 100, 10, 20, 5, 1, 300)", nameZh);
        return jdbc.queryForObject("SELECT last_insert_rowid()", Long.class);
    }

    private WorkoutService.SessionInput sessionInput(long exerciseId, LocalDate date) {
        return new WorkoutService.SessionInput(
                date, "隔离测试", null, null, null, null,
                List.of(new WorkoutService.ExerciseInput(
                        exerciseId, null, null,
                        List.of(new WorkoutService.SetInput(
                                "normal", 60.0, 8, null, false, null, null,
                                true, null, null)))));
    }

    private NutritionService.MealInput mealInput(long foodId, LocalDate date) {
        return new NutritionService.MealInput(
                date, "lunch", null, "隔离测试",
                List.of(new NutritionService.ItemInput(foodId, 100.0, null)));
    }
}
