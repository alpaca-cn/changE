package com.change.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 视觉 OCR 客户端的协议契约测试：真实 HttpClient → 本地 {@link StubServer}。
 *
 * <p>要锁住：
 * <ol>
 *   <li>请求是 OpenAI 兼容多模态 chat/completions：model + user content parts（text 在前、
 *       image_url 在后），图片以 {@code data:{mime};base64,...} 内联；key 只在 Authorization。</li>
 *   <li>响应取 {@code choices[0].message.content} 并 trim；空内容返回空串（由 Processor 判定
 *       「图片里没有识别到文字」）。</li>
 *   <li>未配置 key：{@code configured()=false} 且 {@code extractText} 抛带「未配置 OCR」的
 *       {@link OcrException}；401/429/超时/非 JSON/错误体都翻成中文可读原因。</li>
 * </ol>
 */
class VisionOcrClientTest {

    /** 一小段假 PNG 字节（含非 ASCII 字节，验证 base64 编码无损）。 */
    private static final byte[] IMAGE = new byte[]{(byte) 0x89, 'P', 'N', 'G', 1, 2, 3, 4, (byte) 0xFF};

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

    private VisionOcrClient client(String apiKey, int timeoutSeconds) {
        return new VisionOcrClient(json, stub.baseUrl() + "/v1", apiKey, "qwen-vl-ocr", timeoutSeconds);
    }

    private VisionOcrClient client() {
        return client("sk-ocr", 5);
    }

    private static String chatReply(String content) {
        return "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":"
                + "\"" + content + "\"}}]}";
    }

    // ───────────────────────────── 成功路径 ─────────────────────────────

    @Test
    void 识别成功_请求是_OpenAI_兼容多模态形状() throws IOException {
        stub.respond(req -> new StubServer.Response(200,
                "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"  第一行\\n第二行  \"}}]}"));
        VisionOcrClient c = client();
        assertThat(c.configured()).isTrue();

        String text = c.extractText(IMAGE, "image/png");

        // 首尾空白被 trim（模型偶尔加空行）
        assertThat(text).isEqualTo("第一行\n第二行");

        assertThat(stub.requests()).hasSize(1);
        StubServer.Request req = stub.lastRequest();
        assertThat(req.method()).isEqualTo("POST");
        assertThat(req.path()).isEqualTo("/v1/chat/completions");
        assertThat(req.authorization()).isEqualTo("Bearer sk-ocr");
        assertThat(req.contentType()).contains("application/json");

        JsonNode body = json.readTree(req.body());
        assertThat(body.path("model").asText()).isEqualTo("qwen-vl-ocr");
        assertThat(body.path("messages").size()).isEqualTo(1);
        JsonNode message = body.path("messages").get(0);
        assertThat(message.path("role").asText()).isEqualTo("user");

        JsonNode parts = message.path("content");
        assertThat(parts.isArray()).isTrue();
        assertThat(parts.size()).isEqualTo(2);
        // 文字 part 在前、图片 part 在后
        assertThat(parts.get(0).path("type").asText()).isEqualTo("text");
        assertThat(parts.get(0).path("text").asText())
                .isEqualTo("提取图片中所有文字，按原顺序输出纯文本，不要解释");
        assertThat(parts.get(1).path("type").asText()).isEqualTo("image_url");
        String expectedUrl = "data:image/png;base64," + Base64.getEncoder().encodeToString(IMAGE);
        assertThat(parts.get(1).path("image_url").path("url").asText()).isEqualTo(expectedUrl);
        // key 只走 Authorization，不进 body
        assertThat(req.body()).doesNotContain("sk-ocr");
    }

    @Test
    void 图片用_data_url_内联_不依赖外网可访问的_URL() throws IOException {
        stub.respond(req -> new StubServer.Response(200, chatReply("字")));
        client().extractText(IMAGE, "image/jpeg");
        String body = stub.lastRequest().body();
        // url 必须是 data:...;base64,...，不能是 http(s) 链接（模型服务拉不到内网 MinIO）
        String url = json.readTree(body).path("messages").get(0).path("content").get(1)
                .path("image_url").path("url").asText();
        assertThat(url).startsWith("data:image/jpeg;base64,");
        assertThat(url).doesNotStartWith("http");
        assertThat(url.substring("data:image/jpeg;base64,".length()))
                .isEqualTo(Base64.getEncoder().encodeToString(IMAGE));
    }

    @Test
    void contentType_为空或带参数时规范化_非图片类型按_jpeg_兜底() throws IOException {
        stub.respond(req -> new StubServer.Response(200, chatReply("字")));
        VisionOcrClient c = client();

        c.extractText(IMAGE, null);
        c.extractText(IMAGE, "   ");
        c.extractText(IMAGE, "image/png; charset=binary");
        c.extractText(IMAGE, "application/octet-stream");
        c.extractText(IMAGE, "IMAGE/WEBP");

        List<StubServer.Request> reqs = stub.requests();
        assertThat(reqs).hasSize(5);
        assertThat(imageUrl(reqs.get(0))).startsWith("data:image/jpeg;base64,");
        assertThat(imageUrl(reqs.get(1))).startsWith("data:image/jpeg;base64,");
        // 带 charset 的不能原样拼进 data URL，否则 MIME 解析会坏
        assertThat(imageUrl(reqs.get(2))).startsWith("data:image/png;base64,");
        // 上传链路可能把图片标成 octet-stream；原样发会被模型以格式不支持拒绝
        assertThat(imageUrl(reqs.get(3))).startsWith("data:image/jpeg;base64,");
        assertThat(imageUrl(reqs.get(4))).startsWith("data:image/webp;base64,");
    }

    @Test
    void 空内容或_null_内容返回空串_交给_Processor_判失败() throws IOException {
        stub.respond(req -> new StubServer.Response(200, chatReply("")));
        assertThat(client().extractText(IMAGE, "image/png")).isEmpty();

        stub.respond(req -> new StubServer.Response(200,
                "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":null}}]}"));
        assertThat(client().extractText(IMAGE, "image/png")).isEmpty();
    }

    @Test
    void content_为_parts_数组时也能拼出文本() throws IOException {
        // 部分兼容实现把 content 也返回成 parts 数组；不兼容的话会白跑一次 OCR 拿到空正文
        stub.respond(req -> new StubServer.Response(200,
                "{\"choices\":[{\"message\":{\"content\":[{\"type\":\"text\",\"text\":\"第一段\"},"
                        + "{\"type\":\"text\",\"text\":\"第二段\"}]}}]}"));
        assertThat(client().extractText(IMAGE, "image/png")).isEqualTo("第一段第二段");
    }

    // ───────────────────────────── 失败路径 ─────────────────────────────

    @Test
    void 未配置_key_configured_为_false_且抛未配置_OCR() {
        VisionOcrClient noKey = client("", 5);
        assertThat(noKey.configured()).isFalse();
        assertThatThrownBy(() -> noKey.extractText(IMAGE, "image/png"))
                .isInstanceOf(OcrException.class)
                .hasMessageContaining("未配置 OCR");
        assertThat(client("   ", 5).configured()).isFalse();
        // 未配置时不该发出任何请求（发出去只会拿到 401，还把错误原因带偏）
        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void 返回401_翻成中文_保留状态与原文() {
        stub.respond(req -> new StubServer.Response(401,
                "{\"error\":{\"message\":\"Invalid API-key provided.\"}}"));
        assertThatThrownBy(() -> client().extractText(IMAGE, "image/png"))
                .isInstanceOf(OcrException.class)
                .hasMessageContaining("401")
                .hasMessageContaining("API key")
                .hasMessageContaining("OCR_API_KEY")
                .hasMessageContaining("Invalid API-key provided.");
    }

    @Test
    void 返回429与400_分别提示限流与图片被拒() {
        stub.respond(req -> new StubServer.Response(429,
                "{\"error\":{\"message\":\"Requests rate limit exceeded\"}}"));
        assertThatThrownBy(() -> client().extractText(IMAGE, "image/png"))
                .isInstanceOf(OcrException.class)
                .hasMessageContaining("429")
                .hasMessageContaining("限流")
                .hasMessageContaining("Requests rate limit exceeded");

        stub.respond(req -> new StubServer.Response(400,
                "{\"error\":{\"message\":\"image format not supported\"}}"));
        assertThatThrownBy(() -> client().extractText(IMAGE, "image/png"))
                .isInstanceOf(OcrException.class)
                .hasMessageContaining("400")
                .hasMessageContaining("图片")
                .hasMessageContaining("image format not supported");
    }

    @Test
    void 超时_报秒数而不是裸异常() {
        stub.respond(req -> {
            Thread.sleep(1500);
            return new StubServer.Response(200, chatReply("字"));
        });
        assertThatThrownBy(() -> client("sk-ocr", 1).extractText(IMAGE, "image/png"))
                .isInstanceOf(OcrException.class)
                .hasMessageContaining("超时")
                .hasMessageContaining("1 秒");
    }

    @Test
    void 响应非_JSON_或没有_choices_时给出可读原因() {
        stub.respond(req -> new StubServer.Response(200, "<html>502 Bad Gateway</html>"));
        assertThatThrownBy(() -> client().extractText(IMAGE, "image/png"))
                .isInstanceOf(OcrException.class)
                .hasMessageContaining("JSON")
                .hasMessageContaining("502 Bad Gateway");

        // 200 但 body 里是错误（有的网关这么干）：要把 error.message 带出来
        stub.respond(req -> new StubServer.Response(200,
                "{\"error\":{\"message\":\"image too large\"}}"));
        assertThatThrownBy(() -> client().extractText(IMAGE, "image/png"))
                .isInstanceOf(OcrException.class)
                .hasMessageContaining("image too large");

        stub.respond(req -> new StubServer.Response(200, "{\"choices\":[]}"));
        assertThatThrownBy(() -> client().extractText(IMAGE, "image/png"))
                .isInstanceOf(OcrException.class)
                .hasMessageContaining("choices");
    }

    @Test
    void 空图片字节属于调用方错误_不发请求() {
        assertThatThrownBy(() -> client().extractText(null, "image/png"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client().extractText(new byte[0], "image/png"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(stub.requests()).isEmpty();
    }

    private String imageUrl(StubServer.Request req) throws IOException {
        return json.readTree(req.body()).path("messages").get(0).path("content").get(1)
                .path("image_url").path("url").asText();
    }
}
