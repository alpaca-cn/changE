package com.change.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;

/**
 * 签发与校验 access token。
 *
 * ## 为什么 access 不放 cookie
 *
 * access 跟着 `Authorization: Bearer` 走，前端要能读到它才能判断「该不该刷新」。
 * 放 cookie 会让每个请求都自动带上，反而更难控制。
 * refresh 则相反 —— 它只用来换 access，必须让 JS 读不到（防 XSS），所以进 httpOnly cookie。
 *
 * ## 为什么密钥必须是 32 字节以上
 *
 * HS256 的密钥短于 256 位时 jjwt 会直接抛 `WeakKeyException`。这是好事：
 * 一个弱密钥签出来的 token 等于没有签名。启动时用 {@code JWT_SECRET} 注入，
 * 缺省值只用于本地开发，**生产必须改**。
 */
@Component
public class JwtService {

    /** access 的有效期。30 分钟：够一次完整操作，短到被盗也不至于长期可用。 */
    public static final Duration ACCESS_TTL = Duration.ofMinutes(30);

    private final SecretKey key;

    public JwtService(@Value("${change.auth.jwt-secret}") String secret) {
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 32) {
            throw new IllegalStateException(
                    "change.auth.jwt-secret 至少需要 32 字节，当前 " + bytes.length
                            + "。生成方法：openssl rand -base64 48");
        }
        this.key = Keys.hmacShaKeyFor(bytes);
    }

    /**
     * 签一个 access token。
     *
     * @param userId 账号 id，放进 {@code sub}
     * @param role   角色，放进自定义 claim —— 鉴权时不必再查库
     */
    public String issueAccess(long userId, String role) {
        Instant now = Instant.now();
        return Jwts.builder()
                .subject(Long.toString(userId))
                .claim("role", role)
                // typ 让 access 与 refresh 不能互换使用：
                // 两种 token 都能签名，只靠有效期区分是不够的
                .claim("typ", "access")
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plus(ACCESS_TTL)))
                .signWith(key)
                .compact();
    }

    /**
     * 校验并解析。
     *
     * @return 解析成功时是 claims；签名不对、过期、或**不是 access 类型**时是 empty
     */
    public Optional<Claims> parseAccess(String token) {
        try {
            Claims c = Jwts.parser()
                    .verifyWith(key)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
            // typ 必须核对：否则一个 refresh（有效期 7 天）能当 access 用 7 天
            if (!"access".equals(c.get("typ", String.class))) {
                return Optional.empty();
            }
            return Optional.of(c);
        } catch (JwtException | IllegalArgumentException e) {
            // 过期、签名错、格式错都落这里。**不要区分**：对调用方都是「这个 token 不能用」，
            // 而把具体原因回给客户端等于给攻击者一份调试信息。
            return Optional.empty();
        }
    }
}
