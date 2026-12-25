package com.change.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P9：每日营养目标（{@code /api/goals}）的 HTTP 集成测试。
 *
 * <p>真端口 + 真 Spring Security + 真 MySQL 之外的真实 SQLite（测试 profile）；
 * 每个用户只碰自己的行；未登录 401；范围校验给中文 400；清空后再读是全空视图。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@org.springframework.test.context.ActiveProfiles("test")
@org.springframework.test.context.TestPropertySource(properties = "change.auth.open-all=false")
class GoalControllerTest extends com.change.security.LoggedInTestBase {

    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired com.change.repo.AppUserRepo users;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired com.change.security.JwtService jwt;

    private final HttpClient http = HttpClient.newHttpClient();
    private String aliceToken;
    private String bobToken;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM user_goal");
        aliceToken = jwt.issueAccess(testUser.id, testUser.role);
        bobToken = tokenForNewUser("goal-bob-" + System.nanoTime() + "@test.local");
    }

    @AfterEach
    void tearDown() {
        jdbc.update("DELETE FROM user_goal");
    }

    private String tokenForNewUser(String email) {
        var u = new com.change.domain.AppUser();
        u.email = email;
        u.passwordHash = "$2a$10$notarealhashnotarealhashnotarealhashnotarealhashnotareal";
        u.role = com.change.domain.AppUser.ROLE_USER;
        u.enabled = true;
        u.createdAt = java.time.LocalDateTime.now();
        u = users.save(u);
        return jwt.issueAccess(u.id, u.role);
    }

    private record Res(int status, JsonNode body) {}

    private Res call(String method, String path, String token, Object body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json");
        if (token != null) b.header("Authorization", "Bearer " + token);
        String payload = body == null ? null : (body instanceof String s ? s : json.writeValueAsString(body));
        b.method(method, payload == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
        HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new Res(r.statusCode(), r.body().isBlank() ? null : json.readTree(r.body()));
    }

    @Test
    void 未登录读写目标都是_401() throws Exception {
        assertThat(call("GET", "/api/goals", null, null).status()).isEqualTo(401);
        assertThat(call("PUT", "/api/goals", null, Map.of("kcal", 2000)).status()).isEqualTo(401);
        assertThat(call("DELETE", "/api/goals", null, null).status()).isEqualTo(401);
    }

    @Test
    void 没设过目标时_GET_返回四个_null_的视图而不是_404() throws Exception {
        Res r = call("GET", "/api/goals", aliceToken, null);
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body().path("kcal").isNull()).isTrue();
        assertThat(r.body().path("protein").isNull()).isTrue();
        assertThat(r.body().path("carb").isNull()).isTrue();
        assertThat(r.body().path("fat").isNull()).isTrue();
        assertThat(r.body().path("updatedAt").isNull()).isTrue();
    }

    @Test
    void 保存后读回一致_再保存是整行覆盖_null_会清掉那一项() throws Exception {
        Res saved = call("PUT", "/api/goals", aliceToken,
                Map.of("kcal", 2100, "protein", 140.5, "carb", 240, "fat", 65));
        assertThat(saved.status()).isEqualTo(200);
        assertThat(saved.body().path("kcal").asDouble()).isEqualTo(2100.0);
        assertThat(saved.body().path("protein").asDouble()).isEqualTo(140.5);
        assertThat(saved.body().path("updatedAt").isNull()).isFalse();

        Res got = call("GET", "/api/goals", aliceToken, null);
        assertThat(got.body().path("kcal").asDouble()).isEqualTo(2100.0);
        assertThat(got.body().path("protein").asDouble()).isEqualTo(140.5);
        assertThat(got.body().path("carb").asDouble()).isEqualTo(240.0);
        assertThat(got.body().path("fat").asDouble()).isEqualTo(65.0);

        // 整行覆盖：只给 kcal，其它三项变 null（= 清掉）
        Res overwrite = call("PUT", "/api/goals", aliceToken, Map.of("kcal", 1900));
        assertThat(overwrite.status()).isEqualTo(200);
        assertThat(overwrite.body().path("kcal").asDouble()).isEqualTo(1900.0);
        assertThat(overwrite.body().path("protein").isNull()).isTrue();
        assertThat(overwrite.body().path("carb").isNull()).isTrue();
        assertThat(overwrite.body().path("fat").isNull()).isTrue();

        // 再存一次：仍只有一行（不重复插）
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_goal", Integer.class)).isEqualTo(1);
    }

    @Test
    void 小数四舍五入到一位_整数不带小数点() throws Exception {
        Res r = call("PUT", "/api/goals", aliceToken, Map.of("kcal", 2100.26, "protein", 140));
        assertThat(r.body().path("kcal").asDouble()).isEqualTo(2100.3);
        assertThat(r.body().path("protein").asDouble()).isEqualTo(140.0);
    }

    @Test
    void 负数与超上限都是_400_中文原因_且不落库() throws Exception {
        Res neg = call("PUT", "/api/goals", aliceToken, Map.of("kcal", -1));
        assertThat(neg.status()).isEqualTo(400);
        assertThat(neg.body().path("error").asText()).contains("热量").contains("不能为负");

        Res big = call("PUT", "/api/goals", aliceToken, Map.of("kcal", 20000));
        assertThat(big.status()).isEqualTo(400);
        assertThat(big.body().path("error").asText()).contains("太大了");

        Res badProtein = call("PUT", "/api/goals", aliceToken, Map.of("protein", 2000));
        assertThat(badProtein.status()).isEqualTo(400);
        assertThat(badProtein.body().path("error").asText()).contains("蛋白质");

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_goal", Integer.class)).isZero();
    }

    @Test
    void 清空后读回全空_没有目标时清空也成功() throws Exception {
        call("PUT", "/api/goals", aliceToken, Map.of("kcal", 1800, "protein", 120));
        Res cleared = call("DELETE", "/api/goals", aliceToken, null);
        assertThat(cleared.status()).isEqualTo(200);
        assertThat(cleared.body().path("cleared").asBoolean()).isTrue();

        Res got = call("GET", "/api/goals", aliceToken, null);
        assertThat(got.body().path("kcal").isNull()).isTrue();
        // 再清一次（本来就没有）也成功
        assertThat(call("DELETE", "/api/goals", aliceToken, null).status()).isEqualTo(200);
    }

    @Test
    void 目标按用户隔离_bob_既看不到也改不到_alice_的() throws Exception {
        call("PUT", "/api/goals", aliceToken, Map.of("kcal", 2100, "protein", 140));

        Res bobGet = call("GET", "/api/goals", bobToken, null);
        assertThat(bobGet.body().path("kcal").isNull()).isTrue();

        call("PUT", "/api/goals", bobToken, Map.of("kcal", 1500));
        call("DELETE", "/api/goals", bobToken, null);

        Res aliceGet = call("GET", "/api/goals", aliceToken, null);
        assertThat(aliceGet.body().path("kcal").asDouble()).isEqualTo(2100.0);
        assertThat(aliceGet.body().path("protein").asDouble()).isEqualTo(140.0);
    }
}
