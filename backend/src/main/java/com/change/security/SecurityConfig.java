package com.change.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

/**
 * 安全策略。
 *
 * ## 无状态
 *
 * 不用 session（`STATELESS`）：认证完全靠 access token。
 * 这让服务端可以无脑横向扩容，也让「踢人」有了明确语义（删 refresh 即可）。
 *
 * ## 哪些路径公开
 *
 * 只有 `/api/auth/**` 与健康检查。**其余全部要登录** —— 白名单是该短不该长：
 * 漏掉一个 401 会立刻在测试里暴露，而漏掉一个放行不会有任何提示。
 */
@Configuration
public class SecurityConfig {

    @Bean
    public PasswordEncoder passwordEncoder() {
        // BCrypt 强度 10：默认值，单次约 60ms。调到 12 会让登录慢到 240ms，
        // 而这个项目不是高价值目标，10 够用。
        return new BCryptPasswordEncoder(10);
    }

    /**
     * 是否放开全部鉴权。
     *
     * <p><b>只用于测试</b>，默认 false。测试 profile 在 `application-test.yml` 里
     * 把它设成 true —— 既有 72 个接口测试的断言都是业务逻辑，与「谁在调用」无关，
     * 为了通过鉴权给每个测试塞 token 只会让它们更难读。
     *
     * <p>鉴权本身由认证测试专门验证，不是「测试里关掉安全」。
     */
    @org.springframework.beans.factory.annotation.Value("${change.auth.open-all:false}")
    private boolean openAll;

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http, JwtAuthFilter jwtFilter) throws Exception {
        if (openAll) {
            http.csrf(AbstractHttpConfigurer::disable)
                    .cors(AbstractHttpConfigurer::disable)
                    .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                    .authorizeHttpRequests(a -> a.anyRequest().permitAll())
                    .addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class);
            return http.build();
        }
        http
                .csrf(AbstractHttpConfigurer::disable)   // 无 cookie 会话，CSRF 不适用
                .cors(AbstractHttpConfigurer::disable)   // 同源部署（Nginx 反代），不需要 CORS
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a
                        .requestMatchers("/api/auth/**").permitAll()
                        // `/error` 必须放行：Spring 的异常会 forward 到 /error 再写响应体。
                        // 不放行时 error dispatch 会再走一遍鉴权（无状态请求在这里已经没有
                        // 认证态）→ 任何未处理异常都被改写成 **401 空正文**，把 500 的真实
                        // 原因吞掉（2026-12-17 真机验证踩到：Redis 挂了，登录接口回 401）。
                        .requestMatchers("/api/health", "/actuator/**", "/error").permitAll()
                        // WebSocket 握手走查询串 token（浏览器 WS 不能带 Authorization 头），
                        // 由 AgentHandshakeInterceptor 校验，不能在这里被 HTTP 鉴权先挡成 401。
                        .requestMatchers("/ws/**").permitAll()
                        // 知识库检索的公共部分也要登录：检索结果按 user_id 过滤，
                        // 匿名请求拿不到任何有意义的东西
                        .anyRequest().authenticated())
                // 未登录时回 401 而不是 302 跳登录页：这是 JSON API，不是表单应用
                .exceptionHandling(e -> e.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                .addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }
}
