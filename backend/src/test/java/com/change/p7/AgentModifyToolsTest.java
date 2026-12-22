package com.change.p7;

import com.change.agent.AgentTools;
import com.change.domain.AppUser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * P7：用户一句话让智能体改已有记录。
 *
 * <p>测的是「查询明细拿 id → update_* 改 → 写 agent 变更日志」这条链，以及归属隔离
 * （改不到别人的记录）。不依赖真模型。P8 起撤销上一步的入口已删除，相关断言改为核对变更日志。
 */
@SpringBootTest
@ActiveProfiles("test")
@Transactional
class AgentModifyToolsTest extends com.change.security.LoggedInTestBase {

    @Autowired AgentTools tools;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;

    private long newExercise(String name) {
        jdbc.update("INSERT INTO exercise(name_en, default_unit, is_compound, archived) VALUES (?, 'kg', 1, 0)", name);
        return jdbc.queryForObject("SELECT MAX(id) FROM exercise WHERE name_en = ?", Long.class, name);
    }

    private JsonNode call(String name, String args) throws Exception {
        return json.readTree(tools.execute(name, args));
    }

    @Test
    void 修改类工具的_schema_只把真正必填的列进_required() throws Exception {
        Map<String, List<String>> expected = Map.of(
                "update_workout_set", List.of("setId"),
                "update_body_metric", List.of("id"),
                "update_workout_session", List.of("sessionId"),
                "update_meal", List.of("mealId"),
                "update_meal_item", List.of("mealItemId"),
                "add_meal_item", List.of("mealId", "foodId", "amount"),
                "list_meals", List.of(),
                "list_body_metrics", List.of());
        for (var e : expected.entrySet()) {
            var spec = tools.specs().stream().filter(s -> s.name().equals(e.getKey())).findFirst().orElseThrow();
            JsonNode schema = json.readTree(spec.parametersJson());
            List<String> required = new ArrayList<>();
            schema.path("required").forEach(n -> required.add(n.asText()));
            assertThat(required).as(e.getKey() + " 的 required").containsExactlyInAnyOrderElementsOf(e.getValue());
            // 可选字段不能是必填：required 里出现的必须在 properties 里
            for (String r : required) assertThat(schema.path("properties").has(r)).isTrue();
        }
    }

    @Test
    void 查明细拿到_setId_改重量次数_并留痕() throws Exception {
        long ex = newExercise("ZZ P7 Bench");
        var rec = call("record_workout",
                "{\"date\":\"2026-11-02\",\"title\":\"原训练\",\"exerciseId\":" + ex
                        + ",\"sets\":[{\"weight\":60,\"reps\":8}]}");
        long sessionId = rec.path("sessionId").asLong();

        var detail = call("session_detail", "{\"sessionId\":" + sessionId + "}");
        assertThat(detail.path("title").asText()).isEqualTo("原训练");
        long setId = detail.path("exercises").get(0).path("sets").get(0).path("id").asLong();

        var upd = call("update_workout_set",
                "{\"setId\":" + setId + ",\"weight\":65.5,\"reps\":6,\"completed\":true}");
        assertThat(upd.path("ok").asBoolean()).isTrue();
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT weight, repetitions, completed FROM workout_set WHERE id = ?", setId);
        assertThat(((Number) row.get("weight")).doubleValue()).isEqualTo(65.5);
        assertThat(((Number) row.get("repetitions")).intValue()).isEqualTo(6);

        // 审计：这条改动记成 agent 的 update（变更日志按来源区分谁改的）
        Map<String, Object> log = jdbc.queryForMap(
                "SELECT id, origin, action FROM change_log WHERE target_table='workout_set' AND target_id=? ORDER BY id DESC LIMIT 1", setId);
        assertThat(log.get("origin")).isEqualTo("agent");
        assertThat(log.get("action")).isEqualTo("update");

        // P8：变更日志保留完整前后快照（谁改的、改前改后各是什么）
        Map<String, Object> logFull = jdbc.queryForMap(
                "SELECT before_json, after_json FROM change_log WHERE target_table='workout_set' AND target_id=? ORDER BY id DESC LIMIT 1", setId);
        assertThat(String.valueOf(logFull.get("before_json"))).contains("60");
        assertThat(String.valueOf(logFull.get("after_json"))).contains("65.5");
    }

    @Test
    void 改训练标题和日期_以及追加动作() throws Exception {
        long ex = newExercise("ZZ P7 Row");
        long ex2 = newExercise("ZZ P7 Curl");
        var rec = call("record_workout",
                "{\"date\":\"2026-11-03\",\"exerciseId\":" + ex + ",\"sets\":[{\"weight\":40,\"reps\":10}]}");
        long sessionId = rec.path("sessionId").asLong();

        call("update_workout_session",
                "{\"sessionId\":" + sessionId + ",\"title\":\"拉日\",\"date\":\"2026-11-04\",\"perceivedState\":\"不错\"}");
        Map<String, Object> s = jdbc.queryForMap(
                "SELECT title, perceived_state FROM workout_session WHERE id = ?", sessionId);
        assertThat(s.get("title")).isEqualTo("拉日");
        assertThat(s.get("perceived_state")).isEqualTo("不错");

        var added = call("add_workout_exercise",
                "{\"sessionId\":" + sessionId + ",\"exerciseId\":" + ex2
                        + ",\"sets\":[{\"weight\":12.5,\"reps\":12},{\"weight\":12.5,\"reps\":10}]}");
        assertThat(added.path("sets").asInt()).isEqualTo(2);
        var detail = call("session_detail", "{\"sessionId\":" + sessionId + "}");
        assertThat(detail.path("exercises")).hasSize(2);
        assertThat(detail.path("exercises").get(1).path("orderIndex").asInt()).isEqualTo(1);
        assertThat(detail.path("exercises").get(1).path("sets")).hasSize(2);
    }

    @Test
    void 改一餐的餐次备注条目份量并追加条目() throws Exception {
        long foodId = jdbc.queryForObject("SELECT id FROM food ORDER BY id LIMIT 1", Long.class);
        var rec = call("record_meal",
                "{\"date\":\"2026-11-05\",\"slot\":\"lunch\",\"note\":\"原备注\",\"items\":[{\"foodId\":" + foodId + ",\"grams\":100}]}");
        long mealId = rec.path("mealId").asLong();

        var meals = call("list_meals", "{\"date\":\"2026-11-05\"}");
        assertThat(meals).hasSize(1);
        assertThat(meals.get(0).path("id").asLong()).isEqualTo(mealId);
        long itemId = meals.get(0).path("items").get(0).path("mealItemId").asLong();

        // 改一餐：餐次改晚餐、备注清空
        call("update_meal", "{\"mealId\":" + mealId + ",\"slot\":\"dinner\",\"note\":\"\"}");
        Map<String, Object> meal = jdbc.queryForMap("SELECT slot, note FROM meal WHERE id = ?", mealId);
        assertThat(meal.get("slot")).isEqualTo("dinner");
        assertThat(meal.get("note")).isNull();

        // 改条目：只改克数（原单位为空 = 按克）
        call("update_meal_item", "{\"mealItemId\":" + itemId + ",\"amount\":150}");
        Map<String, Object> item = jdbc.queryForMap("SELECT amount, grams FROM meal_item WHERE id = ?", itemId);
        assertThat(((Number) item.get("amount")).doubleValue()).isEqualTo(150.0);
        assertThat(((Number) item.get("grams")).doubleValue()).isEqualTo(150.0);

        // 追加条目
        var add = call("add_meal_item", "{\"mealId\":" + mealId + ",\"foodId\":" + foodId + ",\"amount\":50}");
        long newItemId = add.path("mealItemId").asLong();
        assertThat(newItemId).isPositive();
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM meal_item WHERE meal_id = ?", Integer.class, mealId);
        assertThat(n).isEqualTo(2);

        // 这条改动是 agent 的 update
        String origin = jdbc.queryForObject(
                "SELECT origin FROM change_log WHERE target_table='meal_item' AND target_id=? ORDER BY id DESC LIMIT 1",
                String.class, itemId);
        assertThat(origin).isEqualTo("agent");

        // 追加条目的日志是 agent 的 insert（target=meal_item，新条目 id）
        String addOrigin = jdbc.queryForObject(
                "SELECT origin FROM change_log WHERE target_table='meal_item' AND target_id=? ORDER BY id DESC LIMIT 1",
                String.class, newItemId);
        assertThat(addOrigin).isEqualTo("agent");
        // 原条目仍在，且克数是改后的 150
        Map<String, Object> after = jdbc.queryForMap("SELECT amount, grams FROM meal_item WHERE id = ?", itemId);
        assertThat(((Number) after.get("amount")).doubleValue()).isEqualTo(150.0);
    }

    @Test
    void 改身体数据_数值与备注_并留痕() throws Exception {
        var rec = call("record_body_metric",
                "{\"date\":\"2026-11-06\",\"metricType\":\"weight\",\"value\":70.0,\"note\":\"早上\"}");
        long id = rec.path("id").asLong();

        var list = call("list_body_metrics", "{\"type\":\"weight\",\"from\":\"2026-11-06\",\"to\":\"2026-11-06\"}");
        assertThat(list).hasSize(1);
        assertThat(list.get(0).path("id").asLong()).isEqualTo(id);

        call("update_body_metric", "{\"id\":" + id + ",\"value\":69.4,\"note\":\"空腹\"}");
        Map<String, Object> row = jdbc.queryForMap("SELECT value, note, unit FROM body_metric WHERE id = ?", id);
        assertThat(((Number) row.get("value")).doubleValue()).isEqualTo(69.4);
        assertThat(row.get("note")).isEqualTo("空腹");
        assertThat(row.get("unit")).isEqualTo("kg");

        String origin = jdbc.queryForObject(
                "SELECT origin FROM change_log WHERE target_table='body_metric' AND target_id=? ORDER BY id DESC LIMIT 1",
                String.class, id);
        assertThat(origin).isEqualTo("agent");

        // 前后快照都在日志里
        Map<String, Object> logFull = jdbc.queryForMap(
                "SELECT before_json, after_json FROM change_log WHERE target_table='body_metric' AND target_id=? ORDER BY id DESC LIMIT 1", id);
        assertThat(String.valueOf(logFull.get("before_json"))).contains("70.0");
        assertThat(String.valueOf(logFull.get("after_json"))).contains("69.4");
    }

    @Test
    void 改不了别人的记录() throws Exception {
        long ex = newExercise("ZZ P7 Other");
        var rec = call("record_workout",
                "{\"date\":\"2026-11-07\",\"exerciseId\":" + ex + ",\"sets\":[{\"weight\":30,\"reps\":10}]}");
        long sessionId = rec.path("sessionId").asLong();
        long setId = call("session_detail", "{\"sessionId\":" + sessionId + "}")
                .path("exercises").get(0).path("sets").get(0).path("id").asLong();
        var mrec = call("record_body_metric",
                "{\"date\":\"2026-11-07\",\"metricType\":\"weight\",\"value\":80.0}");
        long metricId = mrec.path("id").asLong();

        AppUser bob = new AppUser();
        bob.email = "bob-p7-" + UUID.randomUUID().toString().substring(0, 8) + "@test.local";
        bob.passwordHash = "$2a$10$notarealhashnotarealhashnotarealhashnotarealhashnotareal";
        bob.role = AppUser.ROLE_USER;
        bob.enabled = true;
        bob.createdAt = LocalDateTime.now();
        bob = jdbc.getDataSource() != null ? saveUser(bob) : bob;
        final long bobId = bob.id;

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(bob, null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        try {
            assertThatThrownBy(() -> tools.execute("update_workout_set", "{\"setId\":" + setId + ",\"weight\":1}"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("找不到");
            assertThatThrownBy(() -> tools.execute("update_body_metric", "{\"id\":" + metricId + ",\"value\":1}"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("找不到");
            assertThatThrownBy(() -> tools.execute("update_workout_session", "{\"sessionId\":" + sessionId + ",\"title\":\"x\"}"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("找不到");
            assertThat(tools.execute("list_body_metrics", "{}")).doesNotContain("80.0");
        } finally {
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(testUser, null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        }
        // 原数据没被改
        assertThat(((Number) jdbc.queryForMap("SELECT weight FROM workout_set WHERE id = ?", setId).get("weight")).doubleValue())
                .isEqualTo(30.0);
        assertThat(((Number) jdbc.queryForMap("SELECT value FROM body_metric WHERE id = ?", metricId).get("value")).doubleValue())
                .isEqualTo(80.0);
        assertThat(bobId).isPositive();
    }

    @Autowired com.change.repo.AppUserRepo users;

    private AppUser saveUser(AppUser u) {
        return users.save(u);
    }
}
