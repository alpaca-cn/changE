package com.change.security;

import com.change.domain.AppUser;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * 当前请求的登录用户。
 *
 * ## 为什么用 SecurityContext 而不是 ThreadLocal
 *
 * 本来想自己维护一个 `ThreadLocal<Long> userId`，但 Spring Security 已经有了：
 * {@code JwtAuthFilter} 认证成功时把 {@code AppUser} 放进 SecurityContext，
 * 而 SecurityContext 本身就是 ThreadLocal 且由框架负责清理。
 * 自己再搞一个 ThreadLocal 只会多一处「忘了 clear 就串号」的风险。
 *
 * ## 为什么服务层从上下文取，而不是给每个方法加 userId 参数
 *
 * 79 个公开方法、111 处测试调用。逐个加参数意味着全部测试都要改，
 * 而**改动量大的重构最容易掩盖真实的错误**——测试改错了，看起来还是绿的。
 *
 * 但代价必须说清楚：**「取不到用户」这件事在编译期看不出来**。
 * 所以防线放在两处：
 * 1. {@link #requireId()} 在取不到时直接抛异常，而不是返回 null 让查询退化成「查全部」
 * 2. 越权集成测试（`AuthIsolationTest`）用两个账号互相访问来验证
 */
public final class CurrentUser {

    private CurrentUser() {}

    /**
     * 当前登录用户；未登录时是 empty。
     *
     * <p>**匿名请求也会走到这里**（比如登录接口），所以必须能返回 empty。
     */
    public static java.util.Optional<AppUser> find() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) {
            return java.util.Optional.empty();
        }
        Object principal = auth.getPrincipal();
        return principal instanceof AppUser u ? java.util.Optional.of(u) : java.util.Optional.empty();
    }

    /** 当前用户 id；未登录时是 null。 */
    public static Long idOrNull() {
        return find().map(u -> u.id).orElse(null);
    }

    /**
     * 当前用户 id，**未登录时抛异常**。
     *
     * <p>所有「只有本人能看」的查询都该用这个：拿不到用户时宁可报错，
     * 也绝不退化成不带 user_id 条件的查询——那会返回**所有人的数据**，
     * 而调用方还以为一切正常。
     */
    public static long requireId() {
        return find()
                .map(u -> u.id)
                .orElseThrow(() -> new IllegalStateException("这个接口需要登录，但当前没有登录用户"));
    }

    /** 当前用户是不是管理员。 */
    public static boolean isAdmin() {
        return find().map(AppUser::isAdmin).orElse(false);
    }
}
