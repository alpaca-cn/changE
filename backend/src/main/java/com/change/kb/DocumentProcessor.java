package com.change.kb;

import com.change.domain.KbDocument;
import com.change.domain.KbLibrary;
import com.change.kb.parse.DocumentChunker;
import com.change.kb.parse.DocumentExtractor;
import com.change.kb.parse.TextChunk;
import com.change.kb.parse.TextSection;
import com.change.kb.storage.ObjectStorage;
import com.change.rag.EmbeddingClient;
import com.change.rag.IndexChunk;
import com.change.rag.OcrClient;
import com.change.rag.OcrException;
import com.change.rag.SearchIndex;
import com.change.repo.KbDocumentRepo;
import com.change.repo.KbLibraryRepo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 文档处理的同步流水线：**读对象 → 抽文本（或 OCR）→ 分块 → 向量化 → 写 ES → 改状态**。
 *
 * <h2>为什么是同步方法 + 外部触发异步</h2>
 *
 * 这里刻意不写 {@code @Async}：异步是 {@link DocumentProcessingTrigger} 的事。这样
 * 流水线本身可以单独测试（直接调 {@code process}，用假的外部服务），而「后台跑」的
 * 线程池行为不用在测试里等。
 *
 * <h2>失败语义</h2>
 *
 * 任何一步失败都**不往外抛**：把文档标成 {@code FAILED}、把一句中文原因写进
 * {@code error} 字段，然后返回。用户轮询文档列表就能看到「哪一步、为什么失败」。
 * 让异常冒到线程池里只会得到一行没人看的栈，而文档永远停在 PROCESSING。
 *
 * <h2>不包事务</h2>
 *
 * 流水线里全是外部调用（MinIO 读、LLM 向量化、ES 写入），单次可能几秒。SQLite 只有
 * 一条连接（`maximum-pool-size: 1`），在事务里等外部调用会把**整个应用**的读写都堵住。
 * 所以每个写库动作各自自动提交，不在外面套 `@Transactional`。
 *
 * <h2>图片不切块</h2>
 *
 * 需求定的策略：图片 OCR 结果整体一块（内容通常短）。如果 OCR 出了几千字，embedding
 * 模型也有 8192 token 的上限，由 embedding 调用去报错并落 FAILED——不在这里偷偷切。
 */
@Service
public class DocumentProcessor {

    private static final Logger log = LoggerFactory.getLogger(DocumentProcessor.class);

    /** error 列长度 500；留 1 个字符给省略号。 */
    private static final int MAX_ERROR_CHARS = 500;

    private final KbDocumentRepo documents;
    private final KbLibraryRepo libraries;
    private final ObjectStorage storage;
    private final DocumentExtractor extractor;
    private final DocumentChunker chunker;
    private final EmbeddingClient embeddings;
    private final OcrClient ocr;
    private final SearchIndex searchIndex;

    public DocumentProcessor(KbDocumentRepo documents, KbLibraryRepo libraries,
                             ObjectStorage storage, DocumentExtractor extractor,
                             DocumentChunker chunker, EmbeddingClient embeddings,
                             OcrClient ocr, SearchIndex searchIndex) {
        this.documents = documents;
        this.libraries = libraries;
        this.storage = storage;
        this.extractor = extractor;
        this.chunker = chunker;
        this.embeddings = embeddings;
        this.ocr = ocr;
        this.searchIndex = searchIndex;
    }

    /**
     * 处理一篇已上传完成的文档。调用方应保证文档已处于 PROCESSING；状态不对时直接跳过
     * （防止重复投递 / 文档在排队期间被删）。
     */
    public void process(long documentId) {
        KbDocument doc = documents.findById(documentId).orElse(null);
        if (doc == null) {
            log.info("文档 {} 已不存在（排队期间被删），跳过处理", documentId);
            return;
        }
        if (!KbDocument.STATUS_PROCESSING.equals(doc.status)) {
            log.info("文档 {} 当前状态是 {}，跳过重复处理", documentId, doc.status);
            return;
        }
        KbLibrary library = libraries.findById(doc.libraryId).orElse(null);
        if (library == null) {
            markFailed(documentId, "所属知识库已删除");
            return;
        }

        try {
            byte[] bytes = storage.read(doc.objectKey);
            List<TextChunk> chunks = extractChunks(doc, bytes);
            if (chunks.isEmpty()) {
                throw new IllegalStateException("文档里没有可提取的文字");
            }

            List<String> inputs = new ArrayList<>(chunks.size());
            for (TextChunk c : chunks) {
                inputs.add(embeddingInput(c));
            }
            List<float[]> vectors = embeddings.embedAll(inputs);
            if (vectors == null || vectors.size() != chunks.size()) {
                throw new IllegalStateException("向量数量与文本块数量不一致（得到 "
                        + (vectors == null ? 0 : vectors.size()) + " 个向量，" + chunks.size() + " 个文本块）");
            }

            // 处理期间文档可能被用户删了：写 ES 前再确认一次，避免给已删除文档留下
            // 永远检索得到、却查不到文件名的「幽灵」chunk。
            KbDocument fresh = documents.findById(documentId).orElse(null);
            if (fresh == null) {
                log.info("文档 {} 处理期间被删除，丢弃处理结果", documentId);
                return;
            }
            if (!KbDocument.STATUS_PROCESSING.equals(fresh.status)) {
                log.info("文档 {} 处理期间状态变为 {}，丢弃处理结果", documentId, fresh.status);
                return;
            }

            String createdAt = doc.createdAt == null
                    ? LocalDateTime.now().toString()
                    : doc.createdAt.toString();
            List<IndexChunk> indexChunks = new ArrayList<>(chunks.size());
            for (int i = 0; i < chunks.size(); i++) {
                TextChunk c = chunks.get(i);
                indexChunks.add(new IndexChunk(
                        documentId + ":" + c.index(),
                        documentId,
                        doc.libraryId,
                        doc.userId,
                        library.visibility,
                        c.index(),
                        c.heading(),
                        c.content(),
                        vectors.get(i),
                        embeddings.model(),
                        createdAt));
            }
            searchIndex.replaceDocumentChunks(documentId, indexChunks);

            fresh.status = KbDocument.STATUS_READY;
            fresh.chunkCount = chunks.size();
            fresh.error = null;
            documents.save(fresh);
            log.info("文档 {} 处理完成：{} 个文本块", documentId, chunks.size());
        } catch (RuntimeException e) {
            log.warn("文档 {} 处理失败：{}", documentId, e.getMessage());
            markFailed(documentId, e.getMessage() == null
                    ? "处理失败：" + e.getClass().getSimpleName()
                    : e.getMessage());
        }
    }

    /**
     * 抽取文本块。图片走 OCR（整块），其余走 Tika/POI 抽取 + 混合分块。
     */
    private List<TextChunk> extractChunks(KbDocument doc, byte[] bytes) {
        if (KbFileTypes.isImage(doc.fileName)) {
            if (!ocr.configured()) {
                throw new OcrException("未配置 OCR（需要 DASHSCOPE_API_KEY 或 OCR_API_KEY），图片类文档无法解析");
            }
            String mime = doc.contentType == null || doc.contentType.isBlank()
                    ? KbFileTypes.mimeOf(doc.fileName)
                    : doc.contentType;
            String text = ocr.extractText(bytes, mime);
            String clean = text == null ? "" : text.trim();
            if (clean.isEmpty()) {
                throw new IllegalStateException("图片里没有识别到文字");
            }
            // 图片整体一块，不切（需求定的策略）
            return List.of(new TextChunk(0, null, clean));
        }
        List<TextSection> sections = extractor.extract(bytes, doc.fileName, doc.contentType);
        return chunker.chunk(sections);
    }

    /**
     * 送去 embedding 的文本：有标题时把标题拼在前面。
     *
     * <p>为什么：Word 的标题（「蛋白质摄入建议」）承载了这一段讲什么的信息，而正文里
     * 可能只有「每天 1.6 g/kg」。只对正文做向量会丢掉这层上下文；`content` 本身保持
     * 纯净（返回给用户看的片段不重复标题），只有 embedding 输入带标题。
     */
    private static String embeddingInput(TextChunk c) {
        if (c.heading() == null || c.heading().isBlank()) {
            return c.content();
        }
        return c.heading() + "\n" + c.content();
    }

    /**
     * 把文档标成 FAILED 并写原因。**不抛异常**（除非数据库本身写不进去）——调用方
     * 通常在失败处理路径上，再抛只会掩盖原始错误。
     *
     * <p>同时尽力清掉这篇文档可能已经写进 ES 的 chunk（比如 embedding 成功、写 ES
     * 中途失败），避免半成品被检索到。ES 不可用时只记日志。
     */
    public void markFailed(long documentId, String message) {
        KbDocument doc = documents.findById(documentId).orElse(null);
        if (doc == null) {
            return;
        }
        doc.status = KbDocument.STATUS_FAILED;
        doc.error = truncate(message);
        documents.save(doc);
        try {
            searchIndex.deleteDocument(documentId);
        } catch (RuntimeException e) {
            log.warn("文档 {} 标记失败时清理 ES 残留失败：{}", documentId, e.getMessage());
        }
    }

    private static String truncate(String message) {
        String msg = message == null || message.isBlank() ? "处理失败（原因未知）" : message.trim();
        if (msg.length() <= MAX_ERROR_CHARS) {
            return msg;
        }
        return msg.substring(0, MAX_ERROR_CHARS - 1) + "…";
    }
}
