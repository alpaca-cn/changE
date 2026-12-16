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
import java.util.Base64;
import java.util.Locale;

/**
 * 视觉 OCR 客户端：把图片交给通义千问 OCR 模型（默认 {@code qwen-vl-ocr}），
 * 走 OpenAI 兼容的 {@code POST {base-url}/chat/completions} 多模态接口。
 *
 * <h2>为什么用视觉模型 OCR，而不是 Tesseract</h2>
 *
 * Tesseract 需要装原生二进制 + 中文语言包，分发给别人的桌面端/服务器都要额外装依赖，
 * 且对手写/倾斜/表格照片效果差；qwen-vl-ocr 一个 HTTP 调用就能识别并保持阅读顺序。
 * 代价是图片文档必须联网且有 key——没配时 {@link #configured()} 为 false，由
 * {@code DocumentProcessor} 给出「未配置 OCR」的明确失败原因。
 *
 * <h2>请求形状</h2>
 * <pre>{@code
 * {
 *   "model": "qwen-vl-ocr",
 *   "messages": [{
 *     "role": "user",
 *     "content": [
 *       {"type": "text", "text": "提取图片中所有文字，按原顺序输出纯文本，不要解释"},
 *       {"type": "image_url", "image_url": {"url": "data:image/png;base64,...."}}
 *     ]
 *   }]
 * }
 * }</pre>
 *
 * <p>文字 part 在前、图片 part 在后（和 Agent 多模态消息同一约定：有些提供方对顺序敏感）。
 * 图片必须用 data URL 内联：MinIO 的预签名 URL 有有效期且公网不可达，模型服务拉不到。
 * prompt 明确要「纯文本、不要解释」，否则模型会输出「图片中的文字是：……」之类包装，正文
 * 被污染后分块/检索都会被带偏。
 *
 * <h2>构造器不连网</h2>
 *
 * 同 {@link DashScopeEmbeddingClient}：Spring 测试上下文会在没有外部服务时实例化本类，
 * 所以构造期只保存配置、创建 {@link HttpClient}（不建连接）；未配置 key 也不报错，只让
 * {@link #configured()} 返回 false，等到真正识别时才抛 {@link OcrException}。
 */
@Component
public class VisionOcrClient implements OcrClient {

    /** 给 OCR 模型的指令。要求「按原顺序、纯文本、不要解释」，避免输出包装语污染正文。 */
    static final String OCR_PROMPT = "提取图片中所有文字，按原顺序输出纯文本，不要解释";

    private static final String DEFAULT_BASE_URL = "https://dashscope.aliyuncs.com/compatible-mode/v1";
    private static final String DEFAULT_CONTENT_TYPE = "image/jpeg";
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_ERROR_SNIPPET = 300;

    private final ObjectMapper json;
    private final HttpClient http;
    private final String baseUrl;
    private final String apiKey;
    private final String model;
    private final Duration requestTimeout;

    public VisionOcrClient(
            ObjectMapper json,
            @Value("${change.rag.ocr.base-url:https://dashscope.aliyuncs.com/compatible-mode/v1}") String baseUrl,
            @Value("${change.rag.ocr.api-key:}") String apiKey,
            @Value("${change.rag.ocr.model:qwen-vl-ocr}") String model,
            @Value("${change.rag.ocr.timeout-seconds:60}") int timeoutSeconds) {
        this.json = json;
        this.baseUrl = baseUrl == null || baseUrl.isBlank() ? DEFAULT_BASE_URL : trimTrailingSlash(baseUrl);
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.model = model == null || model.isBlank() ? "qwen-vl-ocr" : model.trim();
        // OCR 比普通对话慢（一张大图可能十几秒），默认给 60 秒；1 秒是下限，防止配置成 0 变成立即超时
        this.requestTimeout = Duration.ofSeconds(Math.max(1, timeoutSeconds));
        // 仅创建客户端，不建立任何连接
        this.http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    }

    @Override
    public boolean configured() {
        return !apiKey.isEmpty() && !baseUrl.isEmpty();
    }

    @Override
    public String extractText(byte[] imageBytes, String contentType) {
        if (!configured()) {
            throw new OcrException("未配置 OCR 服务（change.rag.ocr.api-key / 环境变量 OCR_API_KEY 或 "
                    + "DASHSCOPE_API_KEY），无法识别图片文字。");
        }
        if (imageBytes == null || imageBytes.length == 0) {
            throw new IllegalArgumentException("图片内容为空，无法进行 OCR。");
        }

        String mime = normalizeContentType(contentType);
        // 必须内联 base64：外部模型服务访问不到内网 MinIO，预签名 URL 也带有效期
        String dataUrl = "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(imageBytes);

        ObjectNode body = json.createObjectNode();
        body.put("model", model);
        ArrayNode messages = body.putArray("messages");
        ObjectNode user = messages.addObject();
        user.put("role", "user");
        ArrayNode parts = user.putArray("content");
        ObjectNode textPart = parts.addObject();
        textPart.put("type", "text");
        textPart.put("text", OCR_PROMPT);
        ObjectNode imagePart = parts.addObject();
        imagePart.put("type", "image_url");
        imagePart.putObject("image_url").put("url", dataUrl);

        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/chat/completions"))
                .timeout(requestTimeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(toJson(body), StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response = send(request);
        if (response.statusCode() / 100 != 2) {
            throw new OcrException(explainStatus(response.statusCode(), response.body()));
        }
        return parseText(response.body());
    }

    private HttpResponse<String> send(HttpRequest request) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (HttpTimeoutException e) {
            throw new OcrException("OCR 识别超时（超过 " + requestTimeout.toSeconds()
                    + " 秒）：图片较大或服务繁忙。稍后重试，或调大 change.rag.ocr.timeout-seconds。", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OcrException("调用 OCR 时被中断。", e);
        } catch (IOException e) {
            throw new OcrException("连不上 OCR 服务（" + baseUrl + "）：" + e.getMessage(), e);
        }
    }

    /**
     * 解析 {@code choices[0].message.content}。
     *
     * <p>正常情况下 content 是字符串；部分兼容实现会返回 content parts 数组，这里也兼容
     * （把其中的 text 拼起来）。响应里没有 choices 时，把 {@code error.message} 带出来，
     * 否则只会看到一句「没有 choices」而不知道模型为什么拒绝。
     *
     * <p>返回前 trim：模型偶尔在首尾加空行；空内容返回空串（图片里确实没字），由调用方
     * （Processor）决定是否算失败。
     */
    private String parseText(String responseBody) {
        JsonNode root;
        try {
            root = json.readTree(responseBody == null ? "" : responseBody);
        } catch (IOException e) {
            throw new OcrException("OCR 服务返回的不是合法 JSON：" + snippet(responseBody), e);
        }
        if (root == null || !root.isObject()) {
            throw new OcrException("OCR 服务返回的不是合法 JSON 对象：" + snippet(responseBody));
        }
        JsonNode choices = root.get("choices");
        if (choices == null || !choices.isArray() || choices.isEmpty()) {
            String err = root.path("error").path("message").asText("");
            throw new OcrException(err.isBlank()
                    ? "OCR 服务没有返回 choices，无法读取识别结果。原文：" + snippet(responseBody)
                    : "OCR 服务报错：" + err);
        }
        JsonNode content = choices.get(0).path("message").path("content");
        String text;
        if (content.isTextual()) {
            text = content.asText();
        } else if (content.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode part : content) {
                if (part.isTextual()) {
                    sb.append(part.asText());
                } else if (part.has("text") && part.get("text").isTextual()) {
                    sb.append(part.get("text").asText());
                }
            }
            text = sb.toString();
        } else {
            // content 缺失/null：当作没识别出文字，交给 Processor 报「图片里没有识别到文字」
            text = "";
        }
        return text.trim();
    }

    /**
     * 规范化图片 MIME：取分号前的类型（{@code image/png; charset=binary} 这种不能原样拼进
     * data URL），转小写；为空或不是 {@code image/*} 时按 JPEG 兜底——某些上传链路会把图片
     * 标成 {@code application/octet-stream}，原样发出会被模型以「不支持的图片格式」拒绝。
     */
    static String normalizeContentType(String contentType) {
        if (contentType == null) {
            return DEFAULT_CONTENT_TYPE;
        }
        int semi = contentType.indexOf(';');
        String mime = (semi >= 0 ? contentType.substring(0, semi) : contentType).trim().toLowerCase(Locale.ROOT);
        if (mime.isEmpty() || !mime.startsWith("image/")) {
            return DEFAULT_CONTENT_TYPE;
        }
        return mime;
    }

    /**
     * 把 HTTP 错误翻成中文短句。401/429/400 是三类最常见：key 错、限流、图片被拒（格式/大小/
     * 模型名）。原文截断到 300 字并带上，方便判断是「图片太大」还是「模型下线」。
     */
    private String explainStatus(int status, String body) {
        String hint = switch (status) {
            case 401, 403 -> "API key 不对或没有权限。请检查 change.rag.ocr.api-key（环境变量 OCR_API_KEY / DASHSCOPE_API_KEY）。";
            case 404 -> "接口或模型不存在。检查 base-url 是否以 /compatible-mode/v1 结尾，以及 model 名是否还有效。";
            case 429 -> "被限流了（或额度用尽），等一会儿再重试。";
            case 400 -> "请求被拒绝。常见原因：图片格式/大小不被支持、图片里没有可识别内容、模型不支持该参数。";
            case 413 -> "图片太大了，服务端拒绝接收。压缩/降低分辨率后重试。";
            default -> status / 100 == 5 ? "OCR 服务端错误，稍后重试。" : "请求失败。";
        };
        return "OCR 识别失败（HTTP " + status + "）：" + hint + " 原文：" + snippet(body);
    }

    private String toJson(JsonNode node) {
        try {
            return json.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("序列化 OCR 请求体失败", e);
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
