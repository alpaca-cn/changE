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
