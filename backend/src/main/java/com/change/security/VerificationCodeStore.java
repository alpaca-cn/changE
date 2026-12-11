package com.change.security;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.time.Duration;

/**
 * 邮箱验证码。
 *
 * ## 三个必须的道闸
 *
 * 1. **同一邮箱 60 秒只能发一次** —— 否则被人拿去刷别人的邮箱
 * 2. **同一 IP 每小时 10 次** —— 否则换邮箱就能刷爆短信/邮件额度
 * 3. **验证码只能验 5 次，错了就废** —— 6 位数字有 100 万种，
 *    不限次数的暴力枚举在几分钟内就能命中
 *
 * 第 3 条尤其容易漏：只给验证码加 TTL 不限制尝试次数，等于给了 5 分钟的爆破窗口。
 */
@Component
public class VerificationCodeStore {

    /** 验证码有效期。5 分钟：够用户切到邮箱再回来，短到泄漏也不久可用。 */
    private static final Duration TTL = Duration.ofMinutes(5);

    /** 同一邮箱的最短发送间隔。 */
    private static final Duration RESEND_GAP = Duration.ofSeconds(60);

    /** 同一 IP 每小时的发送上限。 */
    private static final int IP_HOURLY_LIMIT = 10;

    /** 一个验证码允许验几次。用完即废。 */
    private static final int MAX_ATTEMPTS = 5;

    private final StringRedisTemplate redis;
    private final SecureRandom random = new SecureRandom();

    public VerificationCodeStore(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * 发送结果。失败时带一句能直接显示给用户的话。
     *
     * <p>工厂方法叫 {@code success()} 而不是 {@code ok()}：record 自动生成的访问器
     * 已经占了 {@code ok()} 这个名字，同名静态方法在 Java 里是编译错误。
     */
    public record SendResult(boolean ok, String reason) {
        public static SendResult success() {
            return new SendResult(true, null);
        }

        public static SendResult fail(String reason) {
            return new SendResult(false, reason);
        }
    }

    /** 校验结果。 */
    public enum CheckResult { OK, WRONG, EXPIRED, TOO_MANY_ATTEMPTS }

    /**
     * 生成并暂存一个验证码。
     *
     * <p>调用方拿到 {@code code} 后负责真的发出去 —— 这一层不碰 SMTP，
     * 这样测限流时不用搭邮件桩。
     */
    public SendResult issue(String email, String ip) {
        String emailKey = "vcode:" + email.toLowerCase();

        // 1. 重发间隔
        if (Boolean.TRUE.equals(redis.hasKey(emailKey))) {
            return SendResult.fail("验证码已发送，请 " + RESEND_GAP.toSeconds() + " 秒后再试");
        }

        // 2. 同一 IP 的每小时配额
        if (ip != null && !ip.isBlank()) {
            String ipKey = "vcode:ip:" + ip;
            Long n = redis.opsForValue().increment(ipKey);
            if (n != null && n == 1L) {
                redis.expire(ipKey, Duration.ofHours(1));
            }
            if (n != null && n > IP_HOURLY_LIMIT) {
                return SendResult.fail("这个网络今天发得太多了，请稍后再试");
            }
        }

        String code = String.format("%06d", random.nextInt(1_000_000));
        // 值与尝试次数一起存：用 hash 能一次取回两样，少一次往返
        redis.opsForHash().put(emailKey, "code", code);
        redis.opsForHash().put(emailKey, "tries", "0");
        redis.expire(emailKey, TTL);
        return SendResult.success();
    }

    /** 取出刚生成的验证码（只在发送用；绝不回给客户端）。 */
    public String peek(String email) {
        Object v = redis.opsForHash().get("vcode:" + email.toLowerCase(), "code");
        return v == null ? null : v.toString();
    }

    public CheckResult check(String email, String code) {
        String key = "vcode:" + email.toLowerCase();
        var h = redis.opsForHash().entries(key);
        if (h.isEmpty()) {
            return CheckResult.EXPIRED;
        }

        int tries = Integer.parseInt(String.valueOf(h.getOrDefault("tries", "0")));
        if (tries >= MAX_ATTEMPTS) {
            redis.delete(key);
            return CheckResult.TOO_MANY_ATTEMPTS;
        }

        Object stored = h.get("code");
        if (stored == null || !stored.toString().equals(code)) {
            redis.opsForHash().put(key, "tries", String.valueOf(tries + 1));
            return CheckResult.WRONG;
        }

        // 验对了立刻删：一个验证码只能用一次
        redis.delete(key);
        return CheckResult.OK;
    }
}
