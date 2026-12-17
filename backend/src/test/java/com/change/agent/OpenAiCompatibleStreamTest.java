package com.change.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * OpenAI 兼容协议的流式调用契约测试：真实 JDK HttpClient → 本地 {@code HttpServer} 桩。
 *
 * <p><b>为什么必须走真实 socket</b>：SSE 这一层要验证的正是「分块到达的字节怎么被逐行读出、
 * 取消时能不能真的不等下一块、连接关得干不干净」。把 HttpClient 或读流 mock 掉，就把要测的
 * 东西测没了。桩用 {@code 127.0.0.1:0} 随机端口，{@code @AfterEach} 关闭，不连外网。
 *
 * <p><b>取消用例不放长 sleep</b>：桩写完第一块后等一个 {@link CountDownLatch}（同时留 5 秒
 * 兜底超时，避免实现不取消时测试永远挂住）。正确实现会在收到第一段后立刻返回；等 latch 的
 * 实现耗时接近 5 秒，会被「耗时必须小于 2.5 秒」的断言抓住。
 */
class OpenAiCompatibleStreamTest {

    private final ObjectMapper json = new ObjectMapper();
    private final OpenAiCompatibleClient client = new OpenAiCompatibleClient(json);
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "sse-stub");
        t.setDaemon(true);
        return t;
    });
    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
        pool.shutdownNow();
    }

    // ───────────────────────── 正文增量 ─────────────────────────

    @Test
    void 正文按_delta_增量回调_并拼成完整回复() throws IOException {
        HttpServer s = sseFrames(
                sse("{\"choices\":[{\"delta\":{\"role\":\"assistant\",\"content\":\"\"}}]}"),
                sse("{\"choices\":[{\"delta\":{\"content\":\"你\"}}]}"),
                sse("{\"choices\":[{\"delta\":{\"content\":\"好\"},\"finish_reason\":null}]}"),
                sse("{\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}"),
                sse("{\"choices\":[],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":2}}"),
                sse("[DONE]"));
        RecordingSink sink = new RecordingSink();

        LlmClient.Reply r = client.stream(
                settingsAt(s), List.of(LlmClient.Turn.user("你好")), List.of(), sink);

        assertThat(r.content()).isEqualTo("你好");
        assertThat(r.toolCalls()).isEmpty();
        assertThat(r.wantsTools()).isFalse();
        // 空 content、纯角色块、usage 收尾块都不应该被当成正文回调
        assertThat(sink.deltas).containsExactly("你", "好");
    }

    @Test
    void 注释_event_空行_CRLF_以及无空格的_data_行都能正确处理() throws IOException {
        HttpServer s = sseFrames(
                ": keep-alive\n\n",
                "event: message\n",
                "data: {\"choices\":[{\"delta\":{\"content\":\"A\"}}]}\n\n",
                "\n",
                "data:{\"choices\":[{\"delta\":{\"content\":\"B\"}}]}\n\n",
                "data: {\"choices\":[{\"delta\":{\"content\":\"C\"}}]}\r\n\r\n",
                ": another comment\n",
                "data: [DONE]\n\n");
        RecordingSink sink = new RecordingSink();

        LlmClient.Reply r = client.stream(
                settingsAt(s), List.of(LlmClient.Turn.user("x")), List.of(), sink);

        assertThat(r.content()).isEqualTo("ABC");
        assertThat(sink.deltas).containsExactly("A", "B", "C");
    }

    @Test
    void 遇到_DONE_就停止_不处理后面的数据() throws IOException {
        HttpServer s = sseFrames(
                sse("{\"choices\":[{\"delta\":{\"content\":\"第一段\"}}]}"),
                sse("[DONE]"),
                // 正常提供方不会在 [DONE] 后再发内容；这里故意放一段，确认客户端真的停了
                sse("{\"choices\":[{\"delta\":{\"content\":\"不应出现\"}}]}"));
        RecordingSink sink = new RecordingSink();

        LlmClient.Reply r = client.stream(
                settingsAt(s), List.of(LlmClient.Turn.user("x")), List.of(), sink);

        assertThat(r.content()).isEqualTo("第一段");
        assertThat(sink.deltas).containsExactly("第一段");
    }

    @Test
    void 没有_DONE_时读到_EOF_也返回已累积的正文() throws IOException {
        // 桩写完两块就关连接，不发 [DONE]
        HttpServer s = sseFrames(
                sse("{\"choices\":[{\"delta\":{\"content\":\"甲\"}}]}"),
                sse("{\"choices\":[{\"delta\":{\"content\":\"乙\"}}]}"));
        RecordingSink sink = new RecordingSink();

        LlmClient.Reply r = client.stream(
                settingsAt(s), List.of(LlmClient.Turn.user("x")), List.of(), sink);

        assertThat(r.content()).isEqualTo("甲乙");
        assertThat(sink.deltas).containsExactly("甲", "乙");
    }

    // ───────────────────────── 工具调用累积 ─────────────────────────

    @Test
    void 工具调用按_index_累积_支持多工具交错与_id_名字_参数分片() throws IOException {
        // index 0 与 index 1 交错到达；id / name / arguments 都被拆成多片
        HttpServer s = sseFrames(
                sse("{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_\",\"type\":\"function\",\"function\":{\"name\":\"weekly_\",\"arguments\":\"\"}}]}}]}"),
                sse("{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":1,\"id\":\"call_\",\"type\":\"function\",\"function\":{\"name\":\"search_\",\"arguments\":\"{\\\"q\\\":\"}}]}}]}"),
                sse("{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"a\",\"function\":{\"name\":\"volume\",\"arguments\":\"{\\\"weeks\\\":\"}}]}}]}"),
                sse("{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":1,\"id\":\"b\",\"function\":{\"name\":\"knowledge\",\"arguments\":\"\\\"蛋白\\\"}\"}}]}}]}"),
                sse("{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"4}\"}}]}}]}"),
                sse("[DONE]"));
        RecordingSink sink = new RecordingSink();

        LlmClient.Reply r = client.stream(
                settingsAt(s), List.of(LlmClient.Turn.user("x")), List.of(), sink);

        assertThat(sink.deltas).isEmpty();
        assertThat(r.content()).isNullOrEmpty();
        assertThat(r.wantsTools()).isTrue();
        assertThat(r.toolCalls()).hasSize(2);

        LlmClient.ToolCall first = r.toolCalls().get(0);
        assertThat(first.id()).isEqualTo("call_a");
        assertThat(first.name()).isEqualTo("weekly_volume");
        assertThat(first.argumentsJson()).isEqualTo("{\"weeks\":4}");

        LlmClient.ToolCall second = r.toolCalls().get(1);
        assertThat(second.id()).isEqualTo("call_b");
        assertThat(second.name()).isEqualTo("search_knowledge");
        assertThat(second.argumentsJson()).isEqualTo("{\"q\":\"蛋白\"}");
    }

    @Test
    void 工具调用没有参数时_arguments_兜底为空对象_缺_id_时按_index_兜底() throws IOException {
        HttpServer s = sseFrames(
                // 无参工具：提供方只给了 name，arguments 是空串且再没有后续分片；也没给 id
                sse("{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"type\":\"function\",\"function\":{\"name\":\"recent_workouts\",\"arguments\":\"\"}}]}}]}"),
                sse("{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":1,\"id\":\"call_x\",\"function\":{\"name\":\"weekly_volume\",\"arguments\":\"{}\"}}]}}]}"),
                sse("[DONE]"));
        RecordingSink sink = new RecordingSink();

        LlmClient.Reply r = client.stream(
                settingsAt(s), List.of(LlmClient.Turn.user("x")), List.of(), sink);

        assertThat(r.toolCalls()).hasSize(2);
        // arguments 一片都没来时必须是合法的空对象串，否则 AgentTools 解析会炸
        assertThat(r.toolCalls().get(0).id()).isEqualTo("call_0");
        assertThat(r.toolCalls().get(0).name()).isEqualTo("recent_workouts");
        assertThat(r.toolCalls().get(0).argumentsJson()).isEqualTo("{}");
        assertThat(r.toolCalls().get(1).id()).isEqualTo("call_x");
        assertThat(r.toolCalls().get(1).argumentsJson()).isEqualTo("{}");
    }

    // ───────────────────────── 取消 ─────────────────────────

    @Test
    void 取消后立即返回_不等待后续数据() throws IOException, InterruptedException {
        CountDownLatch release = new CountDownLatch(1);
        HttpServer s = start(ex -> {
            sendSseHeaders(ex, 200);
            write(ex, sse("{\"choices\":[{\"delta\":{\"content\":\"第一段\"}}]}"));
            // 模拟提供方还在生成下一段：要等测试放行（或 5 秒兜底）才写
            release.await(5, TimeUnit.SECONDS);
            write(ex, sse("{\"choices\":[{\"delta\":{\"content\":\"第二段\"}}]}"));
            write(ex, sse("[DONE]"));
        });
        CancelAfterFirstDeltaSink sink = new CancelAfterFirstDeltaSink();

        long started = System.nanoTime();
        LlmClient.Reply r;
        try {
            r = client.stream(settingsAt(s), List.of(LlmClient.Turn.user("x")), List.of(), sink);
        } finally {
            // 放行桩的收尾线程，别让它空等 5 秒
            release.countDown();
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertThat(r).isNotNull();
        assertThat(r.content()).isEqualTo("第一段");
        assertThat(sink.deltas).containsExactly("第一段");
        assertThat(r.toolCalls()).isEmpty();
        // 第二段要等 release 才发；若实现等它，耗时会接近 5 秒
        assertThat(elapsedMs).isLessThan(2500);
    }

    @Test
    void 取消时保留已累积的部分工具调用_由调用方丢弃() throws IOException, InterruptedException {
        CountDownLatch release = new CountDownLatch(1);
        HttpServer s = start(ex -> {
            sendSseHeaders(ex, 200);
            // 先来半截工具调用，再来第一段正文（sink 收到正文就取消）
            write(ex, sse("{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"weekly_\",\"arguments\":\"{\\\"weeks\\\":\"}}]}}]}"));
            write(ex, sse("{\"choices\":[{\"delta\":{\"content\":\"稍等\"}}]}"));
            release.await(5, TimeUnit.SECONDS);
            // 后半截工具调用不该再被读到
            write(ex, sse("{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"name\":\"volume\",\"arguments\":\"4}\"}}]}}]}"));
            write(ex, sse("[DONE]"));
        });
        CancelAfterFirstDeltaSink sink = new CancelAfterFirstDeltaSink();

        long started = System.nanoTime();
        LlmClient.Reply r;
        try {
            r = client.stream(settingsAt(s), List.of(LlmClient.Turn.user("x")), List.of(), sink);
        } finally {
            release.countDown();
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertThat(r).isNotNull();
        assertThat(r.content()).isEqualTo("稍等");
        assertThat(r.wantsTools()).isTrue();
        assertThat(r.toolCalls()).hasSize(1);
        LlmClient.ToolCall partial = r.toolCalls().get(0);
        assertThat(partial.id()).isEqualTo("call_1");
        assertThat(partial.name()).isEqualTo("weekly_");
        assertThat(partial.argumentsJson()).isEqualTo("{\"weeks\":");
        assertThat(elapsedMs).isLessThan(2500);
    }

    @Test
    void 取消后不再读后面的坏数据_也不抛异常() throws IOException {
        HttpServer s = sseFrames(
                sse("{\"choices\":[{\"delta\":{\"content\":\"第一段\"}}]}"),
                // [DONE] 之后/取消之后的内容（这里是畸形 JSON）不该被处理
                sse("{这不是 JSON"));
        CancelAfterFirstDeltaSink sink = new CancelAfterFirstDeltaSink();

        LlmClient.Reply r = client.stream(
                settingsAt(s), List.of(LlmClient.Turn.user("x")), List.of(), sink);

        assertThat(r.content()).isEqualTo("第一段");
        assertThat(sink.deltas).containsExactly("第一段");
    }

    @Test
    void 调用前就已取消_不发请求直接返回空回复() throws IOException {
        AtomicInteger requests = new AtomicInteger();
        HttpServer s = start(ex -> {
            requests.incrementAndGet();
            writeJson(ex, 200, "{\"choices\":[{\"message\":{\"content\":\"不该被调用\"}}]}");
        });
        RecordingSink sink = new RecordingSink();
        sink.cancelled.set(true);

        LlmClient.Reply r = client.stream(
                settingsAt(s), List.of(LlmClient.Turn.user("x")), List.of(), sink);

        assertThat(r.content()).isNullOrEmpty();
        assertThat(r.toolCalls()).isEmpty();
        assertThat(sink.deltas).isEmpty();
        assertThat(requests.get()).isZero();
    }

    // ───────────────────────── 错误分支 ─────────────────────────

    @Test
    void 状态码401_流式也复用中文提示与原文() throws IOException {
        AtomicReference<String> sentBody = new AtomicReference<>();
        HttpServer s = start(ex -> {
            sentBody.set(requestBody(ex));
            writeJson(ex, 401, "{\"error\":{\"message\":\"invalid api key\"}}");
        });

        assertThatThrownBy(() -> client.stream(
                settingsAt(s), List.of(LlmClient.Turn.user("x")), List.of(), new RecordingSink()))
                .isInstanceOf(LlmClient.LlmException.class)
                .hasMessageContaining("401")
                .hasMessageContaining("key")
                .hasMessageContaining("invalid api key");
        // 走的是流式路径（确实带了 stream:true），不是退化成非流式 complete
        assertThat(sentBody.get()).contains("\"stream\":true");
    }

    @Test
    void 状态码429_流式也提示限流() throws IOException {
        AtomicReference<String> sentBody = new AtomicReference<>();
        HttpServer s = start(ex -> {
            sentBody.set(requestBody(ex));
            writeJson(ex, 429, "{\"error\":{\"message\":\"rate limit exceeded\"}}");
        });

        assertThatThrownBy(() -> client.stream(
                settingsAt(s), List.of(LlmClient.Turn.user("x")), List.of(), new RecordingSink()))
                .isInstanceOf(LlmClient.LlmException.class)
                .hasMessageContaining("429")
                .hasMessageContaining("限流")
                .hasMessageContaining("rate limit exceeded");
        assertThat(sentBody.get()).contains("\"stream\":true");
    }

    @Test
    void 状态码200_但返回错误对象_抛_LlmException() throws IOException {
        // 有些提供方把错误塞进 200 的 body（普通 JSON，不是 SSE）
        AtomicReference<String> sentBody = new AtomicReference<>();
        HttpServer s = start(ex -> {
            sentBody.set(requestBody(ex));
            writeJson(ex, 200, "{\"error\":{\"message\":\"余额不足\"}}");
        });

        assertThatThrownBy(() -> client.stream(
                settingsAt(s), List.of(LlmClient.Turn.user("x")), List.of(), new RecordingSink()))
                .isInstanceOf(LlmClient.LlmException.class)
                .hasMessageContaining("余额不足");
        assertThat(sentBody.get()).contains("\"stream\":true");
    }

    @Test
    void 流式数据块里的错误对象_抛_LlmException() throws IOException {
        HttpServer s = sseFrames(
                sse("{\"choices\":[{\"delta\":{\"content\":\"开头\"}}]}"),
                sse("{\"error\":{\"message\":\"上下文超长\"}}"));
        RecordingSink sink = new RecordingSink();

        assertThatThrownBy(() -> client.stream(
                settingsAt(s), List.of(LlmClient.Turn.user("x")), List.of(), sink))
                .isInstanceOf(LlmClient.LlmException.class)
                .hasMessageContaining("上下文超长");
        // 抛错之前已回调的正文仍然保留
        assertThat(sink.deltas).containsExactly("开头");
    }

    @Test
    void 流里的数据块不是合法_JSON_时抛_LlmException() throws IOException {
        HttpServer s = sseFrames(
                sse("{\"choices\":[{\"delta\":{\"content\":\"开头\"}}]}"),
                sse("{这不是 JSON"));
        RecordingSink sink = new RecordingSink();

        assertThatThrownBy(() -> client.stream(
                settingsAt(s), List.of(LlmClient.Turn.user("x")), List.of(), sink))
                .isInstanceOf(LlmClient.LlmException.class)
                .hasMessageContaining("JSON");
        assertThat(sink.deltas).containsExactly("开头");
    }

    @Test
    void 状态码200_空响应体_抛中文错误() throws IOException {
        HttpServer s = start(ex -> {
            ex.getResponseHeaders().add("Content-Type", "text/event-stream");
            // -1 = 没有响应体
            ex.sendResponseHeaders(200, -1);
        });

        assertThatThrownBy(() -> client.stream(
                settingsAt(s), List.of(LlmClient.Turn.user("x")), List.of(), new RecordingSink()))
                .isInstanceOf(LlmClient.LlmException.class)
                .hasMessageContaining("没有返回");
    }

    @Test
    void 连不上模型服务_流式也抛带原因的_LlmException() throws IOException {
        // 先占一个端口再释放，保证没有进程在监听
        int deadPort;
        try (ServerSocket probe = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))) {
            deadPort = probe.getLocalPort();
        }
        AgentSettingsStore.Settings settings = new AgentSettingsStore.Settings(
                "http://127.0.0.1:" + deadPort + "/v1", "test-model", "k-123");

        assertThatThrownBy(() -> client.stream(
                settings, List.of(LlmClient.Turn.user("x")), List.of(), new RecordingSink()))
                .isInstanceOf(LlmClient.LlmException.class)
                .hasMessageContaining("连不上模型服务");
    }

    @Test
    void 缺配置时_流式直接报中文错_不发请求() {
        List<AgentSettingsStore.Settings> incomplete = List.of(
                new AgentSettingsStore.Settings(null, null, null),
                new AgentSettingsStore.Settings("http://127.0.0.1:1/v1", "m", ""),
                new AgentSettingsStore.Settings("http://127.0.0.1:1/v1", " ", "k"));
        for (AgentSettingsStore.Settings settings : incomplete) {
            assertThatThrownBy(() -> client.stream(
                    settings, List.of(LlmClient.Turn.user("x")), List.of(), new RecordingSink()))
                    .isInstanceOf(LlmClient.LlmException.class)
                    .hasMessageContaining("设置");
        }
    }

    // ───────────────────────── 非流式兜底 ─────────────────────────

    @Test
    void 提供方忽略_stream_返回普通_JSON_时兜底解析并回调整段正文() throws IOException {
        // 普通 JSON 甚至可能是跨行缩进的：不能只读第一行
        String pretty = """
                {
                  "choices": [
                    {"message": {"content": "练得不错"}}
                  ]
                }
                """;
        AtomicReference<String> sentBody = new AtomicReference<>();
        HttpServer s = start(ex -> {
            sentBody.set(requestBody(ex));
            writeJson(ex, 200, pretty);
        });
        RecordingSink sink = new RecordingSink();

        LlmClient.Reply r = client.stream(
                settingsAt(s), List.of(LlmClient.Turn.user("x")), List.of(), sink);

        assertThat(r.content()).isEqualTo("练得不错");
        assertThat(r.toolCalls()).isEmpty();
        assertThat(sink.deltas).containsExactly("练得不错");
        assertThat(sentBody.get()).contains("\"stream\":true");
    }

    @Test
    void 非流式兜底也能解析工具调用() throws IOException {
        String body = "{\"choices\":[{\"message\":{\"content\":null,\"tool_calls\":["
                + "{\"id\":\"call_1\",\"type\":\"function\","
                + "\"function\":{\"name\":\"weekly_volume\",\"arguments\":\"{}\"}}]}}]}";
        HttpServer s = start(ex -> writeJson(ex, 200, body));
        RecordingSink sink = new RecordingSink();

        LlmClient.Reply r = client.stream(
                settingsAt(s), List.of(LlmClient.Turn.user("x")), List.of(), sink);

        assertThat(r.content()).isNull();
        assertThat(sink.deltas).isEmpty();
        assertThat(r.toolCalls()).containsExactly(
                new LlmClient.ToolCall("call_1", "weekly_volume", "{}"));
    }

    // ───────────────────────── 请求体契约 ─────────────────────────

    @Test
    void 流式请求体与非流式一致_只多出_stream_true() throws IOException {
        AtomicReference<String> completeBody = new AtomicReference<>();
        AtomicReference<String> streamBody = new AtomicReference<>();
        AtomicReference<String> streamAuth = new AtomicReference<>();
        AtomicReference<String> streamPath = new AtomicReference<>();
        AtomicReference<String> streamMethod = new AtomicReference<>();
        HttpServer s = start(ex -> {
            String body = requestBody(ex);
            boolean streaming = json.readTree(body).path("stream").asBoolean(false);
            if (streaming) {
                streamBody.set(body);
                streamAuth.set(ex.getRequestHeaders().getFirst("Authorization"));
                streamPath.set(ex.getRequestURI().getRawPath());
                streamMethod.set(ex.getRequestMethod());
                sendSseHeaders(ex, 200);
                write(ex, sse("{\"choices\":[{\"delta\":{\"content\":\"好\"}}]}"));
                write(ex, sse("[DONE]"));
            } else {
                completeBody.set(body);
                writeJson(ex, 200, "{\"choices\":[{\"message\":{\"content\":\"好\"}}]}");
            }
        });

        List<LlmClient.Turn> turns = List.of(
                LlmClient.Turn.system("你是助手"),
                LlmClient.Turn.user("今天练了什么"));
        List<LlmClient.ToolSpec> tools = List.of(
                new LlmClient.ToolSpec("weekly_volume", "本周容量",
                        "{\"type\":\"object\",\"properties\":{\"weeks\":{\"type\":\"integer\"}}}"));

        client.complete(settingsAt(s), turns, tools);
        RecordingSink sink = new RecordingSink();
        LlmClient.Reply r = client.stream(settingsAt(s), turns, tools, sink);

        assertThat(r.content()).isEqualTo("好");
        assertThat(sink.deltas).containsExactly("好");
        assertThat(streamMethod.get()).isEqualTo("POST");
        assertThat(streamPath.get()).isEqualTo("/v1/chat/completions");
        assertThat(streamAuth.get()).isEqualTo("Bearer k-123");

        JsonNode sentByComplete = json.readTree(completeBody.get());
        JsonNode sentByStream = json.readTree(streamBody.get());
        // 非流式请求体不能多出 stream:false 之类的字段
        assertThat(sentByComplete.has("stream")).isFalse();
        assertThat(sentByStream.path("stream").asBoolean()).isTrue();
        // 去掉 stream 之后，两者必须逐字段一致（model / messages / tools / tool_choice）
        ((ObjectNode) sentByStream).remove("stream");
        assertThat(sentByStream).isEqualTo(sentByComplete);
        assertThat(sentByComplete.path("messages")).hasSize(2);
        assertThat(sentByComplete.path("tools")).hasSize(1);
    }

    // ───────────────────────── 桩与接收器 ─────────────────────────

    /** 桩的应答逻辑。允许抛异常：取消后客户端关连接，桩再写会抛 IOException。 */
    @FunctionalInterface
    private interface Responder {
        void handle(HttpExchange exchange) throws Exception;
    }

    /** 起一个本地桩；所有路径都交给 responder。 */
    private HttpServer start(Responder responder) throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/", exchange -> {
            try {
                responder.handle(exchange);
            } catch (IOException ignored) {
                // 客户端取消后关闭流，桩继续写第二段会抛 IOException —— 这正是取消生效的表现
            } catch (Exception e) {
                e.printStackTrace();
            } finally {
                exchange.close();
            }
        });
        s.setExecutor(pool);
        s.start();
        server = s;
        return s;
    }

    /** 按顺序写出若干 SSE 帧、写完即关连接的桩。 */
    private HttpServer sseFrames(String... frames) throws IOException {
        return start(ex -> {
            sendSseHeaders(ex, 200);
            for (String frame : frames) {
                write(ex, frame);
            }
        });
    }

    /**
     * 一条 SSE 数据帧：{@code data: <payload>\n\n}。payload 必须是单行 JSON 或 {@code [DONE]}。
     */
    private static String sse(String payload) {
        return "data: " + payload.strip() + "\n\n";
    }

    private static void sendSseHeaders(HttpExchange ex, int status) throws IOException {
        ex.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
        ex.getResponseHeaders().add("Cache-Control", "no-cache");
        // 0 = 分块传输：写完一块 flush 一块，客户端才能真的“流式”收到
        ex.sendResponseHeaders(status, 0);
    }

    private static void write(HttpExchange ex, String text) throws IOException {
        OutputStream out = ex.getResponseBody();
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static void writeJson(HttpExchange ex, int status, String body) throws IOException {
        byte[] out = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, out.length);
        ex.getResponseBody().write(out);
    }

    private static String requestBody(HttpExchange ex) throws IOException {
        return new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static AgentSettingsStore.Settings settingsAt(HttpServer s) {
        return new AgentSettingsStore.Settings(
                "http://127.0.0.1:" + s.getAddress().getPort() + "/v1", "test-model", "k-123");
    }

    /** 记录每次 delta 的普通接收器。 */
    private static final class RecordingSink implements LlmClient.StreamSink {
        final List<String> deltas = new CopyOnWriteArrayList<>();
        final AtomicBoolean cancelled = new AtomicBoolean(false);

        @Override
        public void delta(String content) {
            deltas.add(content);
        }

        @Override
        public boolean cancelled() {
            return cancelled.get();
        }
    }

    /** 收到第一段正文就“点停止”的接收器：之后 {@code cancelled()} 一直为 true。 */
    private static final class CancelAfterFirstDeltaSink implements LlmClient.StreamSink {
        final List<String> deltas = new CopyOnWriteArrayList<>();
        final AtomicBoolean cancelled = new AtomicBoolean(false);

        @Override
        public void delta(String content) {
            deltas.add(content);
            cancelled.set(true);
        }

        @Override
        public boolean cancelled() {
            return cancelled.get();
        }
    }
}
