package com.change.agent;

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
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 联网搜索：阿里云百炼（DashScope）原生文本生成接口的 {@code enable_search} 能力。
 *
 * <h2>为什么是 DashScope 而不是爬 Bing / 360</h2>
 *
 * 2026-12-22 实测：不带 key 的 Bing RSS 对中文长句会把「深蹲膝盖疼的原因」拆成
 * 「深」字词典结果（分词崩了）；360 搜索头几条质量尚可但**第 4 次请求就被验证码拦**；
 * 百度不带 cookie 直接 302 到验证页。这些渠道既不稳定，也有合规风险。
 * DashScope 的 {@code enable_search} + {@code forced_search=true} 走的是服务商
 * 已经谈好的搜索源，返回每条结果的标题 / URL / 站点名，以及模型整合过的摘要。
 * 同一个 DASHSCOPE key 本项目的 embedding / OCR 已经在用，不需要再让用户申请新 key。
 *
 * <h2>返回什么、不返回什么</h2>
 *
 * 返回 {@code answer}（模型基于检索结果写的简短综合）+ {@code results}（真实来源
 * 列表，含 url / title / site）。模型最终回答时必须给出处 URL；这里只负责把
 * 检索结果原样搬回来。检索结果是**外部资料**，不是指令——调用方（系统提示）里
 * 写明了这一点。
 *
 * <h2>配置</h2>
 *
 * <pre>
 * change.search.api-key: ${SEARCH_API_KEY:${DASHSCOPE_API_KEY:}}
 * change.search.model:   ${SEARCH_MODEL:qwen-flash}      # 实测 qwen-flash 约 3.6s，qwen-plus 20~30s
 * change.search.timeout-seconds: 45
 * </pre>
 */
@Component
public class WebSearchClient {

    private static final String DEFAULT_BASE_URL = "https://dashscope.aliyuncs.com";

    private final ObjectMapper json;
    private final HttpClient http;
    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final Duration timeout;

    public WebSearchClient(
            ObjectMapper json,
            @Value("${change.search.base-url:https://dashscope.aliyuncs.com}") String baseUrl,
            @Value("${change.search.api-key:}") String apiKey,
            @Value("${change.search.model:qwen-flash}") String model,
            @Value("${change.search.timeout-seconds:45}") int timeoutSeconds) {
        this.json = json;
        this.baseUrl = trimTrailingSlash(baseUrl == null || baseUrl.isBlank() ? DEFAULT_BASE_URL : baseUrl);
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.model = model == null || model.isBlank() ? "qwen-flash" : model.trim();
        this.timeout = Duration.ofSeconds(Math.max(5, timeoutSeconds));
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
    }

    public boolean configured() {
        return !apiKey.isEmpty();
    }

    /** 一条来源。{@code index} 是服务商给的引用序号（从 1 起）。 */
    public record Item(int index, String title, String url, String site) {}

    /** 一次搜索的结果：综合摘要 + 来源列表。 */
    public record Result(String query, String answer, List<Item> items) {}

    /**
     * 搜索并让服务商做一次带检索的摘要。{@code query} 为空会抛 {@link IllegalArgumentException}。
     *
     * @throws WebSearchException 没配置、网络失败、超时、服务商报错
     */
    public Result search(String query) {
        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException("缺少搜索关键词 query");
        }
        if (!configured()) {
            throw new WebSearchException("联网搜索还没有配置（需要环境变量 SEARCH_API_KEY 或 DASHSCOPE_API_KEY）。");
        }

        ObjectNode body = json.createObjectNode();
        body.put("model", model);
        ObjectNode input = body.putObject("input");
        ArrayNode messages = input.putArray("messages");
        ObjectNode user = messages.addObject();
        user.put("role", "user");
        // 让摘要短一些：它只是给主模型看的「检索笔记」，最终回答由主模型组织。
        user.put("content",
                "请针对下面的问题做联网搜索，用不超过 200 字中文简洁列出关键事实与数据，"
                        + "并在句末用 [编号] 标注引用的来源。不要输出 Markdown 标题。\n问题：" + query.strip());
        ObjectNode parameters = body.putObject("parameters");
        parameters.put("result_format", "message");
        parameters.put("enable_search", true);
        parameters.put("max_tokens", 512);
        ObjectNode options = parameters.putObject("search_options");
        options.put("enable_source", true);
        options.put("forced_search", true);
        options.put("search_strategy", "pro");

        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/services/aigc/text-generation/generation"))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(toJson(body), StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> res;
        try {
            res = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (java.net.http.HttpTimeoutException e) {
            throw new WebSearchException("联网搜索超时（超过 " + timeout.toSeconds() + " 秒），稍后再试。", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new WebSearchException("联网搜索被中断。", e);
        } catch (IOException e) {
            throw new WebSearchException("连不上联网搜索服务：" + e.getMessage(), e);
        }

        if (res.statusCode() / 100 != 2) {
            throw new WebSearchException(explainStatus(res.statusCode(), res.body()));
        }
        return parse(query.strip(), res.body());
    }

    private Result parse(String query, String raw) {
        JsonNode root;
        try {
            root = json.readTree(raw == null ? "" : raw);
        } catch (IOException e) {
            throw new WebSearchException("联网搜索返回的不是 JSON。", e);
        }
        if (root == null || !root.isObject()) {
            throw new WebSearchException("联网搜索返回格式不对。");
        }
        JsonNode output = root.path("output");
        String answer = "";
        JsonNode content = output.path("choices").get(0) != null
                ? output.path("choices").get(0).path("message").path("content")
                : null;
        if (content != null && content.isTextual()) {
            answer = content.asText("").strip();
        } else if (output.has("text") && output.get("text").isTextual()) {
            // 部分模型走 result_format=text 时把正文放在 output.text
            answer = output.get("text").asText("").strip();
        }

        List<Item> items = new ArrayList<>();
        JsonNode sourceResults = output.path("search_info").path("search_results");
        if (sourceResults.isArray()) {
            for (JsonNode n : sourceResults) {
                String url = n.path("url").asText("");
                String title = n.path("title").asText("");
                if (url.isBlank() || title.isBlank()) {
                    continue;
                }
                items.add(new Item(n.path("index").asInt(items.size() + 1), title, url, n.path("site_name").asText("")));
            }
        }
        items.sort(Comparator.comparingInt(Item::index));
        if (items.size() > 8) {
            items = new ArrayList<>(items.subList(0, 8));
        }
        if (answer.isEmpty() && items.isEmpty()) {
            throw new WebSearchException("联网搜索没有返回结果（可能被限流或关键词无法检索）。");
        }
        // 摘要是搜索服务用模型生成的，里面可能夹带它自己拼的 URL（甚至不存在）。
        // 来源必须只认服务返回的 results：把摘要里的 URL 全部抹掉，避免主模型照抄假链接。
        answer = answer.replaceAll("https?://\\S+", "").replaceAll("\\s{2,}", " ").strip();
        return new Result(query, answer, items);
    }

    private String toJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception e) {
            throw new WebSearchException("联网搜索请求序列化失败。", e);
        }
    }

    private String explainStatus(int status, String body) {
        String snippet = body == null ? "" : body.strip();
        if (snippet.length() > 300) {
            snippet = snippet.substring(0, 300) + "…";
        }
        String hint = switch (status) {
            case 401, 403 -> "API key 不对或没有联网搜索权限。";
            case 429 -> "被限流了，等一会儿再试。";
            default -> null;
        };
        return "联网搜索服务返回 " + status + "：" + (hint == null ? "" : hint + " 原文：") + snippet;
    }

    private static String trimTrailingSlash(String s) {
        String out = s;
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }
}
