package com.change.security;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * JWT 与 refresh 的单元测试。
 *
 * <p><b>需要 Redis</b>（refresh 存在那里）。Redis 不可用时**整个类跳过**，
 * 而不是红一片 —— 这个类的价值是验证 token 逻辑，不是验证「你的 Redis 起没起」。
 * 用 `Assumptions.assumeTrue` 而不是 try-catch：跳过的理由会显示在报告里。
 */
@SpringBootTest
@ActiveProfiles("test")
class JwtServiceTest {

    @Autowired JwtService jwt;
    @Autowired RefreshTokenStore refresh;
    @Autowired StringRedisTemplate redis;

    /**
     * Redis 不可用就跳过。
     *
     * <p>本地只写代码、不起中间件时（很常见），这个类应当是「跳过」而不是
     * 「40 个红里的一个」—— 后者会淹没真正的失败。
     */
    @org.junit.jupiter.api.BeforeEach
    void requireRedis() {
        try {
            redis.opsForValue().get("healthcheck");
        } catch (RuntimeException e) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false,
                    "Redis 不可用，跳过：" + e.getMessage());
        }
    }

    @Test
    void a_valid_access_token_round_trips() {
        String t = jwt.issueAccess(42, "USER");
        var claims = jwt.parseAccess(t);
        assertThat(claims).isPresent();
        assertThat(claims.get().getSubject()).isEqualTo("42");
        assertThat(claims.get().get("role", String.class)).isEqualTo("USER");
    }

    @Test
    void a_tampered_token_is_rejected() {
        String t = jwt.issueAccess(42, "USER");
        // 改掉最后一个字符：签名必然不匹配
        String bad = t.substring(0, t.length() - 1) + (t.endsWith("A") ? "B" : "A");
        assertThat(jwt.parseAccess(bad)).isEmpty();
    }

    @Test
    void a_token_signed_with_another_key_is_rejected() {
        // 另一个密钥签出来的 token 不能过
        JwtService other = new JwtService("a-completely-different-secret-key-32bytes-min");
        String t = other.issueAccess(42, "USER");
        assertThat(jwt.parseAccess(t)).isEmpty();
    }

    @Test
    void a_short_secret_is_refused_at_startup() {
        // 弱密钥等于没有签名，必须在构造时就炸，而不是运行时才发现
        assertThatThrownBy(() -> new JwtService("tooshort"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("32");
    }

    @Test
    void a_refresh_token_is_not_usable_as_an_access_token() {
        // 这是 typ claim 存在的理由：refresh 有效期 7 天，
        // 若能当 access 用，等于顺手把它变成了长效凭据
        String rt = refresh.issue(7, "USER", Duration.ofDays(7));
        assertThat(jwt.parseAccess(rt)).isEmpty();
        refresh.revoke(rt);
    }

    @Test
    void a_refresh_token_can_only_be_consumed_once() {
        String rt = refresh.issue(8, "USER", Duration.ofMinutes(5));

        var first = refresh.consume(rt);
        assertThat(first).isPresent();
        assertThat(first.get().userId()).isEqualTo(8);

        // 第二次必须失败：用过即废是 refresh 安全性的基础
        assertThat(refresh.consume(rt)).isEmpty();
    }

    @Test
    void revoking_all_kills_every_token_of_that_user() {
        String a = refresh.issue(9, "USER", Duration.ofMinutes(5));
        String b = refresh.issue(9, "USER", Duration.ofMinutes(5));

        refresh.revokeAll(9);

        assertThat(refresh.consume(a)).isEmpty();
        assertThat(refresh.consume(b)).isEmpty();
    }

    @Test
    void an_unknown_token_is_empty_not_an_error() {
        assertThat(refresh.consume("definitely-not-a-real-token")).isEmpty();
    }
}
