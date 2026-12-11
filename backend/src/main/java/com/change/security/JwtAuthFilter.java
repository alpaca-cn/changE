package com.change.security;

import com.change.domain.AppUser;
import com.change.repo.AppUserRepo;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import io.jsonwebtoken.Claims;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * 把 {@code Authorization: Bearer <access>} 翻译成 Spring Security 的认证态。
 *
 * <p><b>没有 token 也放行。</b>这里不负责拒绝 —— 哪些路径必须登录由
 * {@link SecurityConfig} 的规则决定。过滤器只管「如果有合法 token，就说明是谁」，
 * 这样公开接口（登录、注册）与私有接口共用同一条过滤链。
 */
@Component
public class JwtAuthFilter extends OncePerRequestFilter {

    private final JwtService jwt;
    private final AppUserRepo users;

    public JwtAuthFilter(JwtService jwt, AppUserRepo users) {
        this.jwt = jwt;
        this.users = users;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String header = req.getHeader("Authorization");
        if (header != null && header.startsWith("Bearer ")) {
            String token = header.substring(7).trim();
            Optional<Claims> claims = jwt.parseAccess(token);
            if (claims.isPresent()) {
                long userId = Long.parseLong(claims.get().getSubject());
                // 查一次库：token 里虽然带了 role，但**禁用账号必须立刻失效**，
                // 而 access 有 30 分钟有效期，光靠 token 内容会让「刚被禁用的人
                // 还能用半小时」。这一次查询换来的是即时生效。
                Optional<AppUser> u = users.findById(userId);
                if (u.isPresent() && u.get().enabled) {
                    var auth = new UsernamePasswordAuthenticationToken(
                            u.get(), null,
                            List.of(new SimpleGrantedAuthority("ROLE_" + u.get().role)));
                    SecurityContextHolder.getContext().setAuthentication(auth);
                }
            }
        }
        chain.doFilter(req, res);
    }
}
