package com.change.web;

import com.change.domain.AppUser;
import com.change.security.AuthService;
import com.change.security.VerificationCodeStore;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 认证接口。
 *
 * ## refresh 走 httpOnly cookie
 *
 * access 回在 JSON 里（前端要读它），refresh 只放 `Set-Cookie`：
 * `HttpOnly` 让 JS 读不到（XSS 拿不走）、`SameSite=Strict` 挡住跨站提交。
 *
 * ## 为什么都是 POST
 *
 * 本来「发送验证码」可以是 POST、「查当前用户」用 GET。这里保持
 * 读用 GET、写用 POST 的常规，与现有代码一致。
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private static final String REFRESH_COOKIE = "refreshToken";

    private final AuthService auth;
    private final VerificationCodeStore codes;
    private final Mailer mailer;

    public AuthController(AuthService auth, VerificationCodeStore codes, Mailer mailer) {
        this.auth = auth;
        this.codes = codes;
        this.mailer = mailer;
    }

    // ── 请求体 ────────────────────────────────────────────────

    public record CodeRequest(@Email @NotBlank String email, String scene) {}

    public record RegisterRequest(
            @Email @NotBlank String email,
            @NotBlank @Size(min = 8, max = 72) String password,
            @NotBlank String code,
            String nickname) {}

    public record LoginRequest(@Email @NotBlank String email, @NotBlank String password, boolean rememberMe) {}

    public record ResetRequest(@Email @NotBlank String email, @NotBlank String code,
                               @NotBlank @Size(min = 8, max = 72) String newPassword) {}

    // ── 1. 发送验证码 ────────────────────────────────────────

    @PostMapping("/code")
    public ResponseEntity<Map<String, Object>> sendCode(@RequestBody CodeRequest req,
                                                        HttpServletRequest http) {
        String email = req.email().trim().toLowerCase();
        var result = codes.issue(email, clientIp(http));
        if (!result.ok()) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(Map.of("error", result.reason()));
        }
        // 真的发出去。发送失败要回滚验证码，否则用户拿不到码却被限流 60 秒。
        try {
            mailer.sendCode(email, codes.peek(email), req.scene() == null ? "register" : req.scene());
        } catch (RuntimeException e) {
            // 不把 SMTP 的原始错误回给客户端（可能含服务器地址），但要让人能看出是邮件问题
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(Map.of("error", "邮件发送失败，请稍后再试"));
        }
        return ResponseEntity.ok(Map.of("ok", true, "expiresInSeconds", 300));
    }

    // ── 2. 注册 ──────────────────────────────────────────────

    @PostMapping("/register")
    public ResponseEntity<?> register(@RequestBody RegisterRequest req) {
        try {
            AppUser u = auth.register(req.email(), req.password(), req.code(), req.nickname());
            return ResponseEntity.status(HttpStatus.CREATED).body(Map.of(
                    "userId", u.id,
                    "email", u.email,
                    "nickname", u.nickname == null ? "" : u.nickname));
        } catch (AuthService.ConflictException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    // ── 3. 登录 ──────────────────────────────────────────────

    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody LoginRequest req, HttpServletResponse res) {
        try {
            var s = auth.login(req.email(), req.password(), req.rememberMe());
            setRefreshCookie(res, s.refreshToken(), req.rememberMe());
            return ResponseEntity.ok(body(s));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", e.getMessage()));
        }
    }

    // ── 4. 刷新 ──────────────────────────────────────────────

    @PostMapping("/refresh")
    public ResponseEntity<?> refresh(HttpServletRequest req, HttpServletResponse res) {
        String token = readRefreshCookie(req);
        if (token == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "没有登录凭据"));
        }
        try {
            var s = auth.refresh(token);
            setRefreshCookie(res, s.refreshToken(), true);
            return ResponseEntity.ok(body(s));
        } catch (IllegalArgumentException e) {
            clearRefreshCookie(res);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", e.getMessage()));
        }
    }

    // ── 5. 登出 ──────────────────────────────────────────────

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(HttpServletRequest req, HttpServletResponse res) {
        auth.logout(readRefreshCookie(req));
        clearRefreshCookie(res);
        return ResponseEntity.noContent().build();
    }

    // ── 6. 当前用户 ──────────────────────────────────────────

    @GetMapping("/me")
    public ResponseEntity<?> me(@AuthenticationPrincipal AppUser user) {
        if (user == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "未登录"));
        }
        return ResponseEntity.ok(Map.of(
                "id", user.id,
                "email", user.email,
                "nickname", user.nickname == null ? "" : user.nickname,
                "role", user.role,
                "createdAt", user.createdAt == null ? "" : user.createdAt.toString()));
    }

    // ── 7. 重置密码 ──────────────────────────────────────────

    @PostMapping("/reset")
    public ResponseEntity<?> reset(@RequestBody ResetRequest req, HttpServletResponse res) {
        try {
            auth.resetPassword(req.email(), req.code(), req.newPassword());
            clearRefreshCookie(res);
            return ResponseEntity.noContent().build();
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    // ── 辅助 ──────────────────────────────────────────────────

    private static Map<String, Object> body(AuthService.Session s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("accessToken", s.accessToken());
        m.put("expiresIn", s.expiresInSeconds());
        m.put("user", Map.of(
                "id", s.user().id,
                "email", s.user().email,
                "nickname", s.user().nickname == null ? "" : s.user().nickname,
                "role", s.user().role));
        return m;
    }

    /**
     * 写 refresh cookie。
     *
     * <p>{@code Secure} 只在 HTTPS 下才有意义，而本地开发是 http —— 加上它
     * 浏览器会直接丢掉 cookie，表现为「登录成功但刷新不了」。所以按
     * {@code change.auth.cookie-secure} 决定，生产环境设成 true。
     */
    private void setRefreshCookie(HttpServletResponse res, String token, boolean rememberMe) {
        Cookie c = new Cookie(REFRESH_COOKIE, token);
        c.setHttpOnly(true);
        c.setSecure(cookieSecure);
        c.setPath("/api/auth");
        c.setMaxAge((int) (rememberMe ? 7 * 24 * 3600 : 24 * 3600));
        res.addCookie(c);
    }

    private void clearRefreshCookie(HttpServletResponse res) {
        Cookie c = new Cookie(REFRESH_COOKIE, "");
        c.setHttpOnly(true);
        c.setSecure(cookieSecure);
        c.setPath("/api/auth");
        c.setMaxAge(0);
        res.addCookie(c);
    }

    private static String readRefreshCookie(HttpServletRequest req) {
        Cookie[] cs = req.getCookies();
        if (cs == null) return null;
        for (Cookie c : cs) {
            if (REFRESH_COOKIE.equals(c.getName()) && !c.getValue().isBlank()) {
                return c.getValue();
            }
        }
        return null;
    }

    private static String clientIp(HttpServletRequest req) {
        String xff = req.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            // 只取第一个：代理链上后面的是内网地址
            return xff.split(",")[0].trim();
        }
        return req.getRemoteAddr();
    }

    @org.springframework.beans.factory.annotation.Value("${change.auth.cookie-secure:false}")
    private boolean cookieSecure;
}
