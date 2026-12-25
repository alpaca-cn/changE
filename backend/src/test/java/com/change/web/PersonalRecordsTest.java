package com.change.web;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P9：{@code GET /api/progress/personal-records?exerciseId=} 个人纪录。
 *
 * <p>用真实录入接口（{@code POST /api/sessions}）造两次训练，核对：
 * 估算 1RM 最高、最大重量（第一次做到的那天）、单次最大吨位、训练日数、只看已完成的组、
 * 没练过的动作是 200 + 全 null、别人的数据不串进来。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@org.springframework.test.context.ActiveProfiles("test")
@org.springframework.test.context.TestPropertySource(properties = "change.auth.open-all=false")
class PersonalRecordsTest extends com.change.security.LoggedInTestBase {

    @LocalServerPort int port;
    @Autowired com.change.security.JwtService jwt;
    @Autowired com.change.repo.ExerciseRepo exercises;
    @Autowired com.change.repo.AppUserRepo users;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired com.fasterxml.jackson.databind.ObjectMapper json;

    private final HttpClient http = HttpClient.newHttpClient();

    private HttpResponse<String> call(String method, String path, String token, Object body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json");
        if (token != null) b.header("Authorization", "Bearer " + token);
        String payload = body == null ? null : (body instanceof String s ? s : json.writeValueAsString(body));
        b.method(method, payload == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    @org.junit.jupiter.api.BeforeEach
    void cleanupBefore() {
        jdbc.update("DELETE FROM workout_session WHERE title IN ('PR 测试','bob 的训练')");
    }

    @org.junit.jupiter.api.AfterEach
    void cleanup() {
        // 共享 SQLite 库里其它测试会查「最近 5 次训练」；本测试造的训练必须清掉，且日期用 2020 年，
        // 避免把别的测试依赖的 2026-10-14 挤出 top5。
        Long uid = testUser == null ? null : testUser.id;
        if (uid != null) {
            jdbc.update("DELETE FROM workout_set WHERE session_exercise_id IN (SELECT se.id FROM session_exercise se JOIN workout_session ws ON ws.id = se.session_id WHERE ws.user_id = ?)", uid);
            jdbc.update("DELETE FROM session_exercise WHERE session_id IN (SELECT id FROM workout_session WHERE user_id = ?)", uid);
            jdbc.update("DELETE FROM workout_session WHERE user_id = ?", uid);
        }
        jdbc.update("DELETE FROM workout_session WHERE title = 'bob 的训练'");
    }

    private String myToken() {
        return jwt.issueAccess(testUser.id, testUser.role);
    }

    private long anyStrengthExercise() {
        // 测试 profile 不导入 876 条种子动作；自己造一个力量动作（name_en 有唯一索引，带纳秒后缀防撞）
        String name = "PR Test Bench " + System.nanoTime();
        jdbc.update("INSERT INTO exercise (name_en, name_zh, equipment, is_compound, default_unit, archived, category) VALUES (?, ?, 'barbell', 1, 'kg', 0, 'strength')",
                name, "PR 测试卧推");
        return jdbc.queryForObject("SELECT id FROM exercise WHERE name_en = ?", Long.class, name);
    }

    private record SetSpec(double weight, int reps, boolean completed) {}

    private void record(String date, long exerciseId, SetSpec... sets) throws Exception {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < sets.length; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"setType\":\"normal\",\"weight\":").append(sets[i].weight())
                    .append(",\"repetitions\":").append(sets[i].reps())
                    .append(",\"completed\":").append(sets[i].completed()).append('}');
        }
        sb.append(']');
        String body = "{\"sessionDate\":\"" + date + "\",\"title\":\"PR 测试\",\"exercises\":[{\"exerciseId\":"
                + exerciseId + ",\"sets\":" + sb + "}]}";
        HttpResponse<String> r = call("POST", "/api/sessions", myToken(), body);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
    }

    private com.fasterxml.jackson.databind.JsonNode pr(long exerciseId) throws Exception {
        HttpResponse<String> r = call("GET", "/api/progress/personal-records?exerciseId=" + exerciseId, myToken(), null);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        return json.readTree(r.body());
    }

    @Test
    void 没练过的动作_是_200_加全_null_而不是_404() throws Exception {
        long ex = anyStrengthExercise();
        var n = pr(ex);
        assertThat(n.path("exerciseId").asLong()).isEqualTo(ex);
        assertThat(n.path("bestE1rm").isNull()).isTrue();
        assertThat(n.path("bestWeight").isNull()).isTrue();
        assertThat(n.path("bestVolume").isNull()).isTrue();
        assertThat(n.path("sessions").asInt()).isZero();
    }

    @Test
    void 动作不存在是_404() throws Exception {
        HttpResponse<String> r = call("GET", "/api/progress/personal-records?exerciseId=99999999", myToken(), null);
        assertThat(r.statusCode()).isEqualTo(404);
    }

    @Test
    void 纪录只算已完成的组_并列取第一次做到的那天_吨位按训练日聚合() throws Exception {
        long ex = anyStrengthExercise();
        jdbc.update("DELETE FROM workout_set WHERE session_exercise_id IN (SELECT se.id FROM session_exercise se JOIN workout_session ws ON ws.id = se.session_id WHERE ws.user_id = ?)", testUser.id);
        jdbc.update("DELETE FROM session_exercise WHERE session_id IN (SELECT id FROM workout_session WHERE user_id = ?)", testUser.id);
        jdbc.update("DELETE FROM workout_session WHERE user_id = ?", testUser.id);

        // 2020-01-01：60kg×8（估算 1RM 76.0）、60kg×8；未完成的 120kg×1 不参与任何纪录
        record("2020-01-01", ex, new SetSpec(60, 8, true), new SetSpec(60, 8, true), new SetSpec(120, 1, false));
        // 2020-01-05：65kg×6（估算 78.0，成为新的 1RM 纪录）、55kg×12（吨位最大的一天 = 65*6+55*12 = 1050）
        record("2020-01-05", ex, new SetSpec(65, 6, true), new SetSpec(55, 12, true));
        // 2020-01-10：65kg×6（与 12-05 并列，不更新 1RM 日期）；70kg×1（最大重量 70，估算 70 < 78，不更新 1RM）
        record("2020-01-10", ex, new SetSpec(65, 6, true), new SetSpec(70, 1, true));

        var n = pr(ex);
        // 1RM 最高 78.0（65×6），第一次做到是 12-05
        assertThat(n.path("bestE1rm").asDouble()).isEqualTo(78.0);
        assertThat(n.path("bestE1rmDate").asText()).isEqualTo("2020-01-05");
        // 最大重量 70（12-10），不是未完成的 120
        assertThat(n.path("bestWeight").asDouble()).isEqualTo(70.0);
        assertThat(n.path("bestWeightReps").asInt()).isEqualTo(1);
        assertThat(n.path("bestWeightDate").asText()).isEqualTo("2020-01-10");
        // 单次最大吨位：12-05 = 390 + 660 = 1050（12-10 = 390 + 70 = 460）
        assertThat(n.path("bestVolume").asDouble()).isEqualTo(1050.0);
        assertThat(n.path("bestVolumeDate").asText()).isEqualTo("2020-01-05");
        assertThat(n.path("sessions").asInt()).isEqualTo(3);
    }

    @Test
    void 个人纪录按用户隔离_别人的训练不计入我的() throws Exception {
        long ex = anyStrengthExercise();
        var bob = new com.change.domain.AppUser();
        bob.email = "pr-bob-" + System.nanoTime() + "@test.local";
        bob.passwordHash = "$2a$10$notarealhashnotarealhashnotarealhashnotarealhashnotareal";
        bob.role = com.change.domain.AppUser.ROLE_USER;
        bob.enabled = true;
        bob.createdAt = java.time.LocalDateTime.now();
        bob = users.save(bob);
        String bobToken = jwt.issueAccess(bob.id, bob.role);
        String body = "{\"sessionDate\":\"2020-01-20\",\"title\":\"bob 的训练\",\"exercises\":[{\"exerciseId\":" + ex
                + ",\"sets\":[{\"setType\":\"normal\",\"weight\":200,\"repetitions\":1,\"completed\":true}]}]}";
        assertThat(call("POST", "/api/sessions", bobToken, body).statusCode()).isEqualTo(200);

        // alice（testUser）看不到 bob 的 200kg
        var n = pr(ex);
        assertThat(n.path("bestWeight").isNull() || n.path("bestWeight").asDouble() < 200).isTrue();
        // bob 看得到自己的
        HttpResponse<String> rb = call("GET", "/api/progress/personal-records?exerciseId=" + ex, bobToken, null);
        assertThat(json.readTree(rb.body()).path("bestWeight").asDouble()).isEqualTo(200.0);
    }

    @Test
    void 未带_token_是_401() throws Exception {
        HttpResponse<String> r = call("GET", "/api/progress/personal-records?exerciseId=" + anyStrengthExercise(), null, null);
        assertThat(r.statusCode()).isEqualTo(401);
    }
}
