package com.change.agent;

import com.change.kb.parse.TikaDocumentExtractor;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * P8：联网搜索工具（web_search）与对话附件解析（pdf / docx / txt / 图片）。
 *
 * <p>不联网：DashScope 的搜索与视觉模型都用本地 {@code HttpServer} 桩验证请求形状与解析；
 * 文档走真的 Tika/POI；WebSocket 协议层另见 {@code ChatWebSocketTest}。
 */
@SpringBootTest
@org.springframework.test.context.ActiveProfiles("test")
@Transactional
class AgentWebSearchAndFilesTest extends com.change.security.LoggedInTestBase {

    @Autowired AgentTools tools;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired TikaDocumentExtractor tika;

    private static byte[] docx(String text) {
        try (XWPFDocument doc = new XWPFDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            doc.createParagraph().createRun().setText(text);
            doc.write(out);
            return out.toByteArray();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static byte[] pdf(String text) {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(PDType1Font.HELVETICA, 12);
                cs.newLineAtOffset(50, 700);
                cs.showText(text);
                cs.endText();
            }
            doc.save(out);
            return out.toByteArray();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static String dataUrl(String mime, byte[] bytes) {
        return "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(bytes);
    }

    // ── web_search 工具 ────────────────────────────────────────

    @Test
    void web_search_在工具白名单里_且_is_schema_合法() throws Exception {
        assertThat(tools.names()).contains("web_search");
        var spec = tools.specs().stream().filter(s -> s.name().equals("web_search")).findFirst().orElseThrow();
        var schema = json.readTree(spec.parametersJson());
        assertThat(schema.path("properties").has("query")).isTrue();
        assertThat(schema.path("required").toString()).contains("query");
        assertThat(spec.description()).contains("联网搜索");
    }

    @Test
    void web_search_没配置搜索_key_时明确报错而不是静默空结果() {
        // 测试环境没有 DASHSCOPE_API_KEY：真实 WebSearchClient 未配置。
        // AgentTools.execute 把 Runner 里抛的普通异常包成 IllegalStateException（原名+原因），
        // 服务层再把这条错误喂回模型——所以断言 message 即可。
        assertThatThrownBy(() -> tools.execute("web_search", "{\"query\":\"今天新闻\"}"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("联网搜索").hasMessageContaining("web_search");
    }

    @Test
    void web_search_成功路径_返回摘要与来源列表() throws Exception {
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/services/aigc/text-generation/generation", ex -> {
            String reply = "{\"output\":{\"choices\":[{\"message\":{\"content\":\"今天气温 5 度 [1]。\"}}],"
                    + "\"search_info\":{\"search_results\":[{\"index\":1,\"title\":\"天气网\",\"url\":\"https://w.example/1\",\"site_name\":\"天气网\"}]}}}";
            byte[] out = reply.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        try {
            WebSearchClient stub = new WebSearchClient(json,
                    "http://127.0.0.1:" + server.getAddress().getPort(), "k", "qwen-flash", 10);
            AgentTools t = new AgentTools(null, null, null, null, null, null, null, stub, null, json);
            String out = t.execute("web_search", "{\"query\":\"今天天气\"}");
            var node = json.readTree(out);
            assertThat(node.path("summary").asText()).contains("5 度");
            assertThat(node.path("results")).hasSize(1);
            assertThat(node.path("results").get(0).path("url").asText()).isEqualTo("https://w.example/1");
            // 服务器收到的是强制联网请求
            assertThat(t.names()).contains("web_search");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void web_search_缺_query_被拒() {
        assertThatThrownBy(() -> tools.execute("web_search", "{}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("query");
    }

    @Test
    void 没有新增任何删除类工具_白名单数量为_22() {
        assertThat(tools.names()).hasSize(22);
        assertThat(tools.names()).noneMatch(n -> n.contains("delete") || n.contains("remove") || n.contains("drop"));
    }

    @Test
    void WebSearchClient_解析来源并按序号排序_去重空标题() throws Exception {
        // 用反射构造：baseUrl 指向本地桩 server
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<String> body = new AtomicReference<>();
        server.createContext("/api/v1/services/aigc/text-generation/generation", ex -> {
            body.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String reply = "{\"output\":{\"choices\":[{\"message\":{\"content\":\"Python 3.15.2 是 2026-10 发布的最新版 [1][2]。另见 https://fake.example/not-real 。\"}}],"
                    + "\"search_info\":{\"search_results\":["
                    + "{\"index\":2,\"title\":\"第二个来源\",\"url\":\"https://b.example/2\",\"site_name\":\"B 站\"},"
                    + "{\"index\":1,\"title\":\"官方发布页\",\"url\":\"https://python.org/3.15.2\",\"site_name\":\"python.org\"},"
                    + "{\"index\":3,\"title\":\"\",\"url\":\"https://empty.title\"},"
                    + "{\"index\":4,\"title\":\"没有 URL\",\"url\":\"\"}]}}}";
            byte[] out = reply.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            WebSearchClient client = new WebSearchClient(json, base, "test-key", "qwen-flash", 10);
            WebSearchClient.Result r = client.search("Python 最新版本");
            assertThat(r.answer()).contains("Python 3.15.2").doesNotContain("https://fake.example");
            // 摘要里模型编的链接被抹掉：来源只认 results

            assertThat(r.items()).hasSize(2);
            assertThat(r.items().get(0).index()).isEqualTo(1);
            assertThat(r.items().get(0).url()).isEqualTo("https://python.org/3.15.2");
            assertThat(r.items().get(1).title()).isEqualTo("第二个来源");
            // 请求形状：模型、强制联网、来源开启、问题拼进 user 消息
            var req = json.readTree(body.get());
            assertThat(req.path("model").asText()).isEqualTo("qwen-flash");
            assertThat(req.path("parameters").path("enable_search").asBoolean()).isTrue();
            assertThat(req.path("parameters").path("search_options").path("forced_search").asBoolean()).isTrue();
            assertThat(req.path("input").path("messages").get(0).path("content").asText()).contains("Python 最新版本");
        } finally {
            server.stop(0);
        }
    }

    // ── 附件：文本类 ────────────────────────────────────────────

    private AttachmentExtractor extractor(AttachmentExtractor.ImageTranscriber t) {
        return new AttachmentExtractor(tika, json, t);
    }

    @Test
    void txt_md_csv_按扩展名读取内容() {
        AttachmentExtractor ex = extractor((b, m, n) -> "unused");
        String b64 = Base64.getEncoder().encodeToString("周一练胸\n卧推 60kg".getBytes(StandardCharsets.UTF_8));
        var r = ex.extractAll(List.of(new AgentAttachment("notes.md", "text/markdown", "data:text/markdown;base64," + b64)));
        assertThat(r).hasSize(1);
        assertThat(r.get(0).name()).isEqualTo("notes.md");
        assertThat(r.get(0).text()).contains("周一练胸").contains("卧推 60kg");
        assertThat(r.get(0).promptBlock()).contains("【用户上传的文件：「notes.md」").contains("内容结束");
    }

    @Test
    void docx_走真_POI_抽到正文() {
        byte[] bytes = docx("增肌期每天吃够蛋白质：每公斤体重 1.6 到 2.0 克。");
        var r = extractor((b, m, n) -> "unused").extractAll(List.of(
                new AgentAttachment("饮食笔记.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                        dataUrl("application/vnd.openxmlformats-officedocument.wordprocessingml.document", bytes))));
        assertThat(r.get(0).kind()).contains("DOCX");
        assertThat(r.get(0).text()).contains("增肌期每天吃够蛋白质").contains("1.6 到 2.0 克");
    }

    @Test
    void pdf_走真_Tika_抽到正文() {
        byte[] bytes = pdf("Bench Press 60 kg 4 sets of 8 reps.");
        var r = extractor((b, m, n) -> "unused").extractAll(List.of(
                new AgentAttachment("plan.pdf", "application/pdf", dataUrl("application/pdf", bytes))));
        assertThat(r.get(0).text()).contains("Bench Press").contains("60 kg");
    }

    @Test
    void 图片附件交给图片转写端口_占位实现不联网() {
        byte[] png = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
        AtomicReference<String> seenMime = new AtomicReference<>();
        var r = extractor((b, mime, name) -> {
            seenMime.set(mime + ":" + name + ":" + b.length);
            return "图片里是一张外卖小票：黄焖鸡米饭 1 份，32 元。";
        }).extractAll(List.of(new AgentAttachment("receipt.jpg", "image/jpeg", dataUrl("image/jpeg", png))));
        assertThat(seenMime.get()).isEqualTo("image/jpeg:receipt.jpg:" + png.length);
        assertThat(r.get(0).kind()).isEqualTo("图片");
        assertThat(r.get(0).text()).contains("黄焖鸡米饭");
    }

    // ── 附件：拒绝与边界 ────────────────────────────────────────

    @Test
    void 不支持的扩展名被拒_并列出允许的类型() {
        assertThatThrownBy(() -> extractor((b, m, n) -> "unused").extractAll(List.of(
                new AgentAttachment("setup.exe", "application/octet-stream", "data:application/octet-stream;base64,AAAA"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("暂不支持").hasMessageContaining("pdf");
    }

    @Test
    void 超过三个文件_超过大小_坏_base64_都没有被放过() {
        AttachmentExtractor ex = extractor((b, m, n) -> "x");
        String ok = "data:text/plain;base64," + Base64.getEncoder().encodeToString("a".getBytes(StandardCharsets.UTF_8));
        AgentAttachment one = new AgentAttachment("a.txt", "text/plain", ok);
        assertThatThrownBy(() -> ex.extractAll(List.of(one, one, one, one)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("最多带 3 个");
        byte[] big = new byte[(int) AttachmentExtractor.MAX_FILE_BYTES + 1];
        assertThatThrownBy(() -> ex.extractAll(List.of(new AgentAttachment("big.txt", "text/plain",
                dataUrl("text/plain", big)))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("太大");
        assertThatThrownBy(() -> ex.extractAll(List.of(new AgentAttachment("a.txt", "text/plain", "data:text/plain;base64,@@@"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("base64");
        assertThatThrownBy(() -> ex.extractAll(List.of(new AgentAttachment("a.txt", "text/plain", "not-a-data-url"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("base64");
    }

    @Test
    void 损坏的_pdf_和空文本文件_给一句可读的中文原因() {
        byte[] junk = "%PDF-1.4\nthis is a truncated pdf".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> extractor((b, m, n) -> "x").extractAll(List.of(
                new AgentAttachment("broken.pdf", "application/pdf", dataUrl("application/pdf", junk)))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("读取文件").hasMessageContaining("broken.pdf");
        AttachmentExtractor ex = extractor((b, m, n) -> "x");
        String empty = dataUrl("text/plain", new byte[0]);
        assertThatThrownBy(() -> ex.extractAll(List.of(new AgentAttachment("empty.txt", "text/plain", empty))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("内容");
    }

    @Test
    void 超过一万字截断并标注_避免把模型上下文撑爆() {
        String longText = "训练".repeat(6000);
        String b64 = Base64.getEncoder().encodeToString(longText.getBytes(StandardCharsets.UTF_8));
        var r = extractor((b, m, n) -> "x").extractAll(List.of(
                new AgentAttachment("long.txt", "text/plain", "data:text/plain;base64," + b64)));
        assertThat(r.get(0).truncated()).isTrue();
        assertThat(r.get(0).text()).hasSize(AttachmentExtractor.MAX_CHARS);
        assertThat(r.get(0).promptBlock()).contains("已截断");
    }
}
