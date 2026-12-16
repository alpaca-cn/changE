package com.change.kb;

import com.change.domain.AppUser;
import com.change.repo.AppUserRepo;
import com.change.security.JwtService;
import com.change.security.LoggedInTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 知识库的双用户隔离测试——**模拟攻击**，不是测「正常用户能不能用」。
 *
 * <h2>为什么单独一个类</h2>
 *
 * 多用户隔离的漏洞是静默的：不报错、不崩溃，只是把别人的体检报告返回了。
 * 只测「alice 能看到自己的」永远发现不了「bob 也能看到 alice 的」。这里用两个真实
 * 账号（再加一个管理员）互相访问，每一条都问：
 * <b>bob 能不能拿到 alice 的库 / 文档 / chunk？能不能往她的库里传？能不能删她的文档？</b>
 *
 * <h2>管理员也不能看别人的私有库</h2>
 *
 * 需求：「公共库所有人可检索；个人库每人独立，仅本人可检索」。管理员只多了「建公共库、
 * 往公共库上传、整理公共库文档」的权限，**不是**「能看所有人的私有数据」。这条在这里
 * 被显式钉住——否则哪天有人顺手给 requireReadable 加个 `|| isAdmin`，测试会红。
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(KbTestConfig.class)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:sqlite:${user.dir}/target/data/kb-isolation.db"
                + "?busy_timeout=5000&foreign_keys=true&journal_mode=WAL",
        "change.kb.chunk-size-min=8",
        "change.kb.chunk-size-max=1024",
        "change.kb.default-chunk-size=1024"
})
class KbIsolationTest extends LoggedInTestBase {

    static {
        deleteDbFiles("kb-isolation.db");
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;
    @Autowired AppUserRepo users;
    @Autowired DocumentProcessor processor;
    @Autowired KbFakes.FakeObjectStorage storage;
    @Autowired KbFakes.FakeTrigger trigger;
    @Autowired KbFakes.FakeEmbeddings embeddings;
    @Autowired KbFakes.FakeSearchIndex searchIndex;

    private AppUser alice;
    private AppUser bob;
    private AppUser admin;
    private AppUser admin2;

    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM kb_document");
        jdbc.update("DELETE FROM kb_library");
        storage.reset();
        trigger.reset();
        embeddings.reset();
        searchIndex.reset();
        alice = testUser;
        bob = newUser("kb-bob-" + System.nanoTime() + "@test.local", AppUser.ROLE_USER);
        admin = newUser("kb-root-" + System.nanoTime() + "@test.local", AppUser.ROLE_ADMIN);
        admin2 = newUser("kb-root2-" + System.nanoTime() + "@test.local", AppUser.ROLE_ADMIN);
    }

    // ── 另一个普通用户 ─────────────────────────────────────────────

    @Test
    void 别人的私有库_列不到_读不到_传不进_删不掉_搜不到() throws Exception {
        long aliceLib = createLibrary(alice, "alice 的体检报告", "PRIVATE");
        long aliceDoc = uploadAndProcess(alice, aliceLib, "体检.txt",
                "尿酸偏高，建议少喝含糖饮料。".getBytes(StandardCharsets.UTF_8));

        // 列表：bob 看不到 alice 的私有库
        assertThat(ids(read(doGet("/api/kb/libraries", bob)))).isEmpty();

        // 列文档 / 读库：404（不是 403——不泄漏「这个 id 存在」）
        assertThat(doGet("/api/kb/libraries/" + aliceLib + "/documents", bob)
                .getResponse().getStatus()).isEqualTo(404);

        // 往 alice 的库里 init 上传：404
        MvcResult init = doPost("/api/kb/upload/init",
                "{\"libraryId\":" + aliceLib + ",\"fileName\":\"x.txt\",\"fileSize\":10,\"chunkSize\":16}",
                bob);
        assertThat(init.getResponse().getStatus()).isEqualTo(404);

        // 拿 alice 的 uploadId 去 complete：bob 不能替别人合并（也不会触发处理）
        UploadSession aliceUpload = initUpload(alice, aliceLib, "补传.txt", 10, 16);
        storage.putParts(aliceUpload.objectKey, aliceUpload.chunks,
                "一二三四五六七八九十".getBytes(StandardCharsets.UTF_8));
        int triggeredBefore = trigger.triggered.size();
        assertThat(doPost("/api/kb/upload/complete",
                "{\"uploadId\":\"" + aliceUpload.uploadId + "\"}", bob)
                .getResponse().getStatus()).isEqualTo(404);
        assertThat(trigger.triggered).hasSize(triggeredBefore);

        // 删 alice 的文档：404，且文档仍在（alice 的正式文档 + 刚才那条补传的 UPLOADING，共 2 条）
        assertThat(doDelete("/api/kb/documents/" + aliceDoc, bob).getResponse().getStatus())
                .isEqualTo(404);
        assertThat(read(doGet("/api/kb/libraries/" + aliceLib + "/documents", alice))
                .get("total").asLong()).isEqualTo(2);

        // 检索：bob 搜不到 alice 的私有内容；传给索引的过滤用户是 bob
        assertThat(read(doGet("/api/kb/search?q=" + enc("尿酸"), bob)).get("hits").size()).isZero();
        assertThat(searchIndex.requests.get(searchIndex.requests.size() - 1).userId())
                .isEqualTo(bob.id);
        // 指定 alice 的 libId 也搜不了
        assertThat(doGet("/api/kb/search?q=" + enc("尿酸") + "&libraryId=" + aliceLib, bob)
                .getResponse().getStatus()).isEqualTo(404);

        // alice 自己一切正常
        assertThat(read(doGet("/api/kb/libraries", alice)).get(0).get("id").asLong())
                .isEqualTo(aliceLib);
        assertThat(read(doGet("/api/kb/search?q=" + enc("尿酸"), alice)).get("hits").size())
                .isEqualTo(1);
    }

    @Test
    void 两个普通用户的私有库互不可见_各自只能搜到自己的() throws Exception {
        long aliceLib = createLibrary(alice, "alice 的库", "PRIVATE");
        long bobLib = createLibrary(bob, "bob 的库", "PRIVATE");
        long aliceDoc = uploadAndProcess(alice, aliceLib, "a.txt",
                "深蹲时膝盖不要内扣。".getBytes(StandardCharsets.UTF_8));
        long bobDoc = uploadAndProcess(bob, bobLib, "b.txt",
                "硬拉时背部保持中立。".getBytes(StandardCharsets.UTF_8));

        // 关键词相同但内容不同：alice 搜「深蹲」只有自己的；bob 搜「硬拉」只有自己的
        JsonNode aliceHits = read(doGet("/api/kb/search?q=" + enc("深蹲"), alice)).get("hits");
        assertThat(aliceHits.size()).isEqualTo(1);
        assertThat(aliceHits.get(0).get("documentId").asLong()).isEqualTo(aliceDoc);

        JsonNode bobHits = read(doGet("/api/kb/search?q=" + enc("硬拉"), bob)).get("hits");
        assertThat(bobHits.size()).isEqualTo(1);
        assertThat(bobHits.get(0).get("documentId").asLong()).isEqualTo(bobDoc);

        // 互相搜对方的关键词：零命中
        assertThat(read(doGet("/api/kb/search?q=" + enc("硬拉"), alice)).get("hits").size()).isZero();
        assertThat(read(doGet("/api/kb/search?q=" + enc("深蹲"), bob)).get("hits").size()).isZero();
    }

    // ── 管理员 ─────────────────────────────────────────────────────

    @Test
    void 管理员也看不到别人的私有库_但能维护公共库() throws Exception {
        long aliceLib = createLibrary(alice, "alice 的体检报告", "PRIVATE");
        long aliceDoc = uploadAndProcess(alice, aliceLib, "体检.txt",
                "尿酸偏高，建议少喝含糖饮料。".getBytes(StandardCharsets.UTF_8));

        // 管理员列表里没有 alice 的私有库
        assertThat(ids(read(doGet("/api/kb/libraries", admin)))).isEmpty();
        // 管理员读 alice 的库 / 文档 / 检索：全部不可见
        assertThat(doGet("/api/kb/libraries/" + aliceLib + "/documents", admin)
                .getResponse().getStatus()).isEqualTo(404);
        assertThat(read(doGet("/api/kb/search?q=" + enc("尿酸"), admin)).get("hits").size()).isZero();
        assertThat(searchIndex.requests.get(searchIndex.requests.size() - 1).userId())
                .isEqualTo(admin.id);
        // 管理员不能往 alice 的私有库传、不能删她的文档
        assertThat(doPost("/api/kb/upload/init",
                "{\"libraryId\":" + aliceLib + ",\"fileName\":\"x.txt\",\"fileSize\":10,\"chunkSize\":16}",
                admin).getResponse().getStatus()).isEqualTo(404);
        assertThat(doDelete("/api/kb/documents/" + aliceDoc, admin).getResponse().getStatus())
                .isEqualTo(404);

        // 管理员建公共库、上传文档
        long publicLib = createLibrary(admin, "公共健身知识", "PUBLIC");
        long publicDoc = uploadAndProcess(admin, publicLib, "公共.txt",
                "蛋白质摄入建议：每天每公斤体重 1.6 克。".getBytes(StandardCharsets.UTF_8));

        // 普通用户看得到公共库、文档列表、检索到内容
        assertThat(ids(read(doGet("/api/kb/libraries", bob)))).containsExactly(publicLib);
        assertThat(doGet("/api/kb/libraries/" + publicLib + "/documents", bob)
                .getResponse().getStatus()).isEqualTo(200);
        JsonNode hits = read(doGet("/api/kb/search?q=" + enc("蛋白质"), bob)).get("hits");
        assertThat(hits.size()).isEqualTo(1);
        assertThat(hits.get(0).get("documentId").asLong()).isEqualTo(publicDoc);
        assertThat(hits.get(0).get("fileName").asText()).isEqualTo("公共.txt");

        // 普通用户不能往公共库传（403）、不能删公共库的文档（404）
        assertThat(doPost("/api/kb/upload/init",
                "{\"libraryId\":" + publicLib + ",\"fileName\":\"x.txt\",\"fileSize\":10,\"chunkSize\":16}",
                bob).getResponse().getStatus()).isEqualTo(403);
        assertThat(doDelete("/api/kb/documents/" + publicDoc, bob).getResponse().getStatus())
                .isEqualTo(404);
        assertThat(read(doGet("/api/kb/libraries/" + publicLib + "/documents", admin))
                .get("total").asLong()).isEqualTo(1);

        // 另一位管理员可以整理公共库（删文档）；但**不能**删 alice 的私有文档
        assertThat(doDelete("/api/kb/documents/" + aliceDoc, admin2).getResponse().getStatus())
                .isEqualTo(404);
        assertThat(doDelete("/api/kb/documents/" + publicDoc, admin2).getResponse().getStatus())
                .isEqualTo(204);
    }

    // ── 辅助 ───────────────────────────────────────────────────────

    private record UploadSession(String uploadId, String objectKey, int chunks) {}

    private AppUser newUser(String email, String role) {
        AppUser u = new AppUser();
        u.email = email;
        u.passwordHash = "$2a$10$notarealhashnotarealhashnotarealhashnotarealhashnotareal";
        u.role = role;
        u.enabled = true;
        u.createdAt = java.time.LocalDateTime.now();
        return users.save(u);
    }

    private String token(AppUser who) {
        return "Bearer " + jwt.issueAccess(who.id, who.role);
    }

    /** 查询串拆成 param 交给 MockMvc 编码一次；理由见 KbApiTest#doGet（get(String) 会二次编码）。 */
    private MvcResult doGet(String path, AppUser who) throws Exception {
        int q = path.indexOf('?');
        MockHttpServletRequestBuilder b = q < 0 ? get(path) : get(path.substring(0, q));
        if (q >= 0) {
            for (String pair : path.substring(q + 1).split("&")) {
                if (pair.isEmpty()) {
                    continue;
                }
                int eq = pair.indexOf('=');
                String name = eq < 0 ? pair : pair.substring(0, eq);
                String value = eq < 0 ? "" : pair.substring(eq + 1);
                b.param(java.net.URLDecoder.decode(name, StandardCharsets.UTF_8),
                        java.net.URLDecoder.decode(value, StandardCharsets.UTF_8));
            }
        }
        return mvc.perform(b.header("Authorization", token(who))).andReturn();
    }

    private MvcResult doPost(String path, String body, AppUser who) throws Exception {
        MockHttpServletRequestBuilder b = post(path)
                .header("Authorization", token(who))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
        return mvc.perform(b).andReturn();
    }

    private MvcResult doDelete(String path, AppUser who) throws Exception {
        return mvc.perform(delete(path).header("Authorization", token(who))).andReturn();
    }

    private JsonNode read(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static List<Long> ids(JsonNode array) {
        List<Long> out = new ArrayList<>();
        array.forEach(n -> out.add(n.get("id").asLong()));
        return out;
    }

    private long createLibrary(AppUser who, String name, String visibility) throws Exception {
        MvcResult r = doPost("/api/kb/libraries",
                "{\"name\":\"" + name + "\",\"visibility\":\"" + visibility + "\"}", who);
        assertThat(r.getResponse().getStatus()).as("建库应成功：" + body(r)).isEqualTo(201);
        return read(r).get("id").asLong();
    }

    private UploadSession initUpload(AppUser who, long libId, String fileName, long fileSize,
                                     long chunkSize) throws Exception {
        MvcResult r = doPost("/api/kb/upload/init", "{\"libraryId\":" + libId
                + ",\"fileName\":\"" + fileName + "\",\"fileSize\":" + fileSize
                + ",\"chunkSize\":" + chunkSize + "}", who);
        assertThat(r.getResponse().getStatus()).as("init 应成功：" + body(r)).isEqualTo(200);
        JsonNode n = read(r);
        return new UploadSession(n.get("uploadId").asText(), n.get("objectKey").asText(),
                n.get("chunks").asInt());
    }

    private long uploadAndProcess(AppUser who, long libId, String fileName, byte[] bytes) throws Exception {
        UploadSession up = initUpload(who, libId, fileName, bytes.length, 32);
        storage.putParts(up.objectKey, up.chunks, bytes);
        MvcResult completed = doPost("/api/kb/upload/complete",
                "{\"uploadId\":\"" + up.uploadId + "\"}", who);
        assertThat(completed.getResponse().getStatus()).isEqualTo(202);
        long docId = read(completed).get("documentId").asLong();
        processor.process(docId);
        return docId;
    }

    private static void deleteDbFiles(String name) {
        Path dir = Path.of(System.getProperty("user.dir"), "target", "data");
        for (String suffix : new String[]{"", "-wal", "-shm"}) {
            try {
                Files.deleteIfExists(dir.resolve(name + suffix));
            } catch (Exception ignored) {
                // 删不掉就让 Flyway 报真实原因
            }
        }
    }
}
