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
 * P9：健康检查加固（上线前）。
 *
 * <p>背景：此前 {@code /actuator/health} 包含全部 indicator —— 邮件 SMTP 一不通整个应用
 * 就 503 DOWN，而 Dockerfile 的 HEALTHCHECK 查的正是它。现在：
 * <ul>
 *   <li>{@code /actuator/health/liveness} 不查外部依赖，进程活着就 UP；</li>
 *   <li>{@code /actuator/health/readiness} 只查进程 + 数据库（Redis/邮件可选）；</li>
 *   <li>总览 {@code /actuator/health} 也不再被 mail / redis 拖成 DOWN。</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@org.springframework.test.context.ActiveProfiles("test")
@org.springframework.test.context.TestPropertySource(properties = {
        // 让测试上下文里真有一个「连不通的 SMTP」：如果 mail indicator 还开着，这里就会 503
        "spring.mail.host=127.0.0.1",
        "spring.mail.port=1",
        "spring.mail.username=probe@test.local",
        "spring.mail.password=x",
})
class HealthProbesTest {

    @LocalServerPort int port;
    private final HttpClient http = HttpClient.newHttpClient();

    private record Res(int status, String body) {}

    private Res get(String path) throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .GET().build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new Res(r.statusCode(), r.body());
    }

    @Test
    void liveness_不查外部依赖_是_200_UP() throws Exception {
        Res r = get("/actuator/health/liveness");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body()).contains("\"status\":\"UP\"");
    }

    @Test
    void readiness_只查进程与数据库_是_200_UP() throws Exception {
        Res r = get("/actuator/health/readiness");
        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body()).contains("\"status\":\"UP\"");
    }

    @Test
    void 邮件连不通时_总览与就绪探针都不再是_DOWN() throws Exception {
        Res overview = get("/actuator/health");
        assertThat(overview.status()).as(overview.body()).isEqualTo(200);
        assertThat(overview.body()).contains("\"status\":\"UP\"");
        assertThat(get("/actuator/health/readiness").status()).isEqualTo(200);
    }

    @Test
    void 健康端点不需要登录_但只暴露_health() throws Exception {
        assertThat(get("/actuator/health").status()).isEqualTo(200);
        // 只 include health：其它 actuator 端点不对外（404）
        assertThat(get("/actuator/env").status()).isEqualTo(404);
        assertThat(get("/actuator/beans").status()).isEqualTo(404);
        // show-details: never：总览不泄露组件细节
        assertThat(get("/actuator/health").body()).doesNotContain("components");
    }
}
