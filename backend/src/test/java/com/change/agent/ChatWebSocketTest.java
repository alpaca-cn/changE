package com.change.agent;

import com.change.agent.LlmClient.ToolCall;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * WebSocket 端点（{@code /ws/agent}）的端到端测试：真 Tomcat 端口 + 真 WebSocket 客户端。
 *
 * <h2>为什么值得起真端口</h2>
 *
 * {@code AgentChatServiceTest} 验证的是编排逻辑；但 WebSocket 这一层还有几件只有真连接才
 * 验得到的事：
 * <ul>
 *   <li>握手：{@code /ws/**} 在 SecurityConfig 里放行、由 {@code AgentHandshakeInterceptor}
 *       从 query 取 token 校验——写错一处就是「握手 401」或「谁都能连」；</li>
 *   <li>线程模型：读帧线程不被 30 秒的生成占住，「stop」上行帧能在生成途中被读到；</li>
 *   <li>并发约束：同一连接生成中再发 chat 会被拒；</li>
 *   <li>事件真的按 JSON 帧发到客户端（而不是只在内存 Map 里对）。</li>
 * </ul>
 *
 * <p>模型用 {@link ScriptedLlm}（脚本化流式假模型，可加慢速让「停止」有机会插进来）；
 * 其余（Spring Security、JWT、AgentChatService、SQLite、WebSocket 处理器）全是真的。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@org.springframework.test.context.ActiveProfiles("test")
@Import({com.change.kb.KbTestConfig.class, ChatWebSocketTest.FakeLlmConfig.class})
@org.springframework.test.context.TestPropertySource(properties = {
        "spring.datasource.url=jdbc:sqlite:${user.dir}/target/data/agent-ws.db"
                + "?busy_timeout=5000&foreign_keys=true&journal_mode=WAL"
})
class ChatWebSocketTest extends com.change.security.LoggedInTestBase {

    static {
        Path dir = Path.of(System.getProperty("user.dir"), "target", "data");
        for (String suffix : new String[]{"", "-wal", "-shm"}) {
            try {
                Files.deleteIfExists(dir.resolve("agent-ws.db" + suffix));
            } catch (Exception ignored) {
                // 删不掉就让 Flyway 报真实原因
            }
        }
    }

    @LocalServerPort int port;
    @Autowired ScriptedLlm llm;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired com.change.repo.AppUserRepo users;
    @Autowired com.change.security.JwtService jwt;
    @Autowired AgentSettingsStore settings;

    private final List<Client> opened = new ArrayList<>();

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM chat_message");
        jdbc.update("DELETE FROM chat_session");
        llm.reset();
        // 流式对话要求模型已配置；这里写一份测试配置（数据目录是 target/data/agent.json），
        // 收尾时清掉——避免影响别的测试类。
        settings.update("https://example.invalid/v1", "test-model", "k");
    }

    @AfterEach
    void tearDown() {
        for (Client c : opened) {
            try {
                c.session.close();
            } catch (Exception ignored) {
                // 测试收尾
            }
        }
        opened.clear();
        settings.clear();
    }

    // ── 正常收发 ────────────────────────────────────────────────

    @Test
    void 带合法_token_握手成功_流式帧按序到达并落库() throws Exception {
        llm.then(Step.text("你好，", "我是你的训练助手。"));
        Client c = connect(token());

        send(c, "{\"type\":\"chat\",\"message\":\"你好\"}");
        List<Map<String, Object>> events = readUntil(c, "done");

        assertThat(types(events)).containsExactly("start", "delta", "delta", "done");
        Map<String, Object> done = first(events, "done");
        assertThat(done.get("stopped")).isEqualTo(false);
        assertThat((List<?>) done.get("tools")).isEmpty();
        long sid = ((Number) done.get("sessionId")).longValue();
        assertThat(sid).isPositive();

        // 消息已落库（user + assistant）
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM chat_message WHERE session_id = ?", Integer.class, sid))
                .isEqualTo(2);
        assertThat(jdbc.queryForObject(
                "SELECT content FROM chat_message WHERE session_id = ? AND role = 'assistant'",
                String.class, sid))
                .isEqualTo("你好，我是你的训练助手。");
    }

    @Test
    void ping_得到_pong() throws Exception {
        Client c = connect(token());
        send(c, "{\"type\":\"ping\"}");
        String raw = c.inbox.poll(5, TimeUnit.SECONDS);
        assertThat(raw).isNotNull();
        assertThat(json.readTree(raw).path("type").asText()).isEqualTo("pong");
    }

    // ── 握手鉴权 ────────────────────────────────────────────────

    @Test
    void 无效_token_握手被拒() {
        assertThatThrownBy(() -> connect("not-a-valid-token"))
                .isInstanceOf(ExecutionException.class);
    }

    @Test
    void 没有_token_握手被拒() {
        assertThatThrownBy(() -> connect(null))
                .isInstanceOf(ExecutionException.class);
    }

    // ── 停止 / 并发 ─────────────────────────────────────────────

    @Test
    void 生成途中发_stop_尽快停下_已生成部分保存() throws Exception {
        llm.delayMs = 350;
        llm.then(Step.text("第一段", "第二段", "第三段"));
        Client c = connect(token());

        send(c, "{\"type\":\"chat\",\"message\":\"讲个长故事\"}");
        Map<String, Object> start = readOne(c, "start");
        String generationId = (String) start.get("generationId");
        Map<String, Object> firstDelta = readOne(c, "delta");
        assertThat(firstDelta.get("content")).isEqualTo("第一段");

        // 第一段刚到就点停止（此时假模型还在「生成」第二段）
        send(c, "{\"type\":\"stop\",\"generationId\":\"" + generationId + "\"}");
        Map<String, Object> done = readOne(c, "done");

        assertThat(done.get("stopped")).isEqualTo(true);
        assertThat(done.get("generationId")).isEqualTo(generationId);

        long sid = ((Number) done.get("sessionId")).longValue();
        String saved = jdbc.queryForObject(
                "SELECT content FROM chat_message WHERE session_id = ? AND role = 'assistant'",
                String.class, sid);
        assertThat(saved).startsWith("第一段");
        assertThat(saved).doesNotContain("第三段");
    }

    @Test
    void 生成中再发_chat_被拒_原生成不受影响() throws Exception {
        llm.delayMs = 250;
        llm.then(Step.text("一", "二", "三"));
        Client c = connect(token());

        send(c, "{\"type\":\"chat\",\"message\":\"第一条\"}");
        readOne(c, "start");
        send(c, "{\"type\":\"chat\",\"message\":\"第二条\"}");

        List<Map<String, Object>> rest = readUntil(c, "done");
        assertThat(types(rest)).contains("error", "done");
        Map<String, Object> err = first(rest, "error");
        assertThat((String) err.get("message")).contains("上一条还在生成中");
        // 只有第一条落库（两条 user? 不：第二条被拒，不应落库）
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM chat_message WHERE role = 'user'", Integer.class))
                .isEqualTo(1);
    }

    // ── 失败 / 校验 ─────────────────────────────────────────────

    @Test
    void 模型未配置时_收到_error_帧_且不启动生成() throws Exception {
        // 清掉测试配置 → 服务层在落任何消息之前就回 error（不是 start 之后再失败）
        settings.clear();
        Client c = connect(token());
        send(c, "{\"type\":\"chat\",\"message\":\"你好\"}");
        List<Map<String, Object>> events = readUntil(c, "error");
        assertThat(types(events)).containsExactly("error");
        assertThat((String) first(events, "error").get("message")).contains("配置");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_message", Integer.class)).isZero();
    }

    @Test
    void 模型中途失败_收到_delta_再收到_error() throws Exception {
        llm.then(Step.partialThenFail("已生成一半", "模型服务不可用（测试）"));
        Client c = connect(token());
        send(c, "{\"type\":\"chat\",\"message\":\"你好\"}");
        List<Map<String, Object>> events = readUntil(c, "error");
        assertThat(types(events)).containsExactly("start", "delta", "error");
        assertThat((String) first(events, "error").get("message")).contains("模型服务不可用");
        // 已生成部分落库
        assertThat(jdbc.queryForObject(
                "SELECT content FROM chat_message WHERE role = 'assistant'", String.class))
                .isEqualTo("已生成一半");
    }

    @Test
    void 传别人的_sessionId_收到_error_且不落消息() throws Exception {
        // 给 bob 建一个会话
        long bobId = newUser("ws-bob-" + System.nanoTime() + "@test.local");
        jdbc.update("INSERT INTO chat_session(title, created_at, user_id, updated_at) VALUES (?,?,?,?)",
                "bob 的会话", LocalDateTime.now().toString(), bobId, LocalDateTime.now().toString());
        long bobSid = jdbc.queryForObject("SELECT last_insert_rowid()", Long.class);

        llm.then(Step.text("不应该出现"));
        Client c = connect(token());
        send(c, "{\"type\":\"chat\",\"message\":\"偷看\",\"sessionId\":" + bobSid + "}");

        List<Map<String, Object>> events = readUntil(c, "error");
        assertThat((String) first(events, "error").get("message")).contains("会话不存在");
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM chat_message WHERE session_id = ?", Integer.class, bobSid))
                .isZero();
    }

    @Test
    void 非_JSON_帧收到_error_而不是断开连接() throws Exception {
        Client c = connect(token());
        send(c, "这不是 JSON");
        String raw = c.inbox.poll(5, TimeUnit.SECONDS);
        assertThat(raw).isNotNull();
        assertThat(json.readTree(raw).path("type").asText()).isEqualTo("error");
    }

    // ── P8：大帧（附件）与联网开关 ─────────────────────────────

    @Test
    void 带文件的大帧_超过旧的_8KB_缓冲也能送达_并进入模型上下文() throws Exception {
        // 前端把文件编成 base64 放进 chat 帧的 attachments；一条 1 MB 的帧远超 Tomcat 默认 8 KB。
        // 不调大缓冲的话连接会以 1009 断开（这正是前端「文件发不出去」的典型症状）。
        String text = "这是一份训练计划：每周一练胸，卧推 4 组 8 次，重量 60 公斤。".repeat(3000);
        String b64 = java.util.Base64.getEncoder().encodeToString(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String dataUrl = "data:text/plain;base64," + b64;
        assertThat(dataUrl.length()).isGreaterThan(100_000);

        llm.then(Step.text("我看过你的计划了。"));
        Client c = connect(token());
        send(c, json.writeValueAsString(Map.of(
                "type", "chat", "message", "帮我看下这个训练计划文件",
                "attachments", List.of(Map.of("name", "计划.txt", "mime", "text/plain", "dataUrl", dataUrl)))));
        List<Map<String, Object>> events = readUntil(c, "done");

        assertThat(types(events)).containsExactly("start", "delta", "done");
        Map<String, Object> done = first(events, "done");
        long sid = ((Number) done.get("sessionId")).longValue();
        // 落库的是带文件名标注的用户消息（不落文件正文）
        String stored = jdbc.queryForObject(
                "SELECT content FROM chat_message WHERE session_id = ? AND role = 'user'", String.class, sid);
        assertThat(stored).contains("帮我看下这个训练计划文件").contains("（附件：计划.txt）");
        assertThat(stored).doesNotContain("每周一练胸");
        // 模型本轮看到的 user 消息里带着文件正文
        assertThat(llm.lastTurns()).anyMatch(t -> "user".equals(t.role()) && t.content() != null
                && t.content().contains("每周一练胸") && t.content().contains("【用户上传的文件：「计划.txt」"));
    }

    @Test
    void 附件超限_收到可读的_error_帧_或连接关闭_而不是静默无反应() throws Exception {
        String tooBig = "data:text/plain;base64," + "A".repeat(ChatWebSocketHandler.MAX_CHAT_FRAME_BYTES + 1024);
        Client c = connect(token());
        send(c, "{\"type\":\"chat\",\"message\":\"读这个\",\"attachments\":[{\"name\":\"big.txt\",\"mime\":\"text/plain\",\"dataUrl\":\""
                + tooBig + "\"}]}");
        String raw = c.inbox.poll(8, TimeUnit.SECONDS);
        if (raw != null) {
            Map<String, Object> ev = json.readValue(raw, new TypeReference<Map<String, Object>>() {});
            assertThat(ev.get("type")).isEqualTo("error");
            assertThat(String.valueOf(ev.get("message"))).contains("太大");
        } else {
            // 容器层拒绝超限帧时直接关闭连接：客户端会看到连接不再打开
            assertThat(c.session.isOpen()).isFalse();
        }
    }

    @Test
    void chat_帧的_webSearch_开关决定_web_search_是否下发给模型() throws Exception {
        llm.then(Step.text("好的。"));
        Client c = connect(token());
        send(c, "{\"type\":\"chat\",\"message\":\"今天有什么新闻\",\"webSearch\":true}");
        readUntil(c, "done");
        assertThat(llm.lastTools()).contains("web_search");

        llm.reset();
        llm.then(Step.text("好的。"));
        send(c, "{\"type\":\"chat\",\"message\":\"今天有什么新闻\"}");
        readUntil(c, "done");
        assertThat(llm.lastTools()).doesNotContain("web_search");
    }

    // ── 辅助 ───────────────────────────────────────────────────

    private record Client(WebSocketSession session, BlockingQueue<String> inbox) {}

    private String token() {
        return jwt.issueAccess(testUser.id, testUser.role);
    }

    private long newUser(String email) {
        var u = new com.change.domain.AppUser();
        u.email = email;
        u.passwordHash = "$2a$10$notarealhashnotarealhashnotarealhashnotarealhashnotareal";
        u.role = com.change.domain.AppUser.ROLE_USER;
        u.enabled = true;
        u.createdAt = LocalDateTime.now();
        return users.save(u).id;
    }

    private Client connect(String token) throws Exception {
        BlockingQueue<String> inbox = new LinkedBlockingQueue<>();
        StandardWebSocketClient client = new StandardWebSocketClient();
        TextWebSocketHandler handler = new TextWebSocketHandler() {
            @Override
            protected void handleTextMessage(WebSocketSession session, TextMessage message) {
                inbox.add(message.getPayload());
            }
        };
        String url = "ws://127.0.0.1:" + port + "/ws/agent"
                + (token == null ? "" : "?token=" + token);
        WebSocketSession session = client.execute(handler, url).get(8, TimeUnit.SECONDS);
        Client c = new Client(session, inbox);
        opened.add(c);
        return c;
    }

    private void send(Client c, String text) throws Exception {
        c.session.sendMessage(new TextMessage(text));
    }

    private Map<String, Object> readOne(Client c, String expectedType) throws Exception {
        long deadline = System.currentTimeMillis() + 12_000;
        while (System.currentTimeMillis() < deadline) {
            String raw = c.inbox.poll(deadline - System.currentTimeMillis(), TimeUnit.MILLISECONDS);
            if (raw == null) {
                break;
            }
            Map<String, Object> ev = json.readValue(raw, new TypeReference<Map<String, Object>>() {});
            if (expectedType.equals(ev.get("type"))) {
                return ev;
            }
        }
        throw new AssertionError("没有等到 " + expectedType + " 帧");
    }

    private List<Map<String, Object>> readUntil(Client c, String terminal) throws Exception {
        List<Map<String, Object>> events = new ArrayList<>();
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            String raw = c.inbox.poll(deadline - System.currentTimeMillis(), TimeUnit.MILLISECONDS);
            if (raw == null) {
                break;
            }
            Map<String, Object> ev = json.readValue(raw, new TypeReference<Map<String, Object>>() {});
            events.add(ev);
            if (terminal.equals(ev.get("type"))) {
                return events;
            }
        }
        throw new AssertionError("没有等到 " + terminal + " 帧；已收到 " + types(events));
    }

    private static List<String> types(List<Map<String, Object>> events) {
        return events.stream().map(e -> String.valueOf(e.get("type"))).toList();
    }

    private static Map<String, Object> first(List<Map<String, Object>> events, String type) {
        return events.stream().filter(e -> type.equals(e.get("type"))).findFirst()
                .orElseThrow(() -> new AssertionError("没有 " + type + " 事件"));
    }

    // ── 脚本化假模型 ────────────────────────────────────────────

    /** 测试用假模型：按脚本产出增量；`delayMs` > 0 时在增量之间停顿（给「停止」留出窗口）。 */
    static class ScriptedLlm implements LlmClient {
        final Deque<Step> script = new ArrayDeque<>();
        volatile long delayMs = 0;
        final List<List<String>> toolsSeen = new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<List<Turn>> turnsSeen = new java.util.concurrent.CopyOnWriteArrayList<>();

        List<String> lastTools() {
            return toolsSeen.isEmpty() ? List.of() : toolsSeen.get(toolsSeen.size() - 1);
        }

        List<Turn> lastTurns() {
            return turnsSeen.isEmpty() ? List.of() : turnsSeen.get(turnsSeen.size() - 1);
        }

        void reset() {
            script.clear();
            delayMs = 0;
        }

        ScriptedLlm then(Step s) {
            script.add(s);
            return this;
        }

        @Override
        public Reply complete(AgentSettingsStore.Settings settings, List<Turn> turns, List<ToolSpec> tools) {
            throw new UnsupportedOperationException("WS 测试里不应调用 complete");
        }

        @Override
        public Reply stream(AgentSettingsStore.Settings settings, List<Turn> turns,
                            List<ToolSpec> tools, StreamSink sink) {
            toolsSeen.add(tools.stream().map(ToolSpec::name).toList());
            turnsSeen.add(List.copyOf(turns));
            Step step = script.poll();
            if (step == null) {
                throw new IllegalStateException("假模型没有更多回复了");
            }
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < step.deltas.size(); i++) {
                if (sink.cancelled()) {
                    break;
                }
                if (i > 0 && delayMs > 0) {
                    try {
                        Thread.sleep(delayMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                if (sink.cancelled()) {
                    break;
                }
                out.append(step.deltas.get(i));
                sink.delta(step.deltas.get(i));
            }
            if (step.error != null) {
                throw new LlmException(step.error);
            }
            return new Reply(out.toString(), step.toolCalls);
        }
    }

    record Step(List<String> deltas, List<ToolCall> toolCalls, String error) {
        static Step text(String... deltas) {
            return new Step(List.of(deltas), List.of(), null);
        }

        static Step failing(String error) {
            return new Step(List.of(), List.of(), error);
        }

        static Step partialThenFail(String partial, String error) {
            return new Step(List.of(partial), List.of(), error);
        }
    }

    @TestConfiguration
    static class FakeLlmConfig {
        @Bean
        @Primary
        ScriptedLlm scriptedLlm() {
            return new ScriptedLlm();
        }
    }
}
