package com.change.agent;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/**
 * 注册智能体 WebSocket 端点：{@code /ws/agent?token=<accessToken>}。
 *
 * <h2>为什么不用 SockJS / STOMP</h2>
 *
 * 只有「一收一发 JSON 帧」这一种交互，STOMP 的订阅/目的地模型是多余的；SockJS 的
 * 降级传输（xhr-streaming 等）在 Nginx 反代 + 现代浏览器下也用不上。裸 WebSocket
 * 最简单，也最容易在 Nginx 上配（Upgrade 头 + 长读超时，见 deploy/nginx.conf）。
 *
 * <h2>Origin 为什么要放开</h2>
 *
 * 同源部署（Nginx）时 Origin 就是站点自身；本地开发是 127.0.0.1:1420 经 Vite 代理到后端。
 * 鉴权靠握手 query 里的 access token（不是 cookie），所以跨站请求伪造不成立；
 * 这里用 patterns 放开端口/域名变化，避免换域名就得改配置。
 */
@Configuration
@EnableWebSocket
public class AgentWebSocketConfig implements WebSocketConfigurer {

    private final ChatWebSocketHandler handler;
    private final AgentHandshakeInterceptor handshakeInterceptor;

    public AgentWebSocketConfig(ChatWebSocketHandler handler,
                                AgentHandshakeInterceptor handshakeInterceptor) {
        this.handler = handler;
        this.handshakeInterceptor = handshakeInterceptor;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/ws/agent")
                .addInterceptors(handshakeInterceptor)
                .setAllowedOriginPatterns("*");
    }
}
