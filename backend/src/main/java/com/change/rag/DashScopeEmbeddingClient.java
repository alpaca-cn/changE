package com.change.rag;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * DashScope（阿里云百炼）文本向量化客户端，走 OpenAI 兼容的
 * {@code POST {base-url}/embeddings}。
 *
 * <h2>为什么手写 HTTP 而不引 DashScope SDK / LangChain4j</h2>
 *
 * 我们只用到「一个 POST 拿一组向量」这一个接口；引 SDK 要背一整套依赖与版本兼容，且
 * 出问题时错误信息是 SDK 的英文异常，用户看不懂。手写之后每个失败分支都能翻成中文短句
 * （未配置 key / 401 / 429 / 超时 / 维度不符），直接写进文档的 FAILED 原因里。
 *
 * <h2>协议细节（OpenAI 兼容）</h2>
 * <ul>
 *   <li>请求：{@code model}、{@code input}（字符串数组，最多 10 条）、{@code dimensions}、
 *       {@code encoding_format=float}；key 走 {@code Authorization: Bearer ...}，绝不进 body。</li>
 *   <li>回复：{@code data[].embedding} 与 {@code data[].index}。<b>不能假设 data 数组顺序等于
 *       输入顺序</b>：批量接口按 {@code index} 归位，否则向量会悄悄配错文本块（不会报错，
 *       只会让检索质量莫名其妙地差）。</li>
 * </ul>
 *
 * <h2>为什么按 10 条分批</h2>
 *
 * DashScope 的 text-embedding-v3 单次请求最多 10 条输入，超了会被服务端拒绝。文档可能
 * 切成几十上百块，这里内部按 {@link #MAX_BATCH_SIZE} 切批、按顺序拼接结果；任何一批失败
 * 都抛 {@link EmbeddingException}（不会返回半截结果，否则向量和块的下标会对不上）。
 *
 * <h2>构造器不连网</h2>
 *
 * Spring 测试上下文会在没有任何外部服务（甚至没网）时实例化本类；{@link HttpClient} 的
 * 创建不发起连接，第一次 {@code send} 才连。未配置 key 也不在构造期报错——只有真正要
 * 向量化时才抛「未配置」，这样应用能正常启动，用户能先看到「没配 key」这个明确原因。
 */
@Component
public class DashScopeEmbeddingClient implements EmbeddingClient {

    /** DashScope text-embedding-v3 单次最多 10 条输入。 */
    static final int MAX_BATCH_SIZE = 10;

    private static final String DEFAULT_BASE_URL = "https://dashscope.aliyuncs.com/compatible-mode/v1";
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_ERROR_SNIPPET = 300;

    private final ObjectMapper json;
    private final HttpClient http;
    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final int dimensions;
    private final Duration requestTimeout;

    public DashScopeEmbeddingClient(
            ObjectMapper json,
            @Value("${change.rag.embedding.base-url:https://dashscope.aliyuncs.com/compatible-mode/v1}") String baseUrl,
            @Value("${change.rag.embedding.api-key:}") String apiKey,
            @Value("${change.rag.embedding.model:text-embedding-v3}") String model,
            @Value("${change.rag.embedding.dimensions:1024}") int dimensions,
            @Value("${change.rag.embedding.timeout-seconds:30}") int timeoutSeconds) {
        this.json = json;
        this.baseUrl = baseUrl == null || baseUrl.isBlank() ? DEFAULT_BASE_URL : trimTrailingSlash(baseUrl);
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.model = model == null || model.isBlank() ? "text-embedding-v3" : model.trim();
        this.dimensions = dimensions > 0 ? dimensions : 1024;
        this.requestTimeout = Duration.ofSeconds(Math.max(1, timeoutSeconds));
        // 仅创建客户端，不建立任何连接
        this.http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    }

    @Override
    public float[] embed(String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("待向量化文本不能为空");
        }
        requireApiKey();
        return embedBatch(List.of(text)).get(0);
    }

    @Override
    public List<float[]> embedAll(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        // 先把所有输入校验完再发请求：第 5 条是空白时不该已经把前 4 条发出去
        for (int i = 0; i < texts.size(); i++) {
            String t = texts.get(i);
            if (t == null || t.isBlank()) {
                throw new IllegalArgumentException("待向量化文本不能为空（第 " + (i + 1) + " 条）");
            }
        }
        requireApiKey();

        List<float[]> out = new ArrayList<>(texts.size());
        for (int from = 0; from < texts.size(); from += MAX_BATCH_SIZE) {
            int to = Math.min(texts.size(), from + MAX_BATCH_SIZE);
            out.addAll(embedBatch(texts.subList(from, to)));
        }
        return out;
    }

    @Override
    public String model() {
        return model;
    }

    /** 发一批（≤ {@link #MAX_BATCH_SIZE} 条）并解析；顺序与入参一致。 */
    private List<float[]> embedBatch(List<String> batch) {
        ObjectNode body = json.createObjectNode();
        body.put("model", model);
        ArrayNode input = body.putArray("input");
        for (String text : batch) {
            input.add(text);
        }
        body.put("dimensions", dimensions);
        body.put("encoding_format", "float");

        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/embeddings"))
                .timeout(requestTimeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(toJson(body), StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response = send(request);
        if (response.statusCode() / 100 != 2) {
            throw new EmbeddingException(explainStatus(response.statusCode(), response.body()));
        }
        return parseVectors(response.body(), batch.size());
    }

    private HttpResponse<String> send(HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (HttpTimeoutException e) {
            // 超时必须和「连不上」分开说：前者是服务慢/网络慢，后者是地址/网络不通
            throw new EmbeddingException("调用 embedding 超时（超过 " + requestTimeout.toSeconds()
                    + " 秒）：DashScope 没有在限定时间内返回。检查网络，或调大 change.rag.embedding.timeout-seconds。", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EmbeddingException("调用 embedding 时被中断。", e);
        } catch (IOException e) {
            throw new EmbeddingException("连不上 embedding 服务（" + baseUrl + "）：" + e.getMessage(), e);
        }
    }

    /**
     * 解析 {@code data[]}：按 {@code index} 归位、校验条数与每条维度。
     *
     * <p>条数不符、index 越界/重复、维度不符都是「静默错误」的高发区——不校验的话，要么
     * 后续下标错位，要么把 768 维向量写进 1024 维的 ES mapping 才在很远的 Bulk 报错。
     */
    private List<float[]> parseVectors(String responseBody, int expectedCount) {
        JsonNode root;
        try {
            root = json.readTree(responseBody == null ? "" : responseBody);
        } catch (IOException e) {
            throw new EmbeddingException("embedding 服务返回的不是合法 JSON：" + snippet(responseBody), e);
        }
        if (root == null || !root.isObject()) {
            throw new EmbeddingException("embedding 服务返回的不是合法 JSON 对象：" + snippet(responseBody));
        }
        JsonNode data = root.get("data");
        if (data == null || !data.isArray()) {
            String err = root.path("error").path("message").asText("");
            throw new EmbeddingException("embedding 服务没有返回 data 数组"
                    + (err.isBlank() ? "" : "（错误信息：" + err + "）")
                    + "。原文：" + snippet(responseBody));
        }
        if (data.size() != expectedCount) {
            throw new EmbeddingException("embedding 返回的向量数量不符：期望 " + expectedCount
                    + " 条，实际 " + data.size() + " 条。");
        }

        float[][] slots = new float[expectedCount][];
        for (int i = 0; i < data.size(); i++) {
            JsonNode item = data.get(i);
            // 没有 index 字段的兼容实现按数组位置归位；有就按 index 归位
            int index = item.has("index") && item.get("index").isIntegralNumber() ? item.get("index").asInt() : i;
            if (index < 0 || index >= expectedCount) {
                throw new EmbeddingException("embedding 返回的 index 越界：" + index
                        + "（本批共 " + expectedCount + " 条输入）。");
            }
            if (slots[index] != null) {
                throw new EmbeddingException("embedding 返回了重复的 index：" + index + "。");
            }
            slots[index] = parseVector(item.get("embedding"), index);
        }

        List<float[]> out = new ArrayList<>(expectedCount);
        for (int i = 0; i < expectedCount; i++) {
            if (slots[i] == null) {
                throw new EmbeddingException("embedding 返回缺少第 " + (i + 1) + " 条向量（index=" + i + "）。");
            }
            out.add(slots[i]);
        }
        return out;
    }

    private float[] parseVector(JsonNode embedding, int index) {
        if (embedding == null || !embedding.isArray()) {
            throw new EmbeddingException("embedding 返回的第 " + (index + 1) + " 条缺少 embedding 数组。");
        }
        if (embedding.size() != dimensions) {
            throw new EmbeddingException("embedding 返回的向量维度不符：期望 " + dimensions
                    + " 维，实际 " + embedding.size()
                    + " 维（检查 change.rag.embedding.dimensions 是否与模型匹配）。");
        }
        float[] vector = new float[dimensions];
        for (int d = 0; d < dimensions; d++) {
            JsonNode v = embedding.get(d);
            if (v == null || !v.isNumber()) {
                throw new EmbeddingException("embedding 返回的第 " + (index + 1)
                        + " 条向量第 " + d + " 维不是数字。");
            }
            vector[d] = (float) v.asDouble();
        }
        return vector;
    }

    private void requireApiKey() {
        if (apiKey.isEmpty()) {
            throw new EmbeddingException("未配置 DashScope embedding API key（change.rag.embedding.api-key / "
                    + "环境变量 DASHSCOPE_API_KEY），无法生成向量。");
        }
    }

    /**
     * 把 HTTP 错误翻成一句人能读懂的话。
     *
     * <p>401/429/404 是最常见的三类：key 错、限流、base-url 或 model 写错。原文也带上——
     * 不同服务商的错误体形状各异，猜不如给原文（截断到 300 字，避免把整页 HTML 写进 error 列）。
     */
    private String explainStatus(int status, String body) {
        String hint = switch (status) {
            case 401, 403 -> "API key 不对或没有权限。请检查 change.rag.embedding.api-key（环境变量 DASHSCOPE_API_KEY）。";
            case 404 -> "接口或模型不存在。检查 base-url 是否以 /compatible-mode/v1 结尾，以及 model 名是否还有效。";
            case 429 -> "被限流了（或额度用尽），等一会儿再重试。";
            case 400 -> "请求被拒绝。常见原因：模型名不对、单条文本超过模型上下文、dimensions 不被该模型支持。";
            default -> status / 100 == 5 ? "DashScope 服务端错误，稍后重试。" : "请求失败。";
        };
        return "调用 DashScope embedding 失败（HTTP " + status + "）：" + hint + " 原文：" + snippet(body);
    }

    private String toJson(JsonNode node) {
        try {
            return json.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            // ObjectNode 里全是 JSON 节点，序列化不会真的失败；真失败属于编码错误，不静默吞
            throw new IllegalStateException("序列化 embedding 请求体失败", e);
        }
    }

    private static String snippet(String body) {
        String s = body == null ? "" : body.strip();
        return s.length() <= MAX_ERROR_SNIPPET ? s : s.substring(0, MAX_ERROR_SNIPPET) + "…";
    }

    private static String trimTrailingSlash(String s) {
        String out = s.trim();
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }
}
