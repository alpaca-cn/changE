package com.change.kb;

import com.change.domain.AppUser;
import com.change.rag.IndexChunk;
import com.change.rag.SearchException;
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
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 知识库接口的契约测试（P3 上传 + P4 检索）。
 *
 * <h2>为什么测到「真实链路」这么深</h2>
 *
 * 这组接口的复杂度不在单个方法，而在**约定**：分片 key 怎么拼、complete 用哪个字段
 * 找文档、处理流水线写进索引的 userId 是库主还是上传者、检索的过滤条件放在哪、
 * 删除时三个存储谁先谁后。只测 Controller 的 mock 会把这些约定全绕过去。
 * 所以这里保留真实的 SQLite、真实的 Service、真实的分片整理与 Tika 解析，
 * 只把进程外的 MinIO / embedding / OCR / ES 换成内存替身（见 {@link KbFakes}）。
 *
 * <h2>分片大小</h2>
 *
 * 生产的最小分片是 256 KB，测试里为了能用几十字节的文本覆盖多分片路径，把下限
 * 临时调成 8 字节（见 {@code @SpringBootTest.properties}）。合并逻辑与分片大小无关。
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(KbTestConfig.class)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:sqlite:${user.dir}/target/data/kb-api.db"
                + "?busy_timeout=5000&foreign_keys=true&journal_mode=WAL",
        "change.kb.chunk-size-min=8",
        "change.kb.chunk-size-max=1024",
        "change.kb.default-chunk-size=1024"
})
class KbApiTest extends LoggedInTestBase {

    static {
        // 每次重建库文件：V15 之后若迁移内容还在改，旧文件的 Flyway checksum 会对不上。
        deleteDbFiles("kb-api.db");
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;
    @Autowired DocumentProcessor processor;
    @Autowired KbFakes.FakeObjectStorage storage;
    @Autowired KbFakes.FakeTrigger trigger;
    @Autowired KbFakes.FakeEmbeddings embeddings;
    @Autowired KbFakes.FakeSearchIndex searchIndex;

    private AppUser alice;
    private AppUser admin;

    @BeforeEach
    void resetState() {
        jdbc.update("DELETE FROM kb_document");
        jdbc.update("DELETE FROM kb_library");
        storage.reset();
        trigger.reset();
        embeddings.reset();
        searchIndex.reset();
        alice = testUser;
        admin = newUser("kb-admin-" + System.nanoTime() + "@test.local", AppUser.ROLE_ADMIN);
    }

    // ── 建库 / 列库 ────────────────────────────────────────────────

    @Test
    void 建库_私有库默认_公共库仅管理员可建_列表按可见性返回() throws Exception {
        MvcResult created = doPost("/api/kb/libraries",
                "{\"name\":\"我的体检报告\",\"description\":\"2026 年体检\"}", alice);
        assertThat(created.getResponse().getStatus()).isEqualTo(201);
        JsonNode lib = read(created);
        assertThat(lib.get("name").asText()).isEqualTo("我的体检报告");
        assertThat(lib.get("visibility").asText()).isEqualTo("PRIVATE");
        assertThat(lib.get("description").asText()).isEqualTo("2026 年体检");
        assertThat(lib.get("docCount").asLong()).isZero();
        assertThat(lib.get("createdAt").asText()).isNotBlank();
        long privateId = lib.get("id").asLong();

        // 非管理员建公共库 → 403，且错误体是 {error}
        MvcResult forbidden = doPost("/api/kb/libraries",
                "{\"name\":\"公共健身知识\",\"visibility\":\"PUBLIC\"}", alice);
        assertThat(forbidden.getResponse().getStatus()).isEqualTo(403);
        assertThat(read(forbidden).get("error").asText()).contains("管理员");

        // 管理员建公共库 → 201
        MvcResult pub = doPost("/api/kb/libraries",
                "{\"name\":\"公共健身知识\",\"visibility\":\"PUBLIC\"}", admin);
        assertThat(pub.getResponse().getStatus()).isEqualTo(201);
        JsonNode pubNode = read(pub);
        assertThat(pubNode.get("visibility").asText()).isEqualTo("PUBLIC");
        long publicId = pubNode.get("id").asLong();

        // 管理员也只看到「自己的私有库 + 公共库」——看不到 alice 的私有库。
        // 需求原文：「个人库（每人独立，仅本人可检索）」；管理员没有越过这条线的特权。
        JsonNode adminList = read(doGet("/api/kb/libraries", admin));
        assertThat(ids(adminList)).containsExactly(publicId);

        // 普通用户看得到自己的私有库 + 公共库
        JsonNode aliceList = read(doGet("/api/kb/libraries", alice));
        assertThat(ids(aliceList)).containsExactlyInAnyOrder(privateId, publicId);

        // 参数校验：空名称 / 非法 visibility → 400
        assertThat(doPost("/api/kb/libraries", "{\"name\":\"   \"}", alice).getResponse().getStatus())
                .isEqualTo(400);
        assertThat(doPost("/api/kb/libraries", "{\"name\":\"x\",\"visibility\":\"SECRET\"}", alice)
                .getResponse().getStatus()).isEqualTo(400);
    }

    // ── 上传全链路 ─────────────────────────────────────────────────

    @Test
    void 分片上传_服务端合并_解析索引_检索_删除() throws Exception {
        long libId = createLibrary(alice, "训练笔记", "PRIVATE");
        byte[] bytes = ("蛋白质摄入建议\n\n每天每公斤体重摄入 1.6 克蛋白质。\n\n"
                + "深蹲时膝盖不要内扣，核心收紧。").getBytes(StandardCharsets.UTF_8);

        // 32 字节一片：几十字节的文本就能覆盖多分片
        UploadSession up = initUpload(alice, libId, "训练笔记.txt", bytes.length, 32);
        assertThat(up.chunks).isGreaterThan(1);
        // 真机踩到的第一个坑：预签名本身不创建桶，桶不存在时浏览器分片 PUT 会 404
        // NoSuchBucket。init 必须「先 ensureBucket，再签 URL」——顺序也要钉住。
        assertThat(storage.calls).first().isEqualTo("ensureBucket");
        assertThat(storage.ensureBucketCount).isGreaterThanOrEqualTo(1);
        assertThat(up.urls).hasSize(up.chunks);
        for (int i = 0; i < up.chunks; i++) {
            assertThat(up.urls.get(i))
                    .contains(up.objectKey + ".part." + (i + 1))
                    .contains("X-Amz-Signature=fake")
                    .contains("X-Amz-Expires=900");
        }
        // 对象路径由 uploadId 生成，不含原始文件名（中文/路径/../ 都不进 MinIO key）
        assertThat(up.objectKey).startsWith("kb/" + libId + "/").endsWith(".txt");
        assertThat(up.objectKey).doesNotContain("训练笔记");

        // init 后列表立刻有一条 UPLOADING，用户看得到「正在上传」
        JsonNode docs = read(doGet("/api/kb/libraries/" + libId + "/documents", alice));
        assertThat(docs.get("total").asLong()).isEqualTo(1);
        assertThat(docs.get("items").get(0).get("status").asText()).isEqualTo("UPLOADING");

        // 模拟浏览器把三个分片直传完成（不经过后端）
        storage.putParts(up.objectKey, up.chunks, bytes);

        // complete → 202 + PROCESSING，并触发异步处理
        MvcResult completed = doPost("/api/kb/upload/complete",
                "{\"uploadId\":\"" + up.uploadId + "\"}", alice);
        assertThat(completed.getResponse().getStatus()).isEqualTo(202);
        JsonNode c = read(completed);
        long docId = c.get("documentId").asLong();
        assertThat(c.get("status").asText()).isEqualTo("PROCESSING");
        assertThat(storage.composeCalls).containsExactly(up.objectKey);
        assertThat(trigger.triggered).containsExactly(docId);
        // 分片已清理（只清分片前缀，不动最终对象）
        assertThat(storage.objects).doesNotContainKey(up.objectKey + ".part.1");
        assertThat(storage.objects).containsKey(up.objectKey);
        assertThat(storage.removedPrefixes).containsExactly(up.objectKey + ".part.");

        // 处理流水线（生产是异步线程，测试里同步跑，避免 sleep 等线程）
        processor.process(docId);

        docs = read(doGet("/api/kb/libraries/" + libId + "/documents", alice));
        JsonNode item = docs.get("items").get(0);
        assertThat(item.get("status").asText()).isEqualTo("READY");
        assertThat(item.get("chunkCount").asInt()).isGreaterThan(0);
        assertThat(item.get("error").isNull()).isTrue();
        assertThat(item.get("fileName").asText()).isEqualTo("训练笔记.txt");

        // 写进索引的元数据：归属、可见性、向量模型、向量维度、chunkId 规则
        List<IndexChunk> indexed = searchIndex.byDocument.get(docId);
        assertThat(indexed).isNotEmpty();
        IndexChunk first = indexed.get(0);
        assertThat(first.libraryId()).isEqualTo(libId);
        assertThat(first.userId()).isEqualTo(alice.id);
        assertThat(first.visibility()).isEqualTo("PRIVATE");
        assertThat(first.embeddingModel()).isEqualTo("fake-embedding");
        assertThat(first.embedding()).hasSize(1024);
        assertThat(first.chunkId()).isEqualTo(docId + ":0");
        assertThat(first.content()).contains("蛋白质");
        // 标题为空时 embedding 输入就是正文本身
        assertThat(embeddings.inputs).anyMatch(t -> t.contains("蛋白质"));

        // 检索：命中文件名、正文、RRF 分数与两路排名
        JsonNode search = read(doGet("/api/kb/search?q=" + enc("蛋白质"), alice));
        assertThat(search.get("query").asText()).isEqualTo("蛋白质");
        assertThat(search.get("degraded").asBoolean()).isFalse();
        assertThat(search.get("hits").size()).isGreaterThan(0);
        JsonNode hit = search.get("hits").get(0);
        assertThat(hit.get("documentId").asLong()).isEqualTo(docId);
        assertThat(hit.get("fileName").asText()).isEqualTo("训练笔记.txt");
        assertThat(hit.get("content").asText()).contains("蛋白质");
        assertThat(hit.get("rrfScore").asDouble()).isGreaterThan(0);
        assertThat(hit.get("bm25Rank").asInt()).isEqualTo(1);
        assertThat(hit.get("knnRank").asInt()).isEqualTo(1);

        // 删除：204、无正文；三个存储都被清理
        MvcResult deleted = doDelete("/api/kb/documents/" + docId, alice);
        assertThat(deleted.getResponse().getStatus()).isEqualTo(204);
        assertThat(deleted.getResponse().getContentAsString()).isEmpty();
        assertThat(searchIndex.byDocument).doesNotContainKey(docId);
        assertThat(searchIndex.deleteCalls).contains(docId);
        assertThat(storage.objects).doesNotContainKey(up.objectKey);
        assertThat(read(doGet("/api/kb/libraries/" + libId + "/documents", alice))
                .get("total").asLong()).isZero();
        // 删完检索不到
        assertThat(read(doGet("/api/kb/search?q=" + enc("蛋白质"), alice))
                .get("hits").size()).isZero();
    }

    @Test
    void 合并失败_落_FAILED_并留下可读原因_重复_complete_不重复合并() throws Exception {
        long libId = createLibrary(alice, "半截上传", "PRIVATE");
        byte[] bytes = "一二三四五六七八九十".repeat(10).getBytes(StandardCharsets.UTF_8);
        UploadSession up = initUpload(alice, libId, "笔记.txt", bytes.length, 16);
        assertThat(up.chunks).isGreaterThan(1);

        // 只传第一片，其余缺失 → compose 失败
        storage.objects.put(KbUploadService.partKey(up.objectKey, 1), new byte[]{1, 2, 3});

        MvcResult completed = doPost("/api/kb/upload/complete",
                "{\"uploadId\":\"" + up.uploadId + "\"}", alice);
        assertThat(completed.getResponse().getStatus()).isEqualTo(202);
        JsonNode c = read(completed);
        assertThat(c.get("status").asText()).isEqualTo("FAILED");
        long docId = c.get("documentId").asLong();
        assertThat(trigger.triggered).isEmpty();

        JsonNode item = read(doGet("/api/kb/libraries/" + libId + "/documents", alice))
                .get("items").get(0);
        assertThat(item.get("id").asLong()).isEqualTo(docId);
        assertThat(item.get("status").asText()).isEqualTo("FAILED");
        assertThat(item.get("error").asText()).contains("合并分片失败");

        // 幂等：重复 complete 原样返回 FAILED，不再打一次 compose
        MvcResult again = doPost("/api/kb/upload/complete",
                "{\"uploadId\":\"" + up.uploadId + "\"}", alice);
        assertThat(again.getResponse().getStatus()).isEqualTo(202);
        assertThat(read(again).get("status").asText()).isEqualTo("FAILED");
        assertThat(storage.composeCalls).hasSize(1);
    }

    @Test
    void 处理队列不可用时_complete_直接标_FAILED() throws Exception {
        long libId = createLibrary(alice, "队列满", "PRIVATE");
        byte[] bytes = "深蹲时膝盖不要内扣。\n\n核心收紧。".getBytes(StandardCharsets.UTF_8);
        UploadSession up = initUpload(alice, libId, "笔记.txt", bytes.length, 16);
        storage.putParts(up.objectKey, up.chunks, bytes);
        trigger.failure = new RuntimeException("线程池队列已满（测试注入）");

        MvcResult completed = doPost("/api/kb/upload/complete",
                "{\"uploadId\":\"" + up.uploadId + "\"}", alice);
        assertThat(completed.getResponse().getStatus()).isEqualTo(202);
        assertThat(read(completed).get("status").asText()).isEqualTo("FAILED");
        JsonNode item = read(doGet("/api/kb/libraries/" + libId + "/documents", alice))
                .get("items").get(0);
        assertThat(item.get("status").asText()).isEqualTo("FAILED");
        assertThat(item.get("error").asText()).contains("处理队列");
    }

    // ── init 参数校验 ──────────────────────────────────────────────

    @Test
    void init_校验类型_大小_分片_文件名与权限() throws Exception {
        long privateId = createLibrary(alice, "校验库", "PRIVATE");

        // 扩展名白名单
        assertThat(initRaw(alice, "{\"libraryId\":" + privateId
                + ",\"fileName\":\"病毒.exe\",\"fileSize\":100,\"chunkSize\":16}")
                .getResponse().getStatus()).isEqualTo(400);
        assertThat(read(initRaw(alice, "{\"libraryId\":" + privateId
                + ",\"fileName\":\"病毒.exe\",\"fileSize\":100,\"chunkSize\":16}"))
                .get("error").asText()).contains("不支持");

        // 大小为 0 / 超过 20 MB
        assertThat(initRaw(alice, "{\"libraryId\":" + privateId
                + ",\"fileName\":\"a.txt\",\"fileSize\":0,\"chunkSize\":16}")
                .getResponse().getStatus()).isEqualTo(400);
        assertThat(initRaw(alice, "{\"libraryId\":" + privateId
                + ",\"fileName\":\"a.txt\",\"fileSize\":" + (21L * 1024 * 1024) + ",\"chunkSize\":1024}")
                .getResponse().getStatus()).isEqualTo(400);

        // 分片大小越界
        assertThat(initRaw(alice, "{\"libraryId\":" + privateId
                + ",\"fileName\":\"a.txt\",\"fileSize\":100,\"chunkSize\":4}")
                .getResponse().getStatus()).isEqualTo(400);
        assertThat(initRaw(alice, "{\"libraryId\":" + privateId
                + ",\"fileName\":\"a.txt\",\"fileSize\":100,\"chunkSize\":2048}")
                .getResponse().getStatus()).isEqualTo(400);

        // 文件名缺省 / 带路径：带路径的只取最后一段（防穿越；对象 key 仍不含文件名）
        assertThat(initRaw(alice, "{\"libraryId\":" + privateId
                + ",\"fileSize\":100,\"chunkSize\":16}").getResponse().getStatus()).isEqualTo(400);
        MvcResult withPath = initRaw(alice, "{\"libraryId\":" + privateId
                + ",\"fileName\":\"C:\\\\fakepath\\\\体检报告.pdf\",\"fileSize\":100,\"chunkSize\":16}");
        assertThat(withPath.getResponse().getStatus()).isEqualTo(200);
        JsonNode up = read(withPath);
        assertThat(up.get("objectKey").asText()).endsWith(".pdf").doesNotContain("体检报告");

        // 不存在的库 → 404
        assertThat(initRaw(alice, "{\"libraryId\":999999,\"fileName\":\"a.txt\""
                + ",\"fileSize\":100,\"chunkSize\":16}").getResponse().getStatus()).isEqualTo(404);

        // 文件太小 → 1 个分片（默认 1 MiB 分片）
        MvcResult single = initRaw(alice, "{\"libraryId\":" + privateId
                + ",\"fileName\":\"a.txt\",\"fileSize\":100}");
        assertThat(single.getResponse().getStatus()).isEqualTo(200);
        assertThat(read(single).get("chunks").asInt()).isEqualTo(1);

        // 公共库：普通用户不能上传（403），管理员可以（200）
        long publicId = createLibrary(admin, "公共库", "PUBLIC");
        MvcResult forbidden = initRaw(alice, "{\"libraryId\":" + publicId
                + ",\"fileName\":\"a.txt\",\"fileSize\":100,\"chunkSize\":16}");
        assertThat(forbidden.getResponse().getStatus()).isEqualTo(403);
        assertThat(read(forbidden).get("error").asText()).contains("管理员");
        assertThat(initRaw(admin, "{\"libraryId\":" + publicId
                + ",\"fileName\":\"a.txt\",\"fileSize\":100,\"chunkSize\":16}")
                .getResponse().getStatus()).isEqualTo(200);

        // MinIO 不可达（ensureBucket 失败）：503，且不留下孤儿 UPLOADING 文档
        long before = read(doGet("/api/kb/libraries/" + privateId + "/documents", alice))
                .get("total").asLong();
        storage.ensureBucketFailure = new com.change.kb.storage.StorageException("连不上对象存储（测试）");
        MvcResult down = initRaw(alice, "{\"libraryId\":" + privateId
                + ",\"fileName\":\"a.txt\",\"fileSize\":100,\"chunkSize\":16}");
        assertThat(down.getResponse().getStatus()).isEqualTo(503);
        assertThat(read(down).get("error").asText()).contains("对象存储");
        assertThat(read(doGet("/api/kb/libraries/" + privateId + "/documents", alice))
                .get("total").asLong()).isEqualTo(before);
        storage.ensureBucketFailure = null;

        // 建桶成功但签 URL 失败：同样 503 且不落库
        storage.presignFailure = new com.change.kb.storage.StorageException("生成上传地址失败（测试）");
        MvcResult downSign = initRaw(alice, "{\"libraryId\":" + privateId
                + ",\"fileName\":\"a.txt\",\"fileSize\":100,\"chunkSize\":16}");
        assertThat(downSign.getResponse().getStatus()).isEqualTo(503);
        assertThat(read(doGet("/api/kb/libraries/" + privateId + "/documents", alice))
                .get("total").asLong()).isEqualTo(before);
        storage.presignFailure = null;

        // complete 的参数校验
        assertThat(doPost("/api/kb/upload/complete", "{}", alice).getResponse().getStatus())
                .isEqualTo(400);
        assertThat(doPost("/api/kb/upload/complete", "{\"uploadId\":\"u_not_exist\"}", alice)
                .getResponse().getStatus()).isEqualTo(404);
    }

    @Test
    void 上传超时的_UPLOADING_文档_列列表时惰性标为_FAILED() throws Exception {
        long libId = createLibrary(alice, "超时库", "PRIVATE");
        UploadSession stale = initUpload(alice, libId, "旧的.txt", 100, 16);
        UploadSession fresh = initUpload(alice, libId, "新的.txt", 100, 16);

        // 模拟「用户关掉标签页 / 分片 PUT 全失败后没人调 complete」：把旧的拨到 30 分钟前
        jdbc.update("UPDATE kb_document SET created_at = ? WHERE upload_id = ?",
                LocalDateTime.now().minusMinutes(30).toString(), stale.uploadId);

        JsonNode docs = read(doGet("/api/kb/libraries/" + libId + "/documents", alice));
        assertThat(docs.get("total").asLong()).isEqualTo(2);
        // 按 id 倒序：新的在前
        JsonNode freshItem = docs.get("items").get(0);
        JsonNode staleItem = docs.get("items").get(1);
        assertThat(freshItem.get("status").asText()).isEqualTo("UPLOADING");
        assertThat(staleItem.get("status").asText()).isEqualTo("FAILED");
        assertThat(staleItem.get("error").asText()).contains("上传超时");

        // 惰性转换已落库：再读一次仍是 FAILED（不会每轮都重写）
        JsonNode again = read(doGet("/api/kb/libraries/" + libId + "/documents", alice));
        assertThat(again.get("items").get(1).get("status").asText()).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject(
                "SELECT status FROM kb_document WHERE upload_id = ?", String.class, stale.uploadId))
                .isEqualTo("FAILED");
        // 新上传仍是 UPLOADING，不受影响
        assertThat(jdbc.queryForObject(
                "SELECT status FROM kb_document WHERE upload_id = ?", String.class, fresh.uploadId))
                .isEqualTo("UPLOADING");
    }

    // ── 检索 ───────────────────────────────────────────────────────

    @Test
    void 检索_embedding_不可用时降级为纯_BM25_并明确标记() throws Exception {
        long libId = createLibrary(alice, "降级库", "PRIVATE");
        byte[] bytes = "蛋白质摄入建议\n\n每天每公斤体重摄入 1.6 克蛋白质。".getBytes(StandardCharsets.UTF_8);
        long docId = uploadAndProcess(alice, libId, "营养.txt", bytes);

        embeddings.failure = KbFakes.embeddingDown();
        JsonNode result = read(doGet("/api/kb/search?q=" + enc("蛋白质"), alice));

        assertThat(result.get("degraded").asBoolean()).isTrue();
        assertThat(result.get("hits").size()).isGreaterThan(0);
        JsonNode hit = result.get("hits").get(0);
        assertThat(hit.get("documentId").asLong()).isEqualTo(docId);
        assertThat(hit.get("bm25Rank").asInt()).isEqualTo(1);
        // 没走向量那一路：单路结果里没有 knnRank（JSON null）
        assertThat(hit.get("knnRank").isNull()).isTrue();
        // 传给索引的请求确实没有 queryEmbedding
        assertThat(searchIndex.requests.get(searchIndex.requests.size() - 1).queryEmbedding()).isNull();

        // 查不到任何字面匹配时返回空数组（不是 500）
        embeddings.failure = null;
        assertThat(read(doGet("/api/kb/search?q=" + enc("完全不存在的词"), alice))
                .get("hits").size()).isZero();
    }

    @Test
    void 检索_参数校验与_topK_截断() throws Exception {
        // 缺 q → 400 {error}（不是 Spring 默认的英文错误体）
        MvcResult missing = mvc.perform(get("/api/kb/search")
                .header("Authorization", token(alice))).andReturn();
        assertThat(missing.getResponse().getStatus()).isEqualTo(400);
        assertThat(read(missing).get("error").asText()).contains("缺少参数");

        // 空白 q → 400
        assertThat(doGet("/api/kb/search?q=" + enc("   "), alice).getResponse().getStatus())
                .isEqualTo(400);
        // topK 越界
        assertThat(doGet("/api/kb/search?q=" + enc("蛋白") + "&topK=0", alice)
                .getResponse().getStatus()).isEqualTo(400);
        assertThat(doGet("/api/kb/search?q=" + enc("蛋白") + "&topK=21", alice)
                .getResponse().getStatus()).isEqualTo(400);

        // 三篇都提到「蛋白质」，topK=2 只回两条
        long libId = createLibrary(alice, "多文档", "PRIVATE");
        for (int i = 1; i <= 3; i++) {
            byte[] bytes = ("蛋白质来源之" + i + "\n\n第 " + i + " 篇讲蛋白质。").getBytes(StandardCharsets.UTF_8);
            uploadAndProcess(alice, libId, "doc" + i + ".txt", bytes);
        }
        JsonNode two = read(doGet("/api/kb/search?q=" + enc("蛋白质") + "&topK=2", alice));
        assertThat(two.get("hits").size()).isEqualTo(2);

        // 超出 500 字的查询被截断后再送检索（不因长度被 ES 拒绝）
        String longQuery = "蛋白质".repeat(300);
        JsonNode longResult = read(doGet("/api/kb/search?q=" + enc(longQuery), alice));
        assertThat(longResult.get("query").asText()).hasSize(500);
        assertThat(searchIndex.requests.get(searchIndex.requests.size() - 1).query()).hasSize(500);
    }

    // ── 删除 ───────────────────────────────────────────────────────

    @Test
    void 删除时_ES_失败_返回_503_且数据库记录保留_可重试() throws Exception {
        long libId = createLibrary(alice, "删除失败重试", "PRIVATE");
        byte[] bytes = "深蹲时膝盖不要内扣。".getBytes(StandardCharsets.UTF_8);
        long docId = uploadAndProcess(alice, libId, "深蹲.txt", bytes);

        searchIndex.deleteFailure = new SearchException("Elasticsearch 不可达（测试）");
        MvcResult failed = doDelete("/api/kb/documents/" + docId, alice);
        assertThat(failed.getResponse().getStatus()).isEqualTo(503);
        assertThat(read(failed).get("error").asText()).contains("Elasticsearch");
        // 数据库行还在、对象还在——用户可重试
        assertThat(read(doGet("/api/kb/libraries/" + libId + "/documents", alice))
                .get("total").asLong()).isEqualTo(1);
        assertThat(storage.objects).isNotEmpty();

        searchIndex.deleteFailure = null;
        assertThat(doDelete("/api/kb/documents/" + docId, alice).getResponse().getStatus())
                .isEqualTo(204);
        assertThat(read(doGet("/api/kb/libraries/" + libId + "/documents", alice))
                .get("total").asLong()).isZero();
        assertThat(storage.objects).isEmpty();
    }

    // ── 辅助 ───────────────────────────────────────────────────────

    private record UploadSession(String uploadId, String objectKey, int chunks, List<String> urls) {}

    private AppUser newUser(String email, String role) {
        AppUser u = new AppUser();
        u.email = email;
        u.passwordHash = "$2a$10$notarealhashnotarealhashnotarealhashnotarealhashnotareal";
        u.role = role;
        u.enabled = true;
        u.createdAt = java.time.LocalDateTime.now();
        return users.save(u);
    }

    @Autowired com.change.repo.AppUserRepo users;

    private String token(AppUser who) {
        return "Bearer " + jwt.issueAccess(who.id, who.role);
    }

    /**
     * 发 GET。路径里的查询串会被拆成 `param(...)` 交给 MockMvc 编码。
     *
     * <p><b>为什么不能直接 `mvc.perform(get("/api/kb/search?q=" + enc("蛋白质")))`</b>：
     * MockMvc 的 `get(String)` 把参数当 URI 模板，会把已经编码过的 `%E8...` 再编码一次
     * 成 `%25E8...`；服务端解出来是字面量「%E8%9B%8B...」，表现为「搜不到 / 空白查询
     * 没被识别为空白」。真实浏览器发出的就是一次编码的 URL，所以这里用 param 让
     * MockMvc 做那唯一一次编码。（`get(URI)` 同样会再编码，实测不行。）
     */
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

    private MvcResult initRaw(AppUser who, String body) throws Exception {
        return doPost("/api/kb/upload/init", body, who);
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
        MvcResult r = initRaw(who, "{\"libraryId\":" + libId
                + ",\"fileName\":\"" + fileName + "\",\"fileSize\":" + fileSize
                + ",\"chunkSize\":" + chunkSize + "}");
        assertThat(r.getResponse().getStatus()).as("init 应成功：" + body(r)).isEqualTo(200);
        JsonNode n = read(r);
        List<String> urls = new ArrayList<>();
        n.get("chunkUploadUrls").forEach(u -> urls.add(u.asText()));
        return new UploadSession(n.get("uploadId").asText(), n.get("objectKey").asText(),
                n.get("chunks").asInt(), urls);
    }

    /** init → 模拟直传 → complete → 同步跑完处理。返回文档 id。 */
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
                // 删不掉（比如别的进程占着）就让它去：Flyway 仍会校验并报出真实原因
            }
        }
    }
}
