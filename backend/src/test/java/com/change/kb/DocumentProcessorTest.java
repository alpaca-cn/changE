package com.change.kb;

import com.change.domain.KbDocument;
import com.change.domain.KbLibrary;
import com.change.rag.IndexChunk;
import com.change.rag.SearchException;
import com.change.repo.KbDocumentRepo;
import com.change.repo.KbLibraryRepo;
import com.change.security.LoggedInTestBase;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 文档处理流水线（解析 → 分块 → 向量化 → 写索引 → 状态）的行为测试。
 *
 * <h2>用真的 Tika / POI / 分块器，只假外部服务</h2>
 *
 * 流水线的价值在于「一份真实文件进来，切出来的块对不对、元数据对不对、失败时状态对不对」。
 * 如果把解析器或分块器也 mock 掉，测的就只剩编排顺序了。所以这里：
 * <ul>
 *   <li>真：SQLite、DocumentProcessor、TikaDocumentExtractor、DocumentChunker、异常/状态机；</li>
 *   <li>假：MinIO（内存对象）、embedding（固定向量）、OCR（固定文本）、ES（内存索引）。</li>
 * </ul>
 *
 * <p>没有 {@code @AutoConfigureMockMvc}：这层不测 HTTP，直接调 {@code processor.process}。
 * 异步触发由 {@link KbFakes.FakeTrigger} 替身接管，回合同步可控。
 */
@SpringBootTest
@ActiveProfiles("test")
@Import(KbTestConfig.class)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:sqlite:${user.dir}/target/data/kb-processor.db"
                + "?busy_timeout=5000&foreign_keys=true&journal_mode=WAL"
})
class DocumentProcessorTest extends LoggedInTestBase {

    static {
        deleteDbFiles("kb-processor.db");
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired KbLibraryRepo libraries;
    @Autowired KbDocumentRepo documents;
    @Autowired DocumentProcessor processor;
    @Autowired KbFakes.FakeObjectStorage storage;
    @Autowired KbFakes.FakeEmbeddings embeddings;
    @Autowired KbFakes.FakeOcr ocr;
    @Autowired KbFakes.FakeSearchIndex searchIndex;

    @BeforeEach
    void resetState() {
        jdbc.update("DELETE FROM kb_document");
        jdbc.update("DELETE FROM kb_library");
        storage.reset();
        embeddings.reset();
        ocr.reset();
        searchIndex.reset();
    }

    // ── 正常路径 ───────────────────────────────────────────────────

    @Test
    void txt_文档_解析分块_写索引_元数据正确() {
        KbLibrary lib = newLibrary(KbLibrary.VISIBILITY_PRIVATE);
        byte[] bytes = ("蛋白质摄入建议\n\n每天每公斤体重摄入 1.6 克蛋白质。\n\n"
                + "深蹲时膝盖不要内扣，核心收紧。").getBytes(StandardCharsets.UTF_8);
        KbDocument doc = newProcessingDoc(lib, "训练笔记.txt", bytes);

        processor.process(doc.id);

        KbDocument done = reload(doc.id);
        assertThat(done.status).isEqualTo(KbDocument.STATUS_READY);
        assertThat(done.error).isNull();
        assertThat(done.chunkCount).isGreaterThan(0);

        List<IndexChunk> indexed = searchIndex.byDocument.get(doc.id);
        assertThat(indexed).hasSize(done.chunkCount);
        for (int i = 0; i < indexed.size(); i++) {
            IndexChunk c = indexed.get(i);
            assertThat(c.chunkId()).isEqualTo(doc.id + ":" + i);
            assertThat(c.chunkIndex()).isEqualTo(i);
            assertThat(c.documentId()).isEqualTo(doc.id);
            assertThat(c.libraryId()).isEqualTo(lib.id);
            assertThat(c.userId()).isEqualTo(testUser.id);
            assertThat(c.visibility()).isEqualTo(KbLibrary.VISIBILITY_PRIVATE);
            assertThat(c.embeddingModel()).isEqualTo("fake-embedding");
            assertThat(c.embedding()).hasSize(1024);
            assertThat(c.createdAt()).isNotBlank();
            assertThat(c.content()).isNotBlank();
        }
        String allContent = indexed.stream().map(IndexChunk::content).reduce("", (a, b) -> a + "\n" + b);
        assertThat(allContent).contains("蛋白质").contains("深蹲");

        // 送进 embedding 的就是这些块（没有标题时 = 正文）
        assertThat(embeddings.inputs).hasSize(indexed.size());
        assertThat(embeddings.inputs).anyMatch(t -> t.contains("蛋白质"));
    }

    @Test
    void docx_按标题分层分段_标题透传到_chunk_并拼进_embedding_输入() throws Exception {
        KbLibrary lib = newLibrary(KbLibrary.VISIBILITY_PRIVATE);
        byte[] docx = dxWithHeadings(
                "饮食", "每天每公斤体重摄入 1.6 克蛋白质。",
                "训练", "深蹲时膝盖不要内扣，核心收紧。");
        KbDocument doc = newProcessingDoc(lib, "健身笔记.docx", docx);

        processor.process(doc.id);

        KbDocument done = reload(doc.id);
        assertThat(done.status).isEqualTo(KbDocument.STATUS_READY);
        List<IndexChunk> indexed = searchIndex.byDocument.get(doc.id);
        assertThat(indexed).hasSize(2);

        IndexChunk diet = indexed.get(0);
        assertThat(diet.heading()).contains("饮食");
        assertThat(diet.content()).contains("蛋白质");
        assertThat(diet.content()).doesNotContain("深蹲");

        IndexChunk train = indexed.get(1);
        assertThat(train.heading()).contains("训练");
        assertThat(train.content()).contains("深蹲");
        assertThat(train.content()).doesNotContain("蛋白质");

        // 标题进入 embedding 输入（让「每天 1.6 克」这种没主语的句子带上上下文），
        // 但 content 本身保持纯净、不重复标题。
        assertThat(embeddings.inputs).anyMatch(t -> t.contains("饮食") && t.contains("蛋白质"));
        assertThat(embeddings.inputs).anyMatch(t -> t.contains("训练") && t.contains("深蹲"));
        assertThat(diet.content()).doesNotContain("饮食");
    }

    @Test
    void 图片走_OCR_结果整体一块_不按_512_token_切() {
        KbLibrary lib = newLibrary(KbLibrary.VISIBILITY_PRIVATE);
        byte[] png = new byte[]{(byte) 0x89, 'P', 'N', 'G', 1, 2, 3, 4};
        KbDocument doc = newProcessingDoc(lib, "午餐截图.png", png);
        // 故意远超 512 token 的「识别文本」：图片策略是整体一块，不该被切分
        ocr.text = "鸡胸肉 200 克，米饭 150 克。\n" + "营养说明：".repeat(200);

        processor.process(doc.id);

        KbDocument done = reload(doc.id);
        assertThat(done.status).isEqualTo(KbDocument.STATUS_READY);
        assertThat(done.chunkCount).isEqualTo(1);
        List<IndexChunk> indexed = searchIndex.byDocument.get(doc.id);
        assertThat(indexed).hasSize(1);
        assertThat(indexed.get(0).content()).isEqualTo(ocr.text.trim());
        assertThat(indexed.get(0).content().length()).isGreaterThan(1000);
        // OCR 收到的 MIME 是按扩展名归一化的 image/png，不是客户端乱传的
        assertThat(ocr.contentTypes).containsExactly("image/png");
        assertThat(embeddings.inputs).hasSize(1);
    }

    // ── 失败路径 ───────────────────────────────────────────────────

    @Test
    void 图片_OCR_未配置_落_FAILED_并说清原因() {
        KbLibrary lib = newLibrary(KbLibrary.VISIBILITY_PRIVATE);
        KbDocument doc = newProcessingDoc(lib, "报告.jpg", new byte[]{1, 2, 3});
        ocr.configured = false;

        processor.process(doc.id);

        KbDocument failed = reload(doc.id);
        assertThat(failed.status).isEqualTo(KbDocument.STATUS_FAILED);
        assertThat(failed.error).contains("OCR");
        assertThat(failed.chunkCount).isZero();
        assertThat(searchIndex.byDocument).isEmpty();
        // markFailed 顺手清掉 ES 残留
        assertThat(searchIndex.deleteCalls).contains(doc.id);
    }

    @Test
    void 图片_OCR_没识别到文字_落_FAILED() {
        KbLibrary lib = newLibrary(KbLibrary.VISIBILITY_PRIVATE);
        KbDocument doc = newProcessingDoc(lib, "空白图.png", new byte[]{1});
        ocr.text = "   \n  ";

        processor.process(doc.id);

        KbDocument failed = reload(doc.id);
        assertThat(failed.status).isEqualTo(KbDocument.STATUS_FAILED);
        assertThat(failed.error).contains("没有识别到文字");
    }

    @Test
    void embedding_失败_落_FAILED_不写半成品索引() {
        KbLibrary lib = newLibrary(KbLibrary.VISIBILITY_PRIVATE);
        KbDocument doc = newProcessingDoc(lib, "笔记.txt",
                "深蹲时膝盖不要内扣。".getBytes(StandardCharsets.UTF_8));
        embeddings.failure = KbFakes.embeddingDown();

        processor.process(doc.id);

        KbDocument failed = reload(doc.id);
        assertThat(failed.status).isEqualTo(KbDocument.STATUS_FAILED);
        assertThat(failed.error).contains("embedding 服务不可用");
        assertThat(searchIndex.byDocument).isEmpty();
        assertThat(searchIndex.deleteCalls).contains(doc.id);
        assertThat(failed.chunkCount).isZero();
    }

    @Test
    void 读取对象失败_落_FAILED() {
        KbLibrary lib = newLibrary(KbLibrary.VISIBILITY_PRIVATE);
        byte[] bytes = "深蹲时膝盖不要内扣。".getBytes(StandardCharsets.UTF_8);
        KbDocument doc = newProcessingDoc(lib, "笔记.txt", bytes);
        storage.objects.remove(doc.objectKey);

        processor.process(doc.id);

        KbDocument failed = reload(doc.id);
        assertThat(failed.status).isEqualTo(KbDocument.STATUS_FAILED);
        assertThat(failed.error).contains("读取文件失败");
    }

    @Test
    void 空白文本_落_FAILED_而不是写成_0_块的_READY() {
        KbLibrary lib = newLibrary(KbLibrary.VISIBILITY_PRIVATE);
        KbDocument doc = newProcessingDoc(lib, "空白.txt",
                " \n\n\t\n  ".getBytes(StandardCharsets.UTF_8));

        processor.process(doc.id);

        KbDocument failed = reload(doc.id);
        assertThat(failed.status).isEqualTo(KbDocument.STATUS_FAILED);
        assertThat(failed.error).isNotBlank();
        assertThat(searchIndex.byDocument).isEmpty();
    }

    @Test
    void 索引写入失败_落_FAILED_并清理残留() {
        KbLibrary lib = newLibrary(KbLibrary.VISIBILITY_PRIVATE);
        KbDocument doc = newProcessingDoc(lib, "笔记.txt",
                "深蹲时膝盖不要内扣。".getBytes(StandardCharsets.UTF_8));
        searchIndex.replaceFailure = new SearchException("ES bulk 失败（测试注入）");

        processor.process(doc.id);

        KbDocument failed = reload(doc.id);
        assertThat(failed.status).isEqualTo(KbDocument.STATUS_FAILED);
        assertThat(failed.error).contains("ES bulk 失败");
        assertThat(searchIndex.deleteCalls).contains(doc.id);
        searchIndex.replaceFailure = null;
        // 重试（模拟人工重新投递）：把状态拨回 PROCESSING 再跑一遍即可成功
        failed.status = KbDocument.STATUS_PROCESSING;
        documents.save(failed);
        processor.process(doc.id);
        assertThat(reload(doc.id).status).isEqualTo(KbDocument.STATUS_READY);
        assertThat(searchIndex.byDocument.get(doc.id)).isNotEmpty();
    }

    @Test
    void 失败原因过长时截断到_500_字() {
        KbLibrary lib = newLibrary(KbLibrary.VISIBILITY_PRIVATE);
        KbDocument doc = newProcessingDoc(lib, "笔记.txt",
                "深蹲时膝盖不要内扣。".getBytes(StandardCharsets.UTF_8));
        embeddings.failure = new com.change.rag.EmbeddingException("很长的错误".repeat(200));

        processor.process(doc.id);

        KbDocument failed = reload(doc.id);
        assertThat(failed.status).isEqualTo(KbDocument.STATUS_FAILED);
        assertThat(failed.error).hasSize(500);
        assertThat(failed.error).endsWith("…");
    }

    // ── 状态守卫 ───────────────────────────────────────────────────

    @Test
    void 状态不是_PROCESSING_时跳过_不重复处理() {
        KbLibrary lib = newLibrary(KbLibrary.VISIBILITY_PRIVATE);
        byte[] bytes = "深蹲时膝盖不要内扣。".getBytes(StandardCharsets.UTF_8);

        // 还在 UPLOADING（用户没 complete）：即使被误投递，也不能开始解析
        KbDocument uploading = newProcessingDoc(lib, "a.txt", bytes);
        uploading.status = KbDocument.STATUS_UPLOADING;
        documents.save(uploading);
        processor.process(uploading.id);
        assertThat(reload(uploading.id).status).isEqualTo(KbDocument.STATUS_UPLOADING);

        // 已经 READY：重复投递不该再写一遍索引
        KbDocument ready = newProcessingDoc(lib, "b.txt", bytes);
        ready.status = KbDocument.STATUS_READY;
        ready.chunkCount = 3;
        documents.save(ready);
        processor.process(ready.id);
        assertThat(reload(ready.id).status).isEqualTo(KbDocument.STATUS_READY);
        assertThat(reload(ready.id).chunkCount).isEqualTo(3);

        assertThat(embeddings.inputs).isEmpty();
        assertThat(searchIndex.byDocument).isEmpty();
    }

    @Test
    void 文档不存在时安全跳过() {
        processor.process(987654321L);
        assertThat(embeddings.inputs).isEmpty();
        assertThat(searchIndex.byDocument).isEmpty();
    }

    // ── 辅助 ───────────────────────────────────────────────────────

    private KbLibrary newLibrary(String visibility) {
        KbLibrary lib = new KbLibrary();
        lib.userId = KbLibrary.VISIBILITY_PRIVATE.equals(visibility) ? testUser.id : null;
        lib.name = "测试库";
        lib.visibility = visibility;
        lib.createdAt = LocalDateTime.now();
        return libraries.save(lib);
    }

    private KbDocument newProcessingDoc(KbLibrary lib, String fileName, byte[] bytes) {
        KbDocument d = new KbDocument();
        d.libraryId = lib.id;
        d.userId = testUser.id;
        d.uploadId = "u_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        d.fileName = fileName;
        d.fileSize = bytes.length;
        d.contentType = KbFileTypes.mimeOf(fileName);
        d.objectKey = "kb/" + lib.id + "/2026/" + d.uploadId + "." + KbFileTypes.extensionOf(fileName);
        d.status = KbDocument.STATUS_PROCESSING;
        d.partCount = 1;
        d.chunkCount = 0;
        d.createdAt = LocalDateTime.now();
        d = documents.save(d);
        storage.objects.put(d.objectKey, bytes);
        return d;
    }

    private KbDocument reload(long id) {
        return documents.findById(id).orElseThrow();
    }

    /** 用 POI 现场生成一个带两级标题的 docx（不依赖测试资源文件）。 */
    private static byte[] dxWithHeadings(String h1, String p1, String h2, String p2) throws Exception {
        try (XWPFDocument doc = new XWPFDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XWPFParagraph heading1 = doc.createParagraph();
            heading1.setStyle("Heading1");
            heading1.createRun().setText(h1);
            XWPFParagraph para1 = doc.createParagraph();
            para1.createRun().setText(p1);
            XWPFParagraph heading2 = doc.createParagraph();
            heading2.setStyle("Heading2");
            heading2.createRun().setText(h2);
            XWPFParagraph para2 = doc.createParagraph();
            para2.createRun().setText(p2);
            doc.write(out);
            return out.toByteArray();
        }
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
