package com.change.agent;

import com.change.domain.AppUser;
import com.change.repo.AppUserRepo;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 智能体流式对话的 WebSocket 端点（{@code /ws/agent?token=<accessToken>}）。
 *
 * <h2>协议（与前端 / 接口文档一致）</h2>
 *
 * 客户端发：
 * <ul>
 *   <li>{@code {"type":"chat","message":"...","sessionId":12,"imageDataUrl":"data:image/..."}}
 *       —— sessionId 省略表示新建会话（服务端在 start 事件里回传新 id）；</li>
 *   <li>{@code {"type":"stop","generationId":"..."}} —— 停止当前生成（已生成部分会保存）；</li>
 *   <li>{@code {"type":"ping"}} → {@code {"type":"pong"}}。</li>
 * </ul>
 *
 * 服务端推（逐条，同一连接可复用）：start / tool / tool_result / delta / done / error。
 * 具体字段见 {@link AgentChatService} 类注释。
 *
 * <h2>线程模型（这个类的主要复杂度）</h2>
 *
 * <ul>
 *   <li><b>读帧的线程</b>（容器线程）只做分发：chat 丢给 {@code agentTaskExecutor} 去跑，
 *       自己立刻返回——否则用户点「停止」的上行帧会排在一条 30 秒的生成后面，根本读不到。</li>
 *   <li><b>生成线程</b>（agent-N）跑 {@link AgentChatService#chat}：在那里设置 SecurityContext
 *       （工具/KbSearchService 靠它拿当前用户），结束后清掉——线程池里的线程会被复用，
 *       不清就会「串号」。</li>
 *   <li><b>每个连接一个 {@link ConcurrentWebSocketSessionDecorator}</b>：容器不保证
 *       WebSocketSession.sendMessage 并发安全，而工具事件/增量/完成可能来自不同时间点；
 *       包一层装饰器 + 自己的 sendLock，避免「TEXT_PARTIAL_WRITING」那类并发写异常。</li>
 *   <li><b>每条连接同一时刻只允许一条生成</b>：再发 chat 会收到 error（前端在发送态也不会发）。
 *       停止通过协作式标志：{@link Generation#cancelled} 置位 → 流式实现下次检查时收手。</li>
 * </ul>
 *
 * <h2>连接断了怎么办</h2>
 *
 * 连接关闭/传输错误时把当前生成的 cancelled 置位：模型流会尽快停，已生成的部分正文照常
 * 落库（{@link AgentChatService} 的停止语义）。不做「断线续传」——P5 的范围是刷新后能从
 * 历史里看到已保存的部分，而不是把正在流的那段接回来。
 */
@Component
public class ChatWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(ChatWebSocketHandler.class);

    /** 发送超时（毫秒）与缓冲上限：慢客户端不能无限阻塞生成线程。 */
    private static final int SEND_TIME_LIMIT_MS = 10_000;
    private static final int SEND_BUFFER_LIMIT = 256 * 1024;
    /**
     * 单条 chat 帧的字节上限。默认 Tomcat 的 WebSocket 文本缓冲只有 8 KB ——
     * 一张 1024px 的 JPEG 转 base64 就 150 KB，附件更是上 MB，所以必须同时调大
     * 容器缓冲（见 {@link AgentWebSocketConfig}）与这里的守卫。
     */
    public static final int MAX_CHAT_FRAME_BYTES = 12 * 1024 * 1024;

    private final AgentChatService chat;
    private final ObjectMapper json;
    private final AppUserRepo users;
    private final ThreadPoolTaskExecutor executor;

    /** sessionId（容器分配）→ 连接状态。 */
    private final Map<String, Connection> connections = new ConcurrentHashMap<>();

    public ChatWebSocketHandler(AgentChatService chat, ObjectMapper json, AppUserRepo users,
                                @Qualifier("agentTaskExecutor") ThreadPoolTaskExecutor executor) {
        this.chat = chat;
        this.json = json;
        this.users = users;
        this.executor = executor;
    }

    // ── 连接状态 ────────────────────────────────────────────────

    /** 一次生成。`cancelled` 是协作式取消标志（stop 帧 / 连接断开时置位）。 */
    private static final class Generation {
        final String id;
        final AtomicBoolean cancelled = new AtomicBoolean(false);

        Generation(String id) {
            this.id = id;
        }
    }

    private static final class Connection {
        /** 线程安全的发送包装。 */
        final WebSocketSession out;
        final long userId;
        final Object sendLock = new Object();
        /** 当前正在跑的生成；null = 空闲。 */
        volatile Generation active;

        Connection(WebSocketSession raw, long userId) {
            this.out = new ConcurrentWebSocketSessionDecorator(raw, SEND_TIME_LIMIT_MS, SEND_BUFFER_LIMIT);
            this.userId = userId;
        }
    }

    // ── WebSocket 生命周期 ──────────────────────────────────────

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        Object uid = session.getAttributes().get(AgentHandshakeInterceptor.ATTR_USER_ID);
        if (!(uid instanceof Long userId)) {
            // 理论上握手拦截器已经拦掉；这里再兜一层，绝不让「没有用户的连接」进来
            closeQuietly(session, CloseStatus.POLICY_VIOLATION);
            return;
        }
        // P8：默认 Tomcat 的 WebSocket 文本缓冲只有 8 KB，而 chat 帧里可能带图片/文件附件
        // （base64）。在这里把这一条连接的文本上限调到 24 MB，再交给服务端处理器；
        // 用会话级 API 而不是 ServletServerContainerFactoryBean，是因为测试里的 MockMvc
        // 没有真实的 ServerContainer，全局 bean 会让整个测试上下文起不来。
        try {
            session.setTextMessageSizeLimit(MAX_CHAT_FRAME_BYTES * 2);
            session.setBinaryMessageSizeLimit(1024 * 1024);
        } catch (RuntimeException e) {
            log.debug("调大 WebSocket 文本缓冲失败（容器不支持则忽略）：{}", e.getMessage());
        }
        connections.put(session.getId(), new Connection(session, userId));
        log.info("智能体 WebSocket 已连接：userId={}, session={}", userId, session.getId());
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        Connection conn = connections.get(session.getId());
        if (conn == null) {
            return;
        }
        if (message.getPayloadLength() > MAX_CHAT_FRAME_BYTES) {
            // 附件以 base64 随 chat 帧进来；超限时给一句可读的话，而不是让容器直接断开连接。
            sendEvent(conn, errorEvent("这条消息太大了（文件合计不能超过约 6 MB），请换小一点的文件", null));
            return;
        }
        JsonNode root;
        try {
            root = json.readTree(message.getPayload());
            if (root == null || !root.isObject()) {
                throw new IllegalArgumentException("not an object");
            }
        } catch (Exception e) {
            sendEvent(conn, errorEvent("消息不是合法的 JSON", null));
            return;
        }
        String type = root.path("type").asText("");
        switch (type) {
            case "ping" -> sendEvent(conn, event("pong"));
            case "stop" -> handleStop(conn, root);
            case "chat" -> handleChat(conn, root);
            default -> sendEvent(conn, errorEvent("不认识的指令：" + type, null));
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        Connection conn = connections.remove(session.getId());
        if (conn != null) {
            Generation g = conn.active;
            if (g != null) {
                // 连接都没了，再生成下去没人看：停掉（已生成部分由服务层落库保存）
                g.cancelled.set(true);
            }
            log.info("智能体 WebSocket 已关闭：userId={}, session={}, status={}",
                    conn.userId, session.getId(), status);
        }
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        log.debug("智能体 WebSocket 传输错误：session={}, error={}", session.getId(), exception.getMessage());
        Connection conn = connections.get(session.getId());
        if (conn != null && conn.active != null) {
            conn.active.cancelled.set(true);
        }
    }

    // ── 指令处理 ────────────────────────────────────────────────

    private void handleStop(Connection conn, JsonNode root) {
        String generationId = root.path("generationId").asText("");
        Generation g = conn.active;
        if (g != null && g.id.equals(generationId)) {
            g.cancelled.set(true);
        }
        // 找不到对应生成就忽略：可能已经结束，或前端重复发了 stop（幂等、不报错）
    }

    private void handleChat(Connection conn, JsonNode root) {
        String message = root.hasNonNull("message") && root.get("message").isTextual()
                ? root.get("message").asText() : "";
        String imageDataUrl = root.hasNonNull("imageDataUrl") && root.get("imageDataUrl").isTextual()
                ? root.get("imageDataUrl").asText() : null;
        boolean webSearch = root.path("webSearch").asBoolean(false);
        List<AgentAttachment> attachments = parseAttachments(root.get("attachments"));
        Long sessionId = null;
        JsonNode sidNode = root.get("sessionId");
        if (sidNode != null && !sidNode.isNull()) {
            if (!sidNode.isIntegralNumber()) {
                sendEvent(conn, errorEvent("sessionId 格式不对", null));
                return;
            }
            sessionId = sidNode.asLong();
        }
        if (conn.active != null) {
            // 上一条还在跑（包括已点停止但收尾未完成）：让前端等 done/error 再发
            sendEvent(conn, errorEvent("上一条还在生成中，请先停止或等它完成", null));
            return;
        }
        if (message.isBlank() && (imageDataUrl == null || imageDataUrl.isBlank())
                && (attachments == null || attachments.isEmpty())) {
            sendEvent(conn, errorEvent("说点什么，或者发张图片/文件", null));
            return;
        }
        Generation g = new Generation(UUID.randomUUID().toString());
        conn.active = g;
        final Long finalSessionId = sessionId;
        final List<AgentAttachment> finalAttachments = attachments == null ? List.of() : attachments;
        final boolean finalWebSearch = webSearch;
        try {
            executor.execute(() -> runGeneration(conn, g, finalSessionId, message, imageDataUrl,
                    finalWebSearch, finalAttachments));
        } catch (RejectedExecutionException e) {
            clearActive(conn, g);
            sendEvent(conn, errorEvent("当前对话太多了，请稍后再试", g.id));
        }
    }

    /** 在工作线程里跑一次生成；SecurityContext 只在这个线程/本次任务内有效。 */
    private void runGeneration(Connection conn, Generation g, Long sessionId, String message,
                               String imageDataUrl, boolean webSearch, List<AgentAttachment> attachments) {
        AppUser user = users.findById(conn.userId).orElse(null);
        if (user == null || !user.enabled) {
            clearActive(conn, g);
            sendEvent(conn, errorEvent("账号不存在或已被禁用，请重新登录", g.id));
            return;
        }
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null,
                        List.of(new SimpleGrantedAuthority("ROLE_" + user.role))));
        try {
            chat.chat(conn.userId, sessionId, message, imageDataUrl, webSearch, attachments, g.id,
                    new AgentChatService.Sink() {
                @Override
                public void send(Map<String, Object> event) {
                    Object t = event.get("type");
                    if ("done".equals(t) || "error".equals(t)) {
                        // 终态事件发出前先释放 active：前端收到 done 立刻发下一条时不会被
                        // 「上一条还在生成中」误拒（done 与 finally 之间有微秒级窗口）。
                        clearActive(conn, g);
                    }
                    ChatWebSocketHandler.this.sendEvent(conn, event);
                }

                @Override
                public boolean cancelled() {
                    return g.cancelled.get() || !conn.out.isOpen();
                }
            });
        } catch (Throwable t) {
            log.error("智能体生成失败（generationId={}）", g.id, t);
            clearActive(conn, g);
            sendEvent(conn, errorEvent("服务器内部错误，请稍后重试", g.id));
        } finally {
            SecurityContextHolder.clearContext();
            clearActive(conn, g);
        }
    }

    /**
     * 解析 chat 帧里的 {@code attachments}：{@code [{name, mime, dataUrl}, ...]}。
     * 形状不对的条目直接丢掉（服务层会按数量/大小/类型再校验一次）。
     */
    private static List<AgentAttachment> parseAttachments(JsonNode node) {
        if (node == null || !node.isArray() || node.isEmpty()) {
            return List.of();
        }
        List<AgentAttachment> out = new ArrayList<>();
        for (JsonNode n : node) {
            if (!n.isObject()) {
                continue;
            }
            String name = n.path("name").asText("");
            String mime = n.path("mime").asText("");
            String dataUrl = n.path("dataUrl").asText("");
            if (!name.isBlank() && !dataUrl.isBlank()) {
                out.add(new AgentAttachment(name, mime, dataUrl));
            }
        }
        return out;
    }

    private static void clearActive(Connection conn, Generation g) {
        if (conn.active == g) {
            conn.active = null;
        }
    }

    // ── 发送 / 事件小工具 ───────────────────────────────────────

    private void sendEvent(Connection conn, Map<String, Object> event) {
        try {
            String text = json.writeValueAsString(event);
            synchronized (conn.sendLock) {
                if (conn.out.isOpen()) {
                    conn.out.sendMessage(new TextMessage(text));
                }
            }
        } catch (Exception e) {
            // 发送失败多半是连接已断：取消生成，别让模型继续白跑
            log.debug("发送 WebSocket 事件失败（userId={}）：{}", conn.userId, e.getMessage());
            Generation g = conn.active;
            if (g != null) {
                g.cancelled.set(true);
            }
        }
    }

    private static Map<String, Object> event(String type) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        return m;
    }

    private static Map<String, Object> errorEvent(String message, String generationId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "error");
        m.put("message", message);
        if (generationId != null) {
            m.put("generationId", generationId);
        }
        return m;
    }

    private static void closeQuietly(WebSocketSession session, CloseStatus status) {
        try {
            session.close(status);
        } catch (Exception e) {
            log.debug("关闭 WebSocket 失败：{}", e.getMessage());
        }
    }
}
