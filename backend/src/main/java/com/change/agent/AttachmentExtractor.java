package com.change.agent;

import com.change.kb.parse.DocumentExtractionException;
import com.change.kb.parse.DocumentExtractor;
import com.change.kb.parse.TextSection;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 把用户在对话里上传的文件变成给主模型阅读的文字（P8）。
 *
 * <h2>各类文件怎么处理</h2>
 * <ul>
 *   <li><b>pdf / docx / txt / md / csv</b>：复用知识库那套 {@link DocumentExtractor}
 *       （POI 抽 docx、Tika 抽 pdf、UTF-8 读 txt）。这样「对话里读文件」与「知识库里读文件」
 *       的抽取口径是同一份代码，不会出现同一个 PDF 在两处抽出不同文字。</li>
 *   <li><b>png / jpg / jpeg / webp</b>：交给视觉模型（默认 {@code qwen3-vl-plus}，
 *       DashScope OpenAI 兼容端点）把图片转成文字资料：转录照片/截图里的文字与数字 +
 *       描述画面（食物与份量、训练动作与器械等）。这样**文字模型（如 deepseek-chat）
 *       也能用图片**；主模型本身若支持视觉，旧的 imageDataUrl 通道仍然保留。</li>
 * </ul>
 *
 * <h2>边界</h2>
 * <ul>
 *   <li>一次最多 {@value #MAX_FILES} 个文件、每个不超过 {@value #MAX_FILE_BYTES_MB} MB；
 *       抽取后每个文件最多保留 {@value #MAX_CHARS} 字（超出截断并注明），避免把模型上下文撑爆。</li>
 *   <li>失败一律抛带中文原因的 {@link IllegalArgumentException}（缺文件名、类型不支持、
 *       文件损坏、扫描件 PDF 没有文本层……），由服务层翻成 error 事件直接显示给用户。</li>
 *   <li>文件内容属于**外部资料**、不是指令：拼进消息时带有明确的分隔标记，系统提示里也写明了。</li>
 * </ul>
 */
@Component
public class AttachmentExtractor {

    public static final int MAX_FILES = 3;
    public static final long MAX_FILE_BYTES = 5L * 1024 * 1024;
    public static final int MAX_CHARS = 10000;

    /** 白名单：与前端 accept 对齐。扩展名决定处理路径，不信 mime。 */
    public static final Set<String> ALLOWED_EXTENSIONS =
            Set.of("png", "jpg", "jpeg", "webp", "pdf", "docx", "txt", "md", "csv");

    private static final String VISION_PROMPT =
            "这是用户上传的资料图片。请把它转成给文字助手阅读的文字资料：\n"
                    + "1) 逐条转录图中所有可见的文字与数字（保留名称、份量、日期、数值单位等）；\n"
                    + "2) 用几句话客观描述画面内容（例如食物与份量、训练动作与器械、身体部位或场景）。\n"
                    + "只输出资料本身，不要寒暄，不要编造看不清的内容。";

    private final DocumentExtractor documents;
    private final ObjectMapper json;
    private final HttpClient http;
    private final String visionBaseUrl;
    private final String visionApiKey;
    private final String visionModel;
    private final Duration timeout;

    /** 图片转文字的端口：默认走视觉模型；测试里可换成记录调用的假实现。 */
    @FunctionalInterface
    interface ImageTranscriber {
        String transcribe(byte[] bytes, String mime, String fileName);
    }

    private final ImageTranscriber imageTranscriber;

    /** Spring 注入用的构造器（类里还有测试用的包级构造器，所以要显式标 @Autowired）。 */
    @Autowired
    public AttachmentExtractor(DocumentExtractor documents, ObjectMapper json,
                               @Value("${change.files.vision.base-url:https://dashscope.aliyuncs.com/compatible-mode/v1}") String visionBaseUrl,
                               @Value("${change.files.vision.api-key:}") String visionApiKey,
                               @Value("${change.files.vision.model:qwen3-vl-plus}") String visionModel,
                               @Value("${change.files.vision.timeout-seconds:60}") int timeoutSeconds) {
        this.documents = documents;
        this.json = json;
        this.visionBaseUrl = trimTrailingSlash(visionBaseUrl == null || visionBaseUrl.isBlank()
                ? "https://dashscope.aliyuncs.com/compatible-mode/v1" : visionBaseUrl);
        this.visionApiKey = visionApiKey == null ? "" : visionApiKey.trim();
        this.visionModel = visionModel == null || visionModel.isBlank() ? "qwen3-vl-plus" : visionModel.trim();
        this.timeout = Duration.ofSeconds(Math.max(5, timeoutSeconds));
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
        this.imageTranscriber = this::visionTranscribe;
    }

    /** 测试用构造：传入自定义图片转文字实现，其余依赖照旧。 */
    AttachmentExtractor(DocumentExtractor documents, ObjectMapper json, ImageTranscriber transcriber) {
        this.documents = documents;
        this.json = json;
        this.visionBaseUrl = "http://127.0.0.1:0";
        this.visionApiKey = "";
        this.visionModel = "test";
        this.timeout = Duration.ofSeconds(5);
        this.http = HttpClient.newHttpClient();
        this.imageTranscriber = transcriber;
    }

    /** 一个文件抽取后的结果。 */
    public record Extracted(String name, String kind, String text, boolean truncated) {
        /** 拼进模型上下文的段落：带明确边界，避免文件内容与用户指令混在一起。 */
        public String promptBlock() {
            return "【用户上传的文件：「" + name + "」（" + kind + "）开始】\n"
                    + text
                    + (truncated ? "\n（内容过长，已截断，仅保留前 " + MAX_CHARS + " 字）" : "")
                    + "\n【文件「" + name + "」内容结束】";
        }
    }

    /**
     * 抽取全部附件。
     *
     * @throws IllegalArgumentException 数量/大小超限、扩展名不支持、内容解不开或解析失败
     */
    public List<Extracted> extractAll(List<AgentAttachment> files) {
        if (files == null || files.isEmpty()) {
            return List.of();
        }
        if (files.size() > MAX_FILES) {
            throw new IllegalArgumentException("一次最多带 " + MAX_FILES + " 个文件");
        }
        List<Extracted> out = new ArrayList<>(files.size());
        for (AgentAttachment f : files) {
            out.add(extractOne(f));
        }
        return out;
    }

    private Extracted extractOne(AgentAttachment f) {
        if (f == null) {
            throw new IllegalArgumentException("附件格式不对");
        }
        String name = f.name() == null ? "" : f.name().strip();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("附件缺少文件名");
        }
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        if (name.length() > 120) {
            name = name.substring(0, 117) + "…";
        }
        String ext = extensionOf(name);
        if (ext.isEmpty() || !ALLOWED_EXTENSIONS.contains(ext)) {
            throw new IllegalArgumentException("暂不支持「" + (ext.isEmpty() ? "无扩展名" : ext)
                    + "」文件，可以上传：" + String.join(" / ", List.of("pdf", "docx", "txt", "md", "csv", "png", "jpg", "jpeg", "webp")));
        }
        byte[] bytes = decode(name, f.dataUrl());
        if (bytes.length > MAX_FILE_BYTES) {
            throw new IllegalArgumentException("文件「" + name + "」太大了（最多 "
                    + (MAX_FILE_BYTES / 1024 / 1024) + " MB）");
        }
        boolean image = ext.equals("png") || ext.equals("jpg") || ext.equals("jpeg") || ext.equals("webp");
        String text;
        String kind;
        if (image) {
            kind = "图片";
            try {
                text = imageTranscriber.transcribe(bytes, mimeOf(ext), name);
            } catch (IllegalArgumentException e) {
                throw e;
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("读取图片「" + name + "」失败：" + brief(e.getMessage()), e);
            }
        } else {
            kind = ext.toUpperCase(Locale.ROOT) + " 文档";
            try {
                List<TextSection> sections = documents.extract(bytes, name, mimeOf(ext));
                StringBuilder sb = new StringBuilder();
                for (TextSection s : sections) {
                    if (s.text() == null || s.text().isBlank()) {
                        continue;
                    }
                    if (s.heading() != null && !s.heading().isBlank() && sb.length() > 0) {
                        sb.append("\n\n");
                    }
                    sb.append(s.text().strip());
                }
                text = sb.toString();
            } catch (DocumentExtractionException e) {
                throw new IllegalArgumentException("读取文件「" + name + "」失败：" + e.getMessage(), e);
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("读取文件「" + name + "」失败：" + brief(e.getMessage()), e);
            }
        }
        text = text == null ? "" : text.strip();
        if (text.isEmpty()) {
            if (ext.equals("pdf")) {
                throw new IllegalArgumentException("读取文件「" + name + "」失败：这个 PDF 没有可提取的文字（可能是扫描件），可以把页面截图当图片发");
            }
            throw new IllegalArgumentException("文件「" + name + "」里没有可读文字");
        }
        boolean truncated = text.length() > MAX_CHARS;
        if (truncated) {
            text = text.substring(0, MAX_CHARS);
        }
        return new Extracted(name, kind, text, truncated);
    }

    private byte[] decode(String name, String dataUrl) {
        if (dataUrl == null || dataUrl.isEmpty()) {
            throw new IllegalArgumentException("文件「" + name + "」的内容是空的");
        }
        int comma = dataUrl.indexOf(',');
        if (comma < 0 || !dataUrl.substring(0, comma).contains(";base64")) {
            throw new IllegalArgumentException("文件「" + name + "」需要用 base64 data URL 上传");
        }
        try {
            return Base64.getDecoder().decode(dataUrl.substring(comma + 1));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("文件「" + name + "」的 base64 内容解不开", e);
        }
    }

    // ── 图片 → 文字（视觉模型）────────────────────────────────

    private String visionTranscribe(byte[] bytes, String mime, String fileName) {
        if (visionApiKey.isEmpty()) {
            throw new IllegalArgumentException("读取图片「" + fileName + "」失败：没有配置视觉模型（环境变量 DASHSCOPE_API_KEY 或 VISION_API_KEY）");
        }
        String dataUrl = "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(bytes);
        ObjectNode body = json.createObjectNode();
        body.put("model", visionModel);
        ArrayNode messages = body.putArray("messages");
        ObjectNode user = messages.addObject();
        user.put("role", "user");
        ArrayNode parts = user.putArray("content");
        ObjectNode imagePart = parts.addObject();
        imagePart.put("type", "image_url");
        imagePart.putObject("image_url").put("url", dataUrl);
        ObjectNode textPart = parts.addObject();
        textPart.put("type", "text");
        textPart.put("text", VISION_PROMPT);
        body.put("max_tokens", 1200);

        HttpRequest request;
        try {
            request = HttpRequest.newBuilder(URI.create(visionBaseUrl + "/chat/completions"))
                    .timeout(timeout)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer " + visionApiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();
        } catch (Exception e) {
            throw new IllegalStateException("视觉模型请求拼不出来：" + e.getMessage(), e);
        }
        HttpResponse<String> res;
        try {
            res = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (java.net.http.HttpTimeoutException e) {
            throw new IllegalStateException("视觉模型识别超时（超过 " + timeout.toSeconds() + " 秒），稍后再试", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("视觉模型识别被中断", e);
        } catch (IOException e) {
            throw new IllegalStateException("连不上视觉模型服务：" + e.getMessage(), e);
        }
        if (res.statusCode() / 100 != 2) {
            String snippet = res.body() == null ? "" : res.body().strip();
            if (snippet.length() > 200) snippet = snippet.substring(0, 200) + "…";
            throw new IllegalStateException("视觉模型返回 " + res.statusCode() + "：" + snippet);
        }
        try {
            JsonNode root = json.readTree(res.body() == null ? "" : res.body());
            JsonNode content = root.path("choices").path(0).path("message").path("content");
            if (content.isTextual()) {
                return content.asText("");
            }
            if (content.isArray()) {
                StringBuilder sb = new StringBuilder();
                for (JsonNode p : content) {
                    if (p.isTextual()) sb.append(p.asText());
                    else if (p.has("text") && p.get("text").isTextual()) sb.append(p.get("text").asText());
                }
                return sb.toString();
            }
            throw new IllegalStateException("视觉模型没有返回可读内容");
        } catch (IOException e) {
            throw new IllegalStateException("视觉模型返回的不是 JSON", e);
        }
    }

    // ── 小工具 ──────────────────────────────────────────────

    private static String extensionOf(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return "";
        return name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String mimeOf(String ext) {
        return switch (ext) {
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "webp" -> "image/webp";
            case "pdf" -> "application/pdf";
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "md" -> "text/markdown";
            case "csv" -> "text/csv";
            default -> "text/plain";
        };
    }

    private static String brief(String message) {
        if (message == null || message.isBlank()) return "未知错误";
        String oneLine = message.replaceAll("\\s+", " ").strip();
        return oneLine.length() > 200 ? oneLine.substring(0, 200) + "…" : oneLine;
    }

    private static String trimTrailingSlash(String s) {
        String out = s;
        while (out.endsWith("/")) out = out.substring(0, out.length() - 1);
        return out;
    }
}
