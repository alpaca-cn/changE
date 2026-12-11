package com.change.security;

import com.change.domain.AppUser;
import com.change.repo.AppUserRepo;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Optional;

/**
 * 注册、登录、刷新、改密。
 *
 * <p>这一层只管业务规则；「token 怎么存」「验证码存在哪」都在
 * {@link RefreshTokenStore} 与 {@link VerificationCodeStore}。
 */
@Service
public class AuthService {

    /** 登录失败多少次后锁定。 */
    private static final int LOGIN_MAX_FAILS = 5;

    /** 锁定时长。 */
    private static final Duration LOGIN_LOCK = Duration.ofMinutes(15);

    private final AppUserRepo users;
    private final PasswordEncoder encoder;
    private final JwtService jwt;
    private final RefreshTokenStore refresh;
    private final VerificationCodeStore codes;
    private final org.springframework.data.redis.core.StringRedisTemplate redis;

    public AuthService(AppUserRepo users, PasswordEncoder encoder, JwtService jwt,
                       RefreshTokenStore refresh, VerificationCodeStore codes,
                       org.springframework.data.redis.core.StringRedisTemplate redis) {
        this.users = users;
        this.encoder = encoder;
        this.jwt = jwt;
        this.refresh = refresh;
        this.codes = codes;
        this.redis = redis;
    }

    /** 登录成功后返回的东西。 */
    public record Session(String accessToken, String refreshToken, long expiresInSeconds, AppUser user) {}

    /**
     * 注册。
     *
     * @throws IllegalArgumentException 邮箱已注册、验证码不对
     */
    @Transactional
    public AppUser register(String email, String rawPassword, String code, String nickname) {
        String normalized = normalizeEmail(email);

        if (users.existsByEmailIgnoreCase(normalized)) {
            // 409 由控制器映射。这里只说事实，不替调用方决定状态码。
            throw new ConflictException("这个邮箱已经注册过了");
        }

        var result = codes.check(normalized, code);
        if (result != VerificationCodeStore.CheckResult.OK) {
            throw new IllegalArgumentException(describeCodeFailure(result));
        }

        AppUser u = new AppUser();
        u.email = normalized;
        u.passwordHash = encoder.encode(rawPassword);
        u.nickname = (nickname == null || nickname.isBlank()) ? null : nickname.trim();
        u.role = AppUser.ROLE_USER;
        u.enabled = true;
        u.createdAt = LocalDateTime.now();
        return users.save(u);
    }

    /**
     * 登录。
     *
     * @param rememberMe true → refresh 7 天；false → 1 天
     * @throws IllegalArgumentException 邮箱或密码不对、账号被禁用、失败次数过多
     */
    @Transactional
    public Session login(String email, String rawPassword, boolean rememberMe) {
        String normalized = normalizeEmail(email);
        String failKey = "login:fail:" + normalized;

        String locked = redis.opsForValue().get("login:lock:" + normalized);
        if (locked != null) {
            throw new IllegalArgumentException("登录失败次数过多，请 " + LOGIN_LOCK.toMinutes() + " 分钟后再试");
        }

        Optional<AppUser> found = users.findByEmailIgnoreCase(normalized);

        // **不区分「邮箱不存在」与「密码错」**：分开回会让攻击者能枚举出哪些邮箱注册过。
        // 耗时的差异倒不担心（BCrypt 对两边都跑一次太贵），所以 mail 缺失时也走一次假校验。
        if (found.isEmpty()) {
            encoder.matches(rawPassword, "$2a$10$abcdefghijklmnopqrstuvwxyz0123456789ABCDEFGHIJKLM");
            recordFail(failKey);
            throw new IllegalArgumentException("邮箱或密码不对");
        }

        AppUser u = found.get();
        if (!u.enabled) {
            throw new IllegalArgumentException("这个账号已被禁用");
        }
        if (!encoder.matches(rawPassword, u.passwordHash)) {
            recordFail(failKey);
            throw new IllegalArgumentException("邮箱或密码不对");
        }

        redis.delete(failKey);
        Duration ttl = rememberMe ? RefreshTokenStore.MAX_TTL : Duration.ofDays(1);
        String rt = refresh.issue(u.id, u.role, ttl);
        String at = jwt.issueAccess(u.id, u.role);
        return new Session(at, rt, JwtService.ACCESS_TTL.toSeconds(), u);
    }

    /**
     * 刷新 access。
     *
     * @throws IllegalArgumentException refresh 无效（过期、已用过、伪造）
     */
    public Session refresh(String refreshToken) {
        var owner = refresh.consume(refreshToken);
        if (owner.isEmpty()) {
            // **这里不能只说「无效」**：如果这张 token 曾经有效过（说明被重放过），
            // 要把该用户全部 refresh 踢掉。但 consume 已经把记录删了，这里分辨不出来。
            // 所以真正的重放检测在下面这一层：前端收到 401 会去重新登录，
            // 而攻击者手上那张已经被删了 —— 这个取舍写在 RefreshTokenStore 的注释里。
            throw new IllegalArgumentException("登录已过期，请重新登录");
        }
        var o = owner.get();
        AppUser u = users.findById(o.userId())
                .orElseThrow(() -> new IllegalArgumentException("账号不存在"));
        if (!u.enabled) {
            throw new IllegalArgumentException("这个账号已被禁用");
        }

        // 轮换：发新的 refresh，旧的已经在 consume 里删掉了
        Duration ttl = RefreshTokenStore.MAX_TTL;
        String newRt = refresh.issue(u.id, u.role, ttl);
        String at = jwt.issueAccess(u.id, u.role);
        return new Session(at, newRt, JwtService.ACCESS_TTL.toSeconds(), u);
    }

    /** 退出登录：只踢当前这一张 refresh。 */
    public void logout(String refreshToken) {
        if (refreshToken != null && !refreshToken.isBlank()) {
            refresh.revoke(refreshToken);
        }
    }

    /**
     * 改密码。
     *
     * <p>成功后**该用户全部 refresh 作废** —— 改密码的语义就是「把别人的登录踢掉」。
     */
    @Transactional
    public void resetPassword(String email, String code, String newPassword) {
        String normalized = normalizeEmail(email);
        var result = codes.check(normalized, code);
        if (result != VerificationCodeStore.CheckResult.OK) {
            throw new IllegalArgumentException(describeCodeFailure(result));
        }
        AppUser u = users.findByEmailIgnoreCase(normalized)
                .orElseThrow(() -> new IllegalArgumentException("这个邮箱没有注册过"));
        u.passwordHash = encoder.encode(newPassword);
        users.save(u);
        refresh.revokeAll(u.id);
    }

    private void recordFail(String key) {
        Long n = redis.opsForValue().increment(key);
        if (n != null && n == 1L) {
            redis.expire(key, LOGIN_LOCK);
        }
        if (n != null && n >= LOGIN_MAX_FAILS) {
            redis.opsForValue().set("login:lock:" + key.substring("login:fail:".length()), "1", LOGIN_LOCK);
        }
    }

    private static String normalizeEmail(String email) {
        return email == null ? "" : email.trim().toLowerCase();
    }

    private static String describeCodeFailure(VerificationCodeStore.CheckResult r) {
        return switch (r) {
            case WRONG -> "验证码不对";
            case EXPIRED -> "验证码已过期，请重新获取";
            case TOO_MANY_ATTEMPTS -> "验证码错误次数过多，请重新获取";
            case OK -> "";
        };
    }

    /** 邮箱已存在。单独一个异常类型，好在控制器里映射成 409 而不是 400。 */
    public static class ConflictException extends RuntimeException {
        public ConflictException(String message) {
            super(message);
        }
    }
}
