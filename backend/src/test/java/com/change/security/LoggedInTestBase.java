package com.change.security;

import com.change.domain.AppUser;
import com.change.repo.AppUserRepo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 给「不关心用户是谁」的测试提供一个默认登录用户。
 *
 * ## 为什么需要它
 *
 * P1 之前服务层的查询是全局的，测试直接调就行。加了多用户隔离之后，
 * 服务层会调 {@link CurrentUser#requireId()}，**拿不到用户就抛异常**。
 * 原有 100 多处 service 调用会全部红，而它们测的是业务逻辑
 * （容量算得对不对、400 怎么提示），与「谁在调用」无关。
 *
 * ## 两种生效方式
 *
 * - **直接调 Service**：{@code @BeforeEach} 塞进 SecurityContextHolder 就够。
 * - **走 MockMvc**：不够。请求经过 {@code JwtAuthFilter}，它没看到 token 时
 *   不会保留已有上下文。这时候用 {@link #perform(MockMvc, MockHttpServletRequestBuilder)}
 *   —— 它替你加上 Authorization 头。
 */
public abstract class LoggedInTestBase {

    @Autowired private AppUserRepo users;
    @Autowired private JwtService jwt;

    /** 当前测试的登录用户。 */
    protected AppUser testUser;

    @BeforeEach
    void loginAsTestUser() {
        AppUser u = new AppUser();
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

    /** 给 MockMvc 请求用的 Bearer token（需要直接塞 header 时用）。 */
    protected String bearerToken() {
        return "Bearer " + jwt.issueAccess(testUser.id, testUser.role);
    }

    /**
     * 发一个**已带认证**的请求。
     *
     * <p>为什么要有这个包装：MockMvc 的 {@code perform()} 不会自动带 token，
     * 而每个测试手写 `.header("Authorization", bearerToken())` 既啰嗦又容易漏。
     * 漏了的表现是「这个接口需要登录」—— 一看就知道，但要改十几处。
     *
     * <p>用法：把 {@code mvc.perform(x)} 换成 {@code perform(mvc, x)}。
     */
    protected org.springframework.test.web.servlet.ResultActions perform(
            MockMvc mvc, MockHttpServletRequestBuilder builder) throws Exception {
        return mvc.perform(builder.header("Authorization", bearerToken()));
    }

    @AfterEach
    void logoutAfterTest() {
        SecurityContextHolder.clearContext();
    }
}
