package com.change.agent;

import org.springframework.context.annotation.Configuration;
import org.springframework.boot.web.servlet.ServletListenerRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;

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

    /**
     * 调大 WebSocket 容器的文本消息缓冲。
     *
     * <p>默认 Tomcat 的 WebSocket 文本缓冲只有 8 KB，而 P8 起 chat 帧里可能带图片/文件的
     * base64 附件（单张压过的图片约 150~400 KB，文档上限 5 MB）。不调的话容器会在帧到达
     * 处理器之前就以 1009（message too big）断掉连接，前端只能看到「断线」。
     * 这里用 ServletContextListener 在容器启动后直接改 {@code ServerContainer} 的默认值，
     * 而不是声明 {@code ServletServerContainerFactoryBean}——后者在 MockMvc 测试上下文里
     * 没有真实的 ServerContainer，会让整个测试上下文起不来。测试环境不会启动 Servlet 容器，
     * 这段 listener 不会执行，WebSocket 帧大小由 {@code ChatWebSocketHandler} 的守卫与测试单独覆盖。
     */
    @Bean
    public ServletListenerRegistrationBean<ServletContextListener> webSocketBufferListener() {
        ServletContextListener listener = new ServletContextListener() {
            @Override
            public void contextInitialized(ServletContextEvent sce) {
                Object container = sce.getServletContext()
                        .getAttribute("jakarta.websocket.server.ServerContainer");
                if (container instanceof jakarta.websocket.server.ServerContainer sc) {
                    sc.setDefaultMaxTextMessageBufferSize(
                            ChatWebSocketHandler.MAX_CHAT_FRAME_BYTES * 2);
                    sc.setDefaultMaxBinaryMessageBufferSize(1024 * 1024);
                    sc.setDefaultMaxSessionIdleTimeout(30 * 60 * 1000L);
                }
            }
        };
        return new ServletListenerRegistrationBean<>(listener);
    }
}
