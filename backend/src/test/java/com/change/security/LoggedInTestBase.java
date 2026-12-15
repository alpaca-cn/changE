package com.change.security;

import com.change.domain.AppUser;
import com.change.repo.AppUserRepo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 给「不关心用户是谁」的测试提供一个默认登录用户。
 *
 * ## 为什么需要它
 *
 * P1 之前，服务层的查询是全局的，测试直接调就行。加了多用户隔离之后，
 * 服务层会调 {@link CurrentUser#requireId()}，**拿不到用户就抛异常**。
 *
 * 于是原有 111 处 service 调用会全部红 —— 而它们测的是业务逻辑
 * （容量算得对不对、400 怎么提示），与「谁在调用」无关。
 *
 * 所以给它们一个默认用户：继承这个基类就有登录态，业务断言一行都不用改。
 * 真正的隔离由 {@code UserIsolationTest} 用**两个用户**来回验证。
 *
 * ## 用继承而不是 @BeforeEach 复制粘贴
 *
 * 十几处重复的「新建用户 + 塞进 SecurityContext」是纯噪音，
 * 而且每处都可能写错（比如忘了 clear 导致串号）。
 */
public abstract class LoggedInTestBase {

    @Autowired private AppUserRepo users;

    /** 当前测试的登录用户。子类要拿 id 时可以用。 */
    protected AppUser testUser;

    @BeforeEach
    void loginAsTestUser() {
        AppUser u = new AppUser();
        // 每个测试一个独立邮箱：同一个库文件里连着跑也不会撞唯一索引
        u.email = "test-" + System.nanoTime() + "@test.local";
        u.passwordHash = "$2a$10$notarealhashnotarealhashnotarealhashnotarealhashnotareal";
        u.role = AppUser.ROLE_USER;
        u.enabled = true;
        u.createdAt = LocalDateTime.now();
        testUser = users.save(u);

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        testUser, null,
                        List.of(new SimpleGrantedAuthority("ROLE_" + testUser.role))));
    }

    @AfterEach
    void logoutAfterTest() {
        // SecurityContext 是 ThreadLocal：不清会漏到下一个用例
        SecurityContextHolder.clearContext();
    }
}
