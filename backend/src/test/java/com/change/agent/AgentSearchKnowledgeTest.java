package com.change.agent;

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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * P5 的 {@code search_knowledge} 工具：把 P4 的混合检索接给模型时，**用户隔离必须跟着走**。
 *
 * <h2>为什么单独测</h2>
 *
 * 工具调用发生在「模型要求 → AgentTools.execute → KbSearchService」这条动态路径上。
 * 如果工具里忘了按当前用户过滤，模型的回答就会把别人的体检报告念出来——而这**不会报错**，
 * 只会静默泄露。所以这里用两个真实用户 + 公共库互相检索验证：
 * <ul>
 *   <li>alice 搜「膝盖」：只能看到自己的 + 公共的，看不到 bob 的私有文档；</li>
 *   <li>bob 反过来同样；</li>
 *   <li>embedding 不可用时降级为纯 BM25，结果里带 {@code degraded:true}；</li>
 *   <li>缺 query 报错、topK 生效、查不到时返回空数组而不是报错。</li>
 * </ul>
 *
 * <p>embedding / ES 索引用 {@code KbTestConfig} 的内存替身（{@code FakeEmbeddings} +
 * {@code FakeSearchIndex}，过滤语义与真实 ES 一致）；AgentTools / KbSearchService / 数据库都是真的。
 */
@SpringBootTest
@ActiveProfiles("test")
@Import(com.change.kb.KbTestConfig.class)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:sqlite:${user.dir}/target/data/agent-kb.db"
                + "?busy_timeout=5000&foreign_keys=true&journal_mode=WAL"
})
class AgentSearchKnowledgeTest extends LoggedInTestBase {

    static {
        Path dir = Path.of(System.getProperty("user.dir"), "target", "data");
        for (String suffix : new String[]{"", "-wal", "-shm"}) {
            try {
                Files.deleteIfExists(dir.resolve("agent-kb.db" + suffix));
            } catch (Exception ignored) {
                // 删不掉就让 Flyway 报真实原因
            }
        }
    }

    @Autowired AgentTools tools;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired AppUserRepo users;
    @Autowired KbLibraryRepo libraries;
    @Autowired KbDocumentRepo documents;
    @Autowired com.change.kb.KbFakes.FakeSearchIndex searchIndex;
    @Autowired com.change.kb.KbFakes.FakeEmbeddings embeddings;

    private AppUser alice;
    private AppUser bob;
    private AppUser admin;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM kb_document");
        jdbc.update("DELETE FROM kb_library");
        searchIndex.reset();
        embeddings.reset();
        alice = testUser;
        bob = newUser("kb-bob-" + System.nanoTime() + "@test.local");
        admin = newUser("kb-admin-" + System.nanoTime() + "@test.local");
        admin.role = AppUser.ROLE_ADMIN;
        admin = users.save(admin);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    // ── 工具定义 ────────────────────────────────────────────────

    @Test
    void 工具在白名单里_参数只有_query_必填() throws Exception {
        assertThat(tools.names()).contains("search_knowledge");

        LlmClient.ToolSpec spec = tools.specs().stream()
                .filter(s -> "search_knowledge".equals(s.name()))
                .findFirst().orElseThrow();
        JsonNode schema = json.readTree(spec.parametersJson());
        assertThat(schema.path("properties").has("query")).isTrue();
        assertThat(schema.path("properties").has("topK")).isTrue();
        List<String> required = new ArrayList<>();
        schema.path("required").forEach(n -> required.add(n.asText()));
        assertThat(required).containsExactly("query");
    }

    // ── 隔离 ────────────────────────────────────────────────────

    @Test
    void 检索只返回当前用户可见的文档_公共库加自己的私有库() throws Exception {
        seedDoc(alice, "PRIVATE", "alice-体检.txt", "alice 的膝盖检查：半月板轻度磨损，深蹲要减重。");
        seedDoc(bob, "PRIVATE", "bob-体检.txt", "bob 的膝盖检查：一切正常，膝盖没有不适。");
        seedDoc(admin, "PUBLIC", "公共指南.txt", "公共知识：深蹲膝盖疼要降低重量并检查动作。");

        as(alice);
        JsonNode mine = json.readTree(tools.execute("search_knowledge",
                "{\"query\":\"膝盖\",\"topK\":10}"));
        List<String> aliceFiles = fileNames(mine);
        assertThat(aliceFiles).contains("alice-体检.txt", "公共指南.txt");
        assertThat(aliceFiles).doesNotContain("bob-体检.txt");
        assertThat(mine.get("count").asInt()).isEqualTo(2);
        assertThat(mine.get("degraded").asBoolean()).isFalse();

        as(bob);
        JsonNode bobs = json.readTree(tools.execute("search_knowledge",
                "{\"query\":\"膝盖\",\"topK\":10}"));
        List<String> bobFiles = fileNames(bobs);
        assertThat(bobFiles).contains("bob-体检.txt", "公共指南.txt");
        assertThat(bobFiles).doesNotContain("alice-体检.txt");
    }

    @Test
    void topK_生效_缺_query_报错_查不到返回空数组() throws Exception {
        seedDoc(alice, "PRIVATE", "a1.txt", "蛋白质摄入建议一：每天 1.6 克。");
        seedDoc(alice, "PRIVATE", "a2.txt", "蛋白质摄入建议二：训练日 2.0 克。");
        seedDoc(alice, "PRIVATE", "a3.txt", "蛋白质摄入建议三：分散到每餐。");

        as(alice);
        JsonNode all = json.readTree(tools.execute("search_knowledge", "{\"query\":\"蛋白质\"}"));
        assertThat(all.get("count").asInt()).isEqualTo(3);

        JsonNode two = json.readTree(tools.execute("search_knowledge",
                "{\"query\":\"蛋白质\",\"topK\":2}"));
        assertThat(two.get("count").asInt()).isEqualTo(2);

        JsonNode none = json.readTree(tools.execute("search_knowledge",
                "{\"query\":\"完全不存在的关键词\"}"));
        assertThat(none.get("count").asInt()).isZero();
        assertThat(none.get("results").isArray()).isTrue();
        assertThat(none.get("results").size()).isZero();

        // 缺 query：让模型看到明确错误（它会改参数重试），而不是返回空结果骗它「没有资料」
        assertThatThrownBy(() -> tools.execute("search_knowledge", "{}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("缺少参数 query");
    }

    @Test
    void embedding_不可用时降级为纯_BM25_并标记_degraded() throws Exception {
        seedDoc(alice, "PRIVATE", "a.txt", "蛋白质摄入建议：每天 1.6 克。");
        embeddings.failure = com.change.kb.KbFakes.embeddingDown();

        as(alice);
        JsonNode out = json.readTree(tools.execute("search_knowledge", "{\"query\":\"蛋白质\"}"));
        assertThat(out.get("degraded").asBoolean()).isTrue();
        assertThat(out.get("count").asInt()).isEqualTo(1);
        assertThat(fileNames(out)).containsExactly("a.txt");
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

    private void as(AppUser u) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        u, null, List.of(new SimpleGrantedAuthority("ROLE_" + u.role))));
    }

    private static List<String> fileNames(JsonNode out) {
        List<String> names = new ArrayList<>();
        out.path("results").forEach(n -> names.add(n.path("fileName").asText()));
        return names;
    }

    /** 造一篇文档 + 一条内存索引 chunk。`owner` 是上传者/归属用户；PUBLIC 时 visibility=PUBLIC。 */
    private void seedDoc(AppUser owner, String visibility, String fileName, String content) {
        KbLibrary lib = new KbLibrary();
        lib.userId = KbLibrary.VISIBILITY_PUBLIC.equals(visibility) ? null : owner.id;
        lib.name = "库-" + UUID.randomUUID().toString().substring(0, 6);
        lib.visibility = visibility;
        lib.createdAt = LocalDateTime.now();
        lib = libraries.save(lib);

        KbDocument d = new KbDocument();
        d.libraryId = lib.id;
        d.userId = owner.id;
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
                d.id + ":0", d.id, lib.id, owner.id, visibility, 0, null,
                content, vec, "fake-embedding", LocalDateTime.now().toString())));
    }
}
