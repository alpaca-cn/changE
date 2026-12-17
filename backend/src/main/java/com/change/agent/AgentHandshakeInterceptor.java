package com.change.agent;

import com.change.domain.AppUser;
import com.change.repo.AppUserRepo;
import com.change.security.JwtService;
import io.jsonwebtoken.Claims;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;

/**
 * WebSocket 握手鉴权：从查询串取 {@code ?token=<accessToken>} 并校验。
 *
 * <h2>为什么 token 放 query 而不是 Authorization 头</h2>
 *
 * 浏览器的 WebSocket 构造器**不能自定义请求头**（没有 `headers` 选项）。放 query 是
 * 业界通行做法；代价是 token 可能进 Nginx access log——我们的 access log 默认格式会带
 * 查询串吗？Nginx 默认 `$request` 会带；生产环境可关 access_log 或脱敏（见部署文档）。
 * 另一个选择是 cookie：但 access token 刻意放内存、不进 cookie（防 XSS），所以只能 query。
 *
 * <h2>校验什么</h2>
 *
 * <ul>
 *   <li>{@link JwtService#parseAccess}：签名、过期、{@code typ=access}（refresh 冒充不了）；</li>
 *   <li>查库确认账号存在且 {@code enabled}——被禁用的账号不能开新连接（与 {@code JwtAuthFilter} 一致）。</li>
 * </ul>
 *
 * <p>握手失败返回 401，不建立连接。消息级的二次校验在 {@link ChatWebSocketHandler}：
 * 连接建立后账号可能被禁用/登出（access 短命，但 30 分钟内仍有效）。
 */
@Component
public class AgentHandshakeInterceptor implements HandshakeInterceptor {

    private static final Logger log = LoggerFactory.getLogger(AgentHandshakeInterceptor.class);

    /** 握手成功后放进 WebSocketSession attributes 的用户 id 键。 */
    public static final String ATTR_USER_ID = "changeUserId";

    private final JwtService jwt;
    private final AppUserRepo users;

    public AgentHandshakeInterceptor(JwtService jwt, AppUserRepo users) {
        this.jwt = jwt;
        this.users = users;
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
        String token = tokenFromQuery(request);
        if (token == null || token.isBlank()) {
            reject(response);
            return false;
        }
        Optional<Claims> claims = jwt.parseAccess(token);
        if (claims.isEmpty()) {
            reject(response);
            return false;
        }
        long userId;
        try {
            userId = Long.parseLong(claims.get().getSubject());
        } catch (RuntimeException e) {
            reject(response);
            return false;
        }
        Optional<AppUser> user = users.findById(userId);
        if (user.isEmpty() || !user.get().enabled) {
            reject(response);
            return false;
        }
        attributes.put(ATTR_USER_ID, user.get().id);
        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {
        // 无需处理
    }

    private static void reject(ServerHttpResponse response) {
        try {
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
        } catch (RuntimeException e) {
            log.debug("设置握手响应状态失败：{}", e.getMessage());
        }
    }

    /**
     * 从查询串取 token。不做完整 query 解析（没有表单语义，只要 token 一个参数）；
     * 手写而不是 `getURI().getQuery()` 直接拆，是因为 token 可能被客户端做了 URL 编码。
     */
    static String tokenFromQuery(ServerHttpRequest request) {
        String query = null;
        if (request instanceof ServletServerHttpRequest servlet) {
            query = servlet.getServletRequest().getQueryString();
        }
        if (query == null && request.getURI() != null) {
            query = request.getURI().getRawQuery();
        }
        if (query == null || query.isEmpty()) {
            return null;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String name = pair.substring(0, eq);
            if ("token".equals(name)) {
                try {
                    return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                } catch (IllegalArgumentException e) {
                    return null;
                }
            }
        }
        return null;
    }
}
