package com.change.security;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/**
 * refresh token 的存取（Redis）。
 *
 * ## 为什么 refresh 不用 JWT
 *
 * JWT 是**自证**的：签发后服务端记不住它，所以「提前作废某个 token」做不到。
 * 而 refresh 的生命周期是 7 天，这期间一定会遇到「要能立刻踢掉」的场景
 * （用户点退出、密码被改、token 被盗）。所以 refresh 必须**服务端可撤销**。
 *
 * 这里用一个 32 字节的随机串当 key，Redis 里存 `userId:role`，值带 TTL。
 * 校验就是一次 Redis GET —— 比验签还便宜，而且天然支持「用过即废」。
 *
 * ## 轮换（rotation）
 *
 * 每次刷新都把旧的删掉、发一个新的。所以每个 refresh 只能用一次。
 *
 * 若有人拿一个**已经用过**的 refresh 来换 —— 说明它泄漏过（真主人用过一个，
 * 攻击者手上是另一个副本）。这时立刻把该用户的**全部** refresh 作废，
 * 让双方都掉线，真主人重新登录就安全了。
 * 「用过即废」本身挡不住这种情况：攻击者先换到新的，真主人后来用旧的才会被发现。
 */
@Component
public class RefreshTokenStore {

    /** 最多 7 天（勾了「记住我」）。不勾时由调用方传 1 天。 */
    public static final Duration MAX_TTL = Duration.ofDays(7);

    private final StringRedisTemplate redis;

    public RefreshTokenStore(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** 一张 refresh 的归属。 */
    public record Owner(long userId, String role) {}

    /** 新签一张 refresh，返回随机串。 */
    public String issue(long userId, String role, Duration ttl) {
        String token = UUID.randomUUID().toString().replace("-", "")
                + UUID.randomUUID().toString().replace("-", "");
        redis.opsForValue().set(key(token), userId + ":" + role, ttl);
        // 记一份「这个用户当前有哪些 token」，踢人时要能一次全清
        redis.opsForSet().add(userSet(userId), token);
        redis.expire(userSet(userId), MAX_TTL);
        return token;
    }

    /**
     * 取一张 refresh 并**立刻作废**它。
     *
     * <p>读与删不是原子的：并发刷新时可能两个请求都读到。这里的取舍是：
     * 宁可让并发的那一次失败（前端重试即可），也不要让旧 token 有机会被用第二次。
     * 真要原子化得上 Lua 脚本，对一个个人项目不值得。
     *
     * @return 有效时是 owner；过期或已被用过时是 empty
     */
    public Optional<Owner> consume(String token) {
        String key = key(token);
        String v = redis.opsForValue().get(key);
        if (v == null) {
            return Optional.empty();
        }
        redis.delete(key);
        int sep = v.indexOf(':');
        if (sep < 0) {
            return Optional.empty();
        }
        long uid = Long.parseLong(v.substring(0, sep));
        String role = v.substring(sep + 1);
        redis.opsForSet().remove(userSet(uid), token);
        return Optional.of(new Owner(uid, role));
    }

    /**
     * 踢掉某个用户的全部 refresh。
     *
     * <p>用于：退出登录（只踢当前这张，用 {@link #revoke}）、改密码、
     * 检测到 token 重放（见类注释）。
     */
    public void revokeAll(long userId) {
        var set = redis.opsForSet().members(userSet(userId));
        if (set != null && !set.isEmpty()) {
            set.forEach(t -> redis.delete(key(t)));
        }
        redis.delete(userSet(userId));
    }

    /** 踢掉指定的一张。退出登录用。 */
    public void revoke(String token) {
        String v = redis.opsForValue().get(key(token));
        redis.delete(key(token));
        if (v != null) {
            int sep = v.indexOf(':');
            if (sep > 0) {
                redis.opsForSet().remove(userSet(Long.parseLong(v.substring(0, sep))), token);
            }
        }
    }

    private static String key(String token) {
        return "refresh:" + token;
    }

    private static String userSet(long userId) {
        return "refresh:user:" + userId;
    }
}
