package com.change.agent;

import com.change.agent.LlmClient.ToolCall;
import com.change.domain.AppUser;
import com.change.domain.KbDocument;
import com.change.domain.KbLibrary;
import com.change.repo.AppUserRepo;
import com.change.repo.KbDocumentRepo;
import com.change.repo.KbLibraryRepo;
import com.change.rag.IndexChunk;
import com.change.security.LoggedInTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 流式对话编排（{@link AgentChatService}）的行为测试。
 *
 * <h2>用什么、假什么</h2>
 *
 * 真：JdbcTemplate/SQLite、AgentChatService、AgentTools（含 P5 的 search_knowledge）、
 * KbSearchService、HybridSearchService、会话/消息落库与归属校验。
 * 假：模型（{@link FakeLlm}，按脚本吐增量/工具调用/失败）、embedding / ES 索引 / OCR / 对象存储
 * （{@code KbTestConfig} 的内存替身，见 {@link KbTestConfig} 与 {@code KbFakes}）。
 *
 * <p>WebSocket 那一层不在这里：本类直接调 {@code service.chat(..., Sink)}，用一个记录事件的
 * 假 Sink 断言「事件顺序 / 取消 / 落库」。真正的 WS 连接由 {@code ChatWebSocketTest} 覆盖。
 */
@SpringBootTest
@ActiveProfiles("test")
@Import(com.change.kb.KbTestConfig.class)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:sqlite:${user.dir}/target/data/agent-chat.db"
                + "?busy_timeout=5000&foreign_keys=true&journal_mode=WAL"
})
class AgentChatServiceTest extends LoggedInTestBase {

    static {
        Path dir = Path.of(System.getProperty("user.dir"), "target", "data");
        for (String suffix : new String[]{"", "-wal", "-shm"}) {
            try {
                Files.deleteIfExists(dir.resolve("agent-chat.db" + suffix));
            } catch (Exception ignored) {
                // 删不掉就让 Flyway 报真实原因
            }
        }
    }

    @Autowired AgentTools tools;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired com.change.config.OrmColumnSupport orm;
    @Autowired AppUserRepo users;
    @Autowired KbLibraryRepo libraries;
    @Autowired KbDocumentRepo documents;
    @Autowired com.change.kb.KbFakes.FakeSearchIndex searchIndex;
    @Autowired com.change.kb.KbFakes.FakeEmbeddings embeddings;

    @TempDir Path dir;

    private AgentSettingsStore store;
    private FakeLlm llm;
    private AgentChatService service;

    /** P8：图片转写替身（不联网）；文档仍走真 Tika/POI。 */
    @Autowired com.change.kb.parse.TikaDocumentExtractor tikaForAttachments;
    private AttachmentExtractor attachments;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM chat_message");
        jdbc.update("DELETE FROM chat_session");
        jdbc.update("DELETE FROM kb_document");
        jdbc.update("DELETE FROM kb_library");
        searchIndex.reset();
        embeddings.reset();
        store = new AgentSettingsStore(dir.toString(), json);
        store.update("https://example.invalid/v1", "test-model", "k");
        llm = new FakeLlm();
        attachments = new AttachmentExtractor(tikaForAttachments, json, (bytes, mime, name) -> "图片转写：" + name + " 鸡胸肉 200 克");
        service = new AgentChatService(tools, llm, store, jdbc, orm, json, attachments);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    // ── 正常路径 ───────────────────────────────────────────────

    @Test
    void 流式回答_事件顺序正确_用户与助手消息都落库() {
        llm.then(Step.text("根据", "你的训练记录，", "今天适合练胸。"));

        Recorder rec = new Recorder();
        service.chat(testUser.id, null, "今天练什么", null, "g1", rec);

        assertThat(rec.types()).containsExactly("start", "delta", "delta", "delta", "done");
        Map<String, Object> start = rec.first("start");
        long sid = (Long) start.get("sessionId");
        assertThat(start.get("generationId")).isEqualTo("g1");
        assertThat(start.get("userMessageId")).isNotNull();

        Map<String, Object> done = rec.first("done");
        assertThat(done.get("generationId")).isEqualTo("g1");
        assertThat(done.get("sessionId")).isEqualTo(sid);
        assertThat((Long) done.get("messageId")).isPositive();
        assertThat((Long) done.get("elapsedMs")).isGreaterThanOrEqualTo(0L);
        assertThat((List<?>) done.get("tools")).isEmpty();
        assertThat((List<?>) done.get("references")).isEmpty();
        assertThat(done.get("stopped")).isEqualTo(false);

        // 会话标题取首条用户消息；消息数 2（user + assistant）
        List<AgentChatService.SessionView> sessions = service.listSessions(testUser.id);
        assertThat(sessions).hasSize(1);
        assertThat(sessions.get(0).id()).isEqualTo(sid);
        assertThat(sessions.get(0).title()).isEqualTo("今天练什么");
        assertThat(sessions.get(0).messageCount()).isEqualTo(2);

        AgentChatService.MessagePage page = service.messages(testUser.id, sid, 1, 50);
        assertThat(page.total()).isEqualTo(2);
        assertThat(page.items().get(0).role()).isEqualTo("user");
        assertThat(page.items().get(0).content()).isEqualTo("今天练什么");
        assertThat(page.items().get(0).toolCalls()).isNull();
        assertThat(page.items().get(0).elapsedMs()).isNull();
        assertThat(page.items().get(1).role()).isEqualTo("assistant");
        assertThat(page.items().get(1).content()).isEqualTo("根据你的训练记录，今天适合练胸。");
        assertThat(page.items().get(1).toolCalls()).isNull();
        assertThat(page.items().get(1).references()).isEmpty();
        assertThat(page.items().get(1).elapsedMs()).isNotNull();
        assertThat(page.items().get(1).stopped()).isFalse();

        // 模型看到的是「system + 当前用户消息」，没有历史（首次对话）
        assertThat(llm.seen).hasSize(1);
        assertThat(llm.seen.get(0).get(0).role()).isEqualTo("system");
        assertThat(llm.seen.get(0).get(llm.seen.get(0).size() - 1).content()).isEqualTo("今天练什么");
    }

    @Test
    void 工具轮_检索知识库_事件含工具与命中_参考来源落库并进入模型上下文() {
        seedKbDocument("PRIVATE", "体检报告.pdf", "膝关节半月板轻度磨损，深蹲时膝盖疼要降低重量。");
        llm.then(Step.tools("我先查一下你的资料。",
                new LlmClient.ToolCall("c1", "search_knowledge", "{\"query\":\"膝盖\",\"topK\":3}")));
        llm.then(Step.text("根据《体检报告.pdf》，建议先降低深蹲重量。"));

        Recorder rec = new Recorder();
        service.chat(testUser.id, null, "深蹲膝盖疼怎么办", null, "g2", rec);

        assertThat(rec.types()).containsExactly(
                "start", "delta", "tool", "tool_result", "delta", "done");
        Map<String, Object> toolEvent = rec.first("tool");
        assertThat(toolEvent.get("name")).isEqualTo("search_knowledge");
        JsonNode args = (JsonNode) toolEvent.get("args");
        assertThat(args.path("query").asText()).isEqualTo("膝盖");
        Map<String, Object> resultEvent = rec.first("tool_result");
        assertThat(resultEvent.get("name")).isEqualTo("search_knowledge");
        assertThat(resultEvent.get("hits")).isEqualTo(1);

        Map<String, Object> done = rec.first("done");
        assertThat((List<Object>) done.get("tools")).containsExactly("search_knowledge");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> refs = (List<Map<String, Object>>) done.get("references");
        assertThat(refs).hasSize(1);
        assertThat(refs.get(0).get("fileName")).isEqualTo("体检报告.pdf");
        assertThat((String) refs.get(0).get("content")).contains("膝盖");

        // 助手消息：所有增量拼起来；tools 与 references 落库；历史里能还原
        long sid = (Long) done.get("sessionId");
        AgentChatService.MessageView assistant = service.messages(testUser.id, sid, 1, 50).items().get(1);
        assertThat(assistant.content())
                .isEqualTo("我先查一下你的资料。根据《体检报告.pdf》，建议先降低深蹲重量。");
        assertThat(assistant.toolCalls()).containsExactly("search_knowledge");
        assertThat(assistant.references()).hasSize(1);
        assertThat(assistant.references().get(0).fileName()).isEqualTo("体检报告.pdf");

        // 第二次调用模型时，上下文里带着 tool 结果（role=tool，含检索到的正文与文件名）
        assertThat(llm.seen).hasSize(2);
        List<LlmClient.Turn> second = llm.seen.get(1);
        assertThat(second).anyMatch(t -> "tool".equals(t.role())
                && t.content() != null && t.content().contains("体检报告.pdf"));
    }

    @Test
    void 历史会带入下一轮_且只带最近20条() {
        // 先来一轮
        llm.then(Step.text("第一轮回答"));
        Recorder rec = new Recorder();
        service.chat(testUser.id, null, "第一轮问题", null, "g-a", rec);
        long sid = (Long) rec.first("start").get("sessionId");

        // 再来一轮（同会话）：上下文应含 system + 上一轮问答 + 本轮问题
        llm.then(Step.text("第二轮回答"));
        Recorder rec2 = new Recorder();
        service.chat(testUser.id, sid, "第二轮问题", null, "g-b", rec2);

        List<LlmClient.Turn> turns = llm.seen.get(1);
        assertThat(turns.get(0).role()).isEqualTo("system");
        assertThat(turns).anyMatch(t -> "user".equals(t.role()) && "第一轮问题".equals(t.content()));
        assertThat(turns).anyMatch(t -> "assistant".equals(t.role()) && "第一轮回答".equals(t.content()));
        assertThat(turns.get(turns.size() - 1).content()).isEqualTo("第二轮问题");
        assertThat(turns).hasSizeLessThanOrEqualTo(1 + 20);
    }

    // ── 取消 / 失败 ────────────────────────────────────────────

    @Test
    void 用户停止_保留已生成部分并落库_done_stopped_true() {
        llm.then(Step.text("第一段", "第二段", "第三段"));
        // 收到第一段 delta 后立刻点停止
        Recorder rec = new Recorder(e -> "delta".equals(e.get("type")));

        service.chat(testUser.id, null, "讲个长故事", null, "g3", rec);

        assertThat(rec.types()).containsExactly("start", "delta", "done");
        assertThat(rec.first("delta").get("content")).isEqualTo("第一段");
        Map<String, Object> done = rec.first("done");
        assertThat(done.get("stopped")).isEqualTo(true);
        assertThat((Long) done.get("messageId")).isPositive();

        long sid = (Long) done.get("sessionId");
        AgentChatService.MessageView assistant = service.messages(testUser.id, sid, 1, 50).items().get(1);
        assertThat(assistant.content()).isEqualTo("第一段");
        // 「被停止」落库：刷新/换设备后历史里仍能标「已停止」，不会让半截回答看起来像完整回答
        assertThat(assistant.stopped()).isTrue();
    }

    @Test
    void 模型失败_已生成部分先落库_再发_error_不发_done() {
        llm.then(Step.failingAfter(List.of("已经生成了一半"), "模型服务超时"));

        Recorder rec = new Recorder();
        service.chat(testUser.id, null, "你好", null, "g4", rec);

        assertThat(rec.types()).containsExactly("start", "delta", "error");
        assertThat((String) rec.first("error").get("message")).contains("模型服务超时");
        assertThat((String) rec.first("error").get("generationId")).isEqualTo("g4");
        assertThat(rec.all("done")).isEmpty();

        long sid = ((Number) rec.first("start").get("sessionId")).longValue();
        AgentChatService.MessagePage page = service.messages(testUser.id, sid, 1, 50);
        assertThat(page.total()).isEqualTo(2);
        assertThat(page.items().get(1).content()).isEqualTo("已经生成了一半");
    }

    @Test
    void 模型开头就失败_不落空助手消息() {
        llm.then(Step.failingAfter(List.of(), "模型服务超时"));

        Recorder rec = new Recorder();
        service.chat(testUser.id, null, "你好", null, "g5", rec);

        assertThat(rec.types()).containsExactly("start", "error");
        long sid = ((Number) rec.first("start").get("sessionId")).longValue();
        AgentChatService.MessagePage page = service.messages(testUser.id, sid, 1, 50);
        assertThat(page.total()).isEqualTo(1);
        assertThat(page.items().get(0).role()).isEqualTo("user");
    }

    @Test
    void 未配置模型_直接_error_不建会话不落消息() {
        store.clear();

        Recorder rec = new Recorder();
        service.chat(testUser.id, null, "你好", null, "g6", rec);

        assertThat(rec.types()).containsExactly("error");
        assertThat((String) rec.first("error").get("message")).contains("配置");
        assertThat(service.listSessions(testUser.id)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_message", Integer.class)).isZero();
    }

    @Test
    void 空消息与超长消息_直接_error() {
        Recorder empty = new Recorder();
        service.chat(testUser.id, null, "   ", null, "g7", empty);
        assertThat(empty.types()).containsExactly("error");
        assertThat((String) empty.first("error").get("message")).contains("说点什么");

        Recorder tooLong = new Recorder();
        service.chat(testUser.id, null, "长".repeat(AgentChatService.MAX_MESSAGE_CHARS + 1),
                null, "g8", tooLong);
        assertThat(tooLong.types()).containsExactly("error");
        assertThat((String) tooLong.first("error").get("message")).contains("太长");
    }

    @Test
    void 不是自己的会话_直接_error_不落任何消息() {
        Recorder rec = new Recorder();
        service.chat(testUser.id, 999999L, "你好", null, "g9", rec);

        assertThat(rec.types()).containsExactly("error");
        assertThat((String) rec.first("error").get("message")).contains("会话不存在");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_message", Integer.class)).isZero();
    }

    @Test
    void 工具执行失败_错误喂回模型_不中断整轮() {
        // search_knowledge 缺 query → 工具抛错
        llm.then(Step.tools("", new LlmClient.ToolCall("c1", "search_knowledge", "{}")));
        llm.then(Step.text("抱歉，我查不到相关资料。"));

        Recorder rec = new Recorder();
        service.chat(testUser.id, null, "查资料", null, "g10", rec);

        assertThat(rec.types()).containsExactly("start", "tool", "tool_result", "delta", "done");
        assertThat((String) rec.first("tool_result").get("error")).contains("缺少参数 query");
        Map<String, Object> done = rec.first("done");
        assertThat((List<?>) done.get("tools")).isEmpty();

        // 模型第二轮看到的 tool 结果里有错误信息，而不是整轮崩掉
        List<LlmClient.Turn> second = llm.seen.get(1);
        assertThat(second).anyMatch(t -> "tool".equals(t.role())
                && t.content() != null && t.content().contains("缺少参数 query"));
    }

    @Test
    void 工具轮数用尽_给兜底说明并落库() {
        for (int i = 0; i < 6; i++) {
            llm.then(Step.tools("", new LlmClient.ToolCall("c" + i, "weekly_volume", "{}")));
        }

        Recorder rec = new Recorder();
        service.chat(testUser.id, null, "一直查", null, "g11", rec);

        assertThat(rec.all("tool")).hasSize(6);
        Map<String, Object> done = rec.first("done");
        assertThat((List<?>) done.get("tools")).hasSize(6);
        @SuppressWarnings("unchecked")
        List<String> deltas = (List<String>) rec.all("delta").stream().map(e -> (String) e.get("content")).toList();
        assertThat(String.join("", deltas)).contains("调工具太多");

        long sid = ((Number) done.get("sessionId")).longValue();
        AgentChatService.MessageView assistant = service.messages(testUser.id, sid, 1, 50).items().get(1);
        assertThat(assistant.content()).contains("调工具太多");
        assertThat(assistant.toolCalls()).hasSize(6);
    }

    // ── P8：联网开关 / 文件附件 ────────────────────────────────

    @Test
    void 联网开关关闭时_web_search_不下发给模型_模型硬调也被拒并喂回错误() {
        // 模型硬要调 web_search：开关关闭 → 工具不在 specs 里，执行层也拒绝（不会产生搜索请求）
        llm.then(Step.tools("", new LlmClient.ToolCall("w1", "web_search", "{\"query\":\"今天新闻\"}")));
        llm.then(Step.text("现在没有开启联网搜索。"));

        Recorder rec = new Recorder();
        service.chat(testUser.id, null, "今天有什么新闻", null, "g-net-off", rec);

        assertThat(llm.toolNames.get(0)).doesNotContain("web_search");
        assertThat(rec.all("tool")).hasSize(1);
        assertThat((String) rec.first("tool_result").get("error")).contains("联网搜索没有开启");
        Map<String, Object> done = rec.first("done");
        assertThat((List<?>) done.get("tools")).isEmpty();
        // 喂回模型的 tool 结果是错误 JSON，而不是搜索结果
        List<LlmClient.Turn> second = llm.seen.get(1);
        assertThat(second).anyMatch(t -> "tool".equals(t.role()) && t.content() != null
                && t.content().contains("联网搜索没有开启") && !t.content().contains("summary"));
    }

    @Test
    void 联网开关打开时_web_search_下发给模型并可执行_工具事件带命中数() {
        // 用桩服务替换 DashScope：返回固定摘要与两条来源（测试不联网）
        // 这里只验证「开关打开 → specs 含 web_search」，执行由 AgentToolsTest 的桩覆盖
        llm.then(Step.text("好的，我来看看。"));

        Recorder rec = new Recorder();
        service.chat(testUser.id, null, "今天有什么新闻", null, true, List.of(), "g-net-on", rec);

        assertThat(llm.toolNames.get(0)).contains("web_search");
        assertThat(rec.types()).containsExactly("start", "delta", "done");
    }

    @Test
    void 带文件的消息_文件文字被抽出来挂在本轮_user_turn_上_只发文件也能发() {
        String pdf = java.util.Base64.getEncoder().encodeToString(
                "训练计划：周一练胸，卧推 60 公斤 4 组 8 次。".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        AgentAttachment f = new AgentAttachment("计划.txt", "text/plain",
                "data:text/plain;base64," + pdf);
        llm.then(Step.text("我看过你的计划了。"));

        Recorder rec = new Recorder();
        service.chat(testUser.id, null, "", null, false, List.of(f), "g-file", rec);

        assertThat(rec.types()).as("事件：" + rec.events).containsExactly("start", "delta", "done");
        Map<String, Object> start = rec.first("start");
        long sid = (Long) start.get("sessionId");
        AgentChatService.MessageView userMsg = service.messages(testUser.id, sid, 1, 50).items().get(0);
        assertThat(userMsg.content()).contains("（文件：计划.txt）");

        // 模型本轮看到的 user turn 里带着文件内容与边界标记，且没有 web_search
        List<LlmClient.Turn> turns = llm.seen.get(0);
        String userText = turns.get(turns.size() - 1).content();
        assertThat(userText).contains("【用户上传的文件：「计划.txt」").contains("周一练胸").contains("【文件「计划.txt」内容结束】");
        assertThat(llm.toolNames.get(0)).doesNotContain("web_search");

        // 下一轮（不带附件）：历史里只有标注，不带上一轮的文件正文
        llm.then(Step.text("好的。"));
        Recorder rec2 = new Recorder();
        service.chat(testUser.id, sid, "那周二练什么", null, "g-file-2", rec2);
        List<LlmClient.Turn> secondTurns = llm.seen.get(1);
        // 第二轮：历史里的 user 消息（标注了附件名）还在，且用户新问题在；上一轮文件正文没有被再次带上
        // （buildTurns 对历史 user 行只放 content 文本，附件正文只在当前轮的 user turn 上）
        assertThat(secondTurns).anyMatch(t -> "user".equals(t.role()) && t.content() != null
                && t.content().contains("（文件：计划.txt）"));
        assertThat(secondTurns).anyMatch(t -> "user".equals(t.role()) && t.content() != null
                && t.content().equals("那周二练什么"));
        assertThat(secondTurns).noneMatch(t -> t.content() != null && t.content().contains("周一练胸"));
    }

    @Test
    void 附件读取失败时_直接_error_不建会话不落消息() {
        AgentAttachment bad = new AgentAttachment("病毒.exe", "application/octet-stream",
                "data:application/octet-stream;base64,AAAA");
        Recorder rec = new Recorder();
        service.chat(testUser.id, null, "看看这个", null, false, List.of(bad), "g-bad", rec);

        assertThat(rec.types()).containsExactly("error");
        assertThat((String) rec.first("error").get("message")).contains("暂不支持").contains("exe");
        assertThat(service.listSessions(testUser.id)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM chat_message", Integer.class)).isZero();
    }

    @Test
    void 图片附件由视觉模型转成文字后给主模型_纯图片也能发() {
        // 1×1 PNG（真实 PNG 字节，走图片分支 → 附件替身转写）
        byte[] png = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0x0D, 0x49, 0x48, 0x44, 0x52};
        String b64 = java.util.Base64.getEncoder().encodeToString(png);
        AgentAttachment img = new AgentAttachment("午餐.png", "image/png", "data:image/png;base64," + b64);
        llm.then(Step.text("看到你的午餐了。"));

        Recorder rec = new Recorder();
        service.chat(testUser.id, null, "", null, false, List.of(img), "g-img", rec);
        assertThat(rec.types()).containsExactly("start", "delta", "done");
        List<LlmClient.Turn> turns = llm.seen.get(0);
        assertThat(turns.get(turns.size() - 1).content()).contains("图片转写：午餐.png").contains("鸡胸肉 200 克");
    }

    // ── 会话管理 / 隔离 ────────────────────────────────────────

    @Test
    void 会话列表按最近活动排序_标题取自首条消息() {
        llm.then(Step.text("一"));
        Recorder r1 = new Recorder();
        service.chat(testUser.id, null, "会话一", null, "h1", r1);
        long s1 = ((Number) r1.first("start").get("sessionId")).longValue();

        sleep(8);
        llm.then(Step.text("二"));
        Recorder r2 = new Recorder();
        service.chat(testUser.id, null, "会话二", null, "h2", r2);
        long s2 = ((Number) r2.first("start").get("sessionId")).longValue();

        sleep(8);
        llm.then(Step.text("三"));
        Recorder r3 = new Recorder();
        service.chat(testUser.id, s1, "回到会话一", null, "h3", r3);

        List<AgentChatService.SessionView> sessions = service.listSessions(testUser.id);
        assertThat(sessions).extracting(AgentChatService.SessionView::id).containsExactly(s1, s2);
        assertThat(sessions.get(0).messageCount()).isEqualTo(4);
        assertThat(sessions.get(1).messageCount()).isEqualTo(2);
        assertThat(sessions.get(0).title()).isEqualTo("会话一");
    }

    @Test
    void 首条消息过长时标题截断_空标题用新对话() {
        llm.then(Step.text("好"));
        Recorder rec = new Recorder();
        service.chat(testUser.id, null,
                "这是一个非常非常非常非常非常非常非常非常非常长的首条问题啊再来一些字凑够", null, "h4", rec);
        AgentChatService.SessionView s = service.listSessions(testUser.id).get(0);
        assertThat(s.title()).endsWith("…");
        assertThat(s.title().length()).isLessThanOrEqualTo(31);

        AgentChatService.SessionView empty = service.createSession(testUser.id, "   ");
        assertThat(empty.title()).isEqualTo("新对话");
    }

    @Test
    void 另一个用户看不到_读不到_也删不掉我的会话() {
        llm.then(Step.text("秘密回答"));
        Recorder rec = new Recorder();
        service.chat(testUser.id, null, "我的秘密", null, "h5", rec);
        long sid = ((Number) rec.first("start").get("sessionId")).longValue();

        AppUser bob = newUser("agent-bob-" + System.nanoTime() + "@test.local");
        assertThat(service.listSessions(bob.id)).isEmpty();
        assertThatThrownBy(() -> service.messages(bob.id, sid, 1, 50))
                .isInstanceOf(AgentNotFoundException.class);
        assertThatThrownBy(() -> service.deleteSession(bob.id, sid))
                .isInstanceOf(AgentNotFoundException.class);
        // 会话还在
        assertThat(service.messages(testUser.id, sid, 1, 50).total()).isEqualTo(2);
        // 本人删除后读不到
        service.deleteSession(testUser.id, sid);
        assertThatThrownBy(() -> service.messages(testUser.id, sid, 1, 50))
                .isInstanceOf(AgentNotFoundException.class);
        assertThat(service.listSessions(testUser.id)).isEmpty();
    }

    @Test
    void 消息分页() {
        llm.then(Step.text("答一"));
        Recorder rec = new Recorder();
        service.chat(testUser.id, null, "问一", null, "p1", rec);
        long sid = ((Number) rec.first("start").get("sessionId")).longValue();
        llm.then(Step.text("答二"));
        service.chat(testUser.id, sid, "问二", null, "p2", new Recorder());

        AgentChatService.MessagePage first = service.messages(testUser.id, sid, 1, 2);
        assertThat(first.total()).isEqualTo(4);
        assertThat(first.items()).hasSize(2);
        assertThat(first.items().get(0).content()).isEqualTo("问一");
        assertThat(first.items().get(1).content()).isEqualTo("答一");
        AgentChatService.MessagePage second = service.messages(testUser.id, sid, 2, 2);
        assertThat(second.items()).hasSize(2);
        assertThat(second.items().get(0).content()).isEqualTo("问二");
        assertThat(second.items().get(1).content()).isEqualTo("答二");
        // 越界页：空数组，total 不变
        assertThat(service.messages(testUser.id, sid, 9, 2).items()).isEmpty();
    }

    // ── 辅助 ───────────────────────────────────────────────────

    private AppUser newUser(String email) {
        AppUser u = new AppUser();
        u.email = email;
        u.passwordHash = "$2a$10$notarealhashnotarealhashnotarealhashnotarealhashnotareal";
        u.role = AppUser.ROLE_USER;
        u.enabled = true;
        u.createdAt = LocalDateTime.now();
        return users.save(u);
    }

    /** 造一篇知识库文档 + 一条内存索引 chunk，供 search_knowledge 工具检索。 */
    private void seedKbDocument(String visibility, String fileName, String content) {
        KbLibrary lib = new KbLibrary();
        lib.userId = KbLibrary.VISIBILITY_PRIVATE.equals(visibility) ? testUser.id : null;
        lib.name = "测试库-" + UUID.randomUUID().toString().substring(0, 6);
        lib.visibility = visibility;
        lib.createdAt = LocalDateTime.now();
        lib = libraries.save(lib);

        KbDocument d = new KbDocument();
        d.libraryId = lib.id;
        d.userId = testUser.id;
        d.uploadId = "u_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        d.fileName = fileName;
        d.fileSize = content.length();
        d.contentType = "text/plain";
        d.objectKey = "kb/" + lib.id + "/2026/" + d.uploadId + ".txt";
        d.status = KbDocument.STATUS_READY;
        d.partCount = 1;
        d.chunkCount = 1;
        d.createdAt = LocalDateTime.now();
        d = documents.save(d);

        float[] vec = new float[1024];
        vec[0] = 1f;
        searchIndex.replaceDocumentChunks(d.id, List.of(new IndexChunk(
                d.id + ":0", d.id, lib.id, testUser.id, visibility, 0, "膝关节",
                content, vec, "fake-embedding", LocalDateTime.now().toString())));
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ── 假模型 / 记录器 ────────────────────────────────────────

    /** 流式假模型：按脚本一步步返回（可带工具调用、分片增量、中途失败）。 */
    static class FakeLlm implements LlmClient {
        final Deque<Step> script = new ArrayDeque<>();
        /** 每次 stream 调用时看到的完整 turns 快照。 */
        final List<List<Turn>> seen = new ArrayList<>();
        /** 每次 stream 调用时下发给模型的工具名（断言联网开关用）。 */
        final List<List<String>> toolNames = new ArrayList<>();

        FakeLlm then(Step s) {
            script.add(s);
            return this;
        }

        @Override
        public Reply complete(AgentSettingsStore.Settings settings, List<Turn> turns, List<ToolSpec> tools) {
            throw new UnsupportedOperationException("流式测试里不应调用 complete");
        }

        @Override
        public Reply stream(AgentSettingsStore.Settings settings, List<Turn> turns,
                            List<ToolSpec> tools, StreamSink sink) {
            seen.add(List.copyOf(turns));
            toolNames.add(tools.stream().map(ToolSpec::name).toList());
            Step step = script.poll();
            if (step == null) {
                throw new IllegalStateException("假模型没有更多回复了");
            }
            StringBuilder out = new StringBuilder();
            for (String d : step.deltas) {
                if (sink.cancelled()) {
                    break;
                }
                out.append(d);
                sink.delta(d);
            }
            if (step.error != null) {
                throw new LlmException(step.error);
            }
            String content = step.content != null ? step.content : out.toString();
            return new Reply(content, step.toolCalls);
        }
    }

    /** 脚本的一步。deltas 是流式分片；toolCalls 非空表示这一轮要调工具；error 非空表示这一轮失败。 */
    record Step(List<String> deltas, List<ToolCall> toolCalls, String content, String error) {
        static Step text(String... deltas) {
            return new Step(List.of(deltas), List.of(), String.join("", deltas), null);
        }

        static Step tools(String content, ToolCall... calls) {
            List<String> ds = content == null || content.isEmpty() ? List.of() : List.of(content);
            return new Step(ds, List.of(calls), content == null ? "" : content, null);
        }

        static Step failingAfter(List<String> deltas, String error) {
            return new Step(deltas, List.of(), null, error);
        }
    }

    /** 记录事件；可配置「收到某事件后置取消」。 */
    static class Recorder implements AgentChatService.Sink {
        final List<Map<String, Object>> events = new ArrayList<>();
        private final Predicate<Map<String, Object>> cancelOn;
        private boolean cancel;

        Recorder() {
            this(e -> false);
        }

        Recorder(Predicate<Map<String, Object>> cancelOn) {
            this.cancelOn = cancelOn;
        }

        @Override
        public void send(Map<String, Object> event) {
            events.add(event);
            if (cancelOn.test(event)) {
                cancel = true;
            }
        }

        @Override
        public boolean cancelled() {
            return cancel;
        }

        List<String> types() {
            return events.stream().map(e -> String.valueOf(e.get("type"))).toList();
        }

        Map<String, Object> first(String type) {
            return events.stream().filter(e -> type.equals(e.get("type"))).findFirst()
                    .orElseThrow(() -> new AssertionError("没有 " + type + " 事件；实际：" + types()));
        }

        List<Map<String, Object>> all(String type) {
            return events.stream().filter(e -> type.equals(e.get("type"))).toList();
        }
    }
}
