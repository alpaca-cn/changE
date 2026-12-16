package com.change.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * DashScope embedding 客户端的协议契约测试：真实 HttpClient → 本地 {@link StubServer}。
 *
 * <p>要锁住的三件事：
 * <ol>
 *   <li><b>请求形状</b>：POST {base}/embeddings，model/input/dimensions/encoding_format 齐全，
 *       key 只在 Authorization、不进 body；超过 10 条必须分批且顺序不乱。</li>
 *   <li><b>响应解析</b>：按 {@code data[].index} 归位（不能假设顺序），校验条数与维度。</li>
 *   <li><b>失败可读</b>：未配置 key / 401 / 429 / 超时 / 维度不符 / 条数不符 / 非 JSON——
 *       每一条都要变成带中文原因与关键信息的 {@link EmbeddingException}。这些消息会直接写进
 *       文档的 FAILED 原因，用户就是靠它判断「是没配 key 还是服务挂了」。</li>
 * </ol>
 */
class DashScopeEmbeddingClientTest {

    private final ObjectMapper json = new ObjectMapper();
    private StubServer stub;

    @BeforeEach
    void startStub() throws IOException {
        stub = new StubServer();
    }

    @AfterEach
    void stopStub() {
        stub.close();
    }

    private DashScopeEmbeddingClient client(String apiKey, int dimensions, int timeoutSeconds) {
        return new DashScopeEmbeddingClient(json, stub.baseUrl() + "/v1", apiKey,
                "text-embedding-v3", dimensions, timeoutSeconds);
    }

    private DashScopeEmbeddingClient client() {
        return client("sk-test", 4, 5);
    }

    /** 造一份 OpenAI 兼容的 embedding 响应：第 k 条向量是 [(start+k)*10, +1, +2, ...]。 */
    private String reply(int count, int dims, int start) {
        ObjectNode root = json.createObjectNode();
        root.put("object", "list");
        root.put("model", "text-embedding-v3");
        ArrayNode data = root.putArray("data");
        for (int i = 0; i < count; i++) {
            ObjectNode item = data.addObject();
            item.put("object", "embedding");
            item.put("index", i);
            ArrayNode vector = item.putArray("embedding");
            for (int d = 0; d < dims; d++) {
                vector.add((start + i) * 10 + d);
            }
        }
        return root.toString();
    }

    // ───────────────────────────── 成功路径 ─────────────────────────────

    @Test
    void embed_请求形状与响应解析() throws IOException {
        stub.respond(req -> new StubServer.Response(200, reply(1, 4, 0)));

        float[] vector = client().embed("深蹲膝盖疼");

        assertThat(vector).containsExactly(0f, 1f, 2f, 3f);
        assertThat(client().model()).isEqualTo("text-embedding-v3");

        assertThat(stub.requests()).hasSize(1);
        StubServer.Request req = stub.lastRequest();
        assertThat(req.method()).isEqualTo("POST");
        assertThat(req.path()).isEqualTo("/v1/embeddings");
        assertThat(req.authorization()).isEqualTo("Bearer sk-test");
        assertThat(req.contentType()).contains("application/json");

        JsonNode body = json.readTree(req.body());
        assertThat(body.path("model").asText()).isEqualTo("text-embedding-v3");
        assertThat(body.path("dimensions").asInt()).isEqualTo(4);
        assertThat(body.path("encoding_format").asText()).isEqualTo("float");
        assertThat(body.path("input").isArray()).isTrue();
        assertThat(body.path("input").size()).isEqualTo(1);
        assertThat(body.path("input").get(0).asText()).isEqualTo("深蹲膝盖疼");
        // key 只走 Authorization，绝不能出现在 body 里（日志/报错回显 body 时会泄漏）
        assertThat(req.body()).doesNotContain("sk-test");
    }

    @Test
    void embedAll_超过10条自动分批且顺序与输入一致() throws IOException {
        List<String> texts = new ArrayList<>();
        for (int i = 0; i < 23; i++) {
            texts.add("文本" + i);
        }
        AtomicInteger nextStart = new AtomicInteger(0);
        stub.respond(req -> {
            JsonNode body = json.readTree(req.body());
            int count = body.path("input").size();
            int start = nextStart.getAndAdd(count);
            return new StubServer.Response(200, reply(count, 4, start));
        });

        List<float[]> vectors = client().embedAll(texts);

        assertThat(vectors).hasSize(23);
        // 第 i 条输入对应的向量首元素 = i*10（顺序错位在这里会立刻暴露）
        for (int i = 0; i < 23; i++) {
            assertThat(vectors.get(i)).containsExactly(i * 10f, i * 10f + 1, i * 10f + 2, i * 10f + 3);
        }

        List<StubServer.Request> reqs = stub.requests();
        assertThat(reqs).hasSize(3);
        List<Integer> batchSizes = new ArrayList<>();
        List<String> allInputs = new ArrayList<>();
        for (StubServer.Request r : reqs) {
            JsonNode input = json.readTree(r.body()).path("input");
            batchSizes.add(input.size());
            for (JsonNode n : input) {
                allInputs.add(n.asText());
            }
        }
        // 10 + 10 + 3；每批都不超过服务商上限
        assertThat(batchSizes).containsExactly(10, 10, 3);
        assertThat(allInputs).containsExactlyElementsOf(texts);
    }

    @Test
    void embedAll_空列表直接返回空且不发请求() {
        assertThat(client().embedAll(List.of())).isEmpty();
        assertThat(client().embedAll(null)).isEmpty();
        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void 响应按_index_归位_不假设_data_数组顺序() throws IOException {
        // 有的兼容实现/网关会打乱 data 顺序；index 才是「这条向量属于第几条输入」的真相
        ObjectNode root = json.createObjectNode();
        ArrayNode data = root.putArray("data");
        ObjectNode second = data.addObject();
        second.put("index", 1);
        second.putArray("embedding").add(100).add(101).add(102).add(103);
        ObjectNode first = data.addObject();
        first.put("index", 0);
        first.putArray("embedding").add(0).add(1).add(2).add(3);
        stub.respond(req -> new StubServer.Response(200, root.toString()));

        List<float[]> vectors = client().embedAll(List.of("甲", "乙"));

        assertThat(vectors.get(0)).containsExactly(0f, 1f, 2f, 3f);
        assertThat(vectors.get(1)).containsExactly(100f, 101f, 102f, 103f);
    }

    // ───────────────────────────── 失败路径 ─────────────────────────────

    @Test
    void 未配置_api_key_直接报可读错误且不发请求() {
        DashScopeEmbeddingClient noKey = client("", 4, 5);
        assertThatThrownBy(() -> noKey.embed("深蹲"))
                .isInstanceOf(EmbeddingException.class)
                .hasMessageContaining("未配置")
                .hasMessageContaining("api-key");
        assertThatThrownBy(() -> noKey.embedAll(List.of("a", "b")))
                .isInstanceOf(EmbeddingException.class)
                .hasMessageContaining("未配置");
        // 只有空白也算没配（env 变量设成空格的情况）
        assertThatThrownBy(() -> client("   ", 4, 5).embed("深蹲"))
                .isInstanceOf(EmbeddingException.class)
                .hasMessageContaining("未配置");
        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void 返回401_翻成中文_保留状态与原文() {
        stub.respond(req -> new StubServer.Response(401,
                "{\"error\":{\"message\":\"Invalid API-key provided.\",\"type\":\"invalid_request_error\"}}"));
        assertThatThrownBy(() -> client().embed("x"))
                .isInstanceOf(EmbeddingException.class)
                .hasMessageContaining("401")
                .hasMessageContaining("API key")
                .hasMessageContaining("DASHSCOPE_API_KEY")
                // 原文必须带上：不同服务商错误体形状不一样，猜不如给原文
                .hasMessageContaining("Invalid API-key provided.");
    }

    @Test
    void 返回429_提示限流而不是裸状态码() {
        stub.respond(req -> new StubServer.Response(429,
                "{\"error\":{\"message\":\"Requests rate limit exceeded\",\"type\":\"rate_limit_error\"}}"));
        assertThatThrownBy(() -> client().embed("x"))
                .isInstanceOf(EmbeddingException.class)
                .hasMessageContaining("429")
                .hasMessageContaining("限流")
                .hasMessageContaining("Requests rate limit exceeded");
    }

    @Test
    void 返回向量维度不符_报期望与实际() {
        stub.respond(req -> new StubServer.Response(200, reply(1, 3, 0)));
        assertThatThrownBy(() -> client("sk-test", 4, 5).embed("x"))
                .isInstanceOf(EmbeddingException.class)
                .hasMessageContaining("维度")
                .hasMessageContaining("4")
                .hasMessageContaining("3");
    }

    @Test
    void 返回条数不符_报期望与实际() {
        stub.respond(req -> new StubServer.Response(200, reply(1, 4, 0)));
        assertThatThrownBy(() -> client().embedAll(List.of("a", "b")))
                .isInstanceOf(EmbeddingException.class)
                .hasMessageContaining("数量")
                .hasMessageContaining("2")
                .hasMessageContaining("1");
    }

    @Test
    void 超时_报秒数而不是裸异常() {
        stub.respond(req -> {
            Thread.sleep(1500);
            return new StubServer.Response(200, reply(1, 4, 0));
        });
        assertThatThrownBy(() -> client("sk-test", 4, 1).embed("x"))
                .isInstanceOf(EmbeddingException.class)
                .hasMessageContaining("超时")
                .hasMessageContaining("1 秒");
    }

    @Test
    void 响应不是_JSON_或缺少_data_时给出可读原因() {
        stub.respond(req -> new StubServer.Response(200, "<html>502 Bad Gateway</html>"));
        assertThatThrownBy(() -> client().embed("x"))
                .isInstanceOf(EmbeddingException.class)
                .hasMessageContaining("JSON")
                .hasMessageContaining("502 Bad Gateway");

        stub.respond(req -> new StubServer.Response(200, "{\"error\":{\"message\":\"model not found\"}}"));
        assertThatThrownBy(() -> client().embed("x"))
                .isInstanceOf(EmbeddingException.class)
                .hasMessageContaining("data")
                .hasMessageContaining("model not found");
    }

    @Test
    void 空白输入属于调用方错误_不发请求() {
        assertThatThrownBy(() -> client().embed(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client().embed("   ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client().embedAll(java.util.Arrays.asList("正常", "  ")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("第 2 条");
        assertThat(stub.requests()).isEmpty();
    }
}
