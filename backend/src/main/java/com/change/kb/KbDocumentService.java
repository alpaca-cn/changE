package com.change.kb;

import com.change.domain.KbDocument;
import com.change.kb.storage.ObjectStorage;
import com.change.rag.SearchIndex;
import com.change.repo.KbDocumentRepo;
import com.change.security.CurrentUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

/**
 * 文档列表与删除。
 *
 * <h2>删除为什么要按 ES → 对象存储 → 数据库 的顺序</h2>
 *
 * <ul>
 *   <li><b>先删 ES</b>：如果先删库再删 ES 而 ES 挂了，检索仍会把已删文档的 chunk 召回来，
 *       而库里已经查不到文件名——用户会看到一条「幽灵结果」。ES 删失败就返回 503，
 *       数据库记录保持不动，用户可以重试。</li>
 *   <li><b>再删对象存储</b>：S3/MinIO 里留一个孤儿对象只是浪费磁盘，不影响正确性，
 *       所以失败只记日志、不阻塞删库。</li>
 *   <li><b>最后删数据库行</b>：这一行是「文档存在」的唯一真相。</li>
 * </ul>
 *
 * <p>分片（{@code {objectKey}.part.*}）也一起清理：上传到一半就被删掉的文档不会留下
 * 一堆永远没人认领的分片。
 */
@Service
public class KbDocumentService {

    private static final Logger log = LoggerFactory.getLogger(KbDocumentService.class);

    private static final int MAX_PAGE_SIZE = 100;

    private final KbLibraryService libraries;
    private final KbDocumentRepo documents;
    private final ObjectStorage storage;
    private final SearchIndex searchIndex;

    /**
     * 上传会话多久没完成就算超时。默认 20 分钟 = 预签名有效期 15 分钟 + 5 分钟宽限
     * （浏览器在 URL 过期前已经开始传的分片仍可能传完）。
     */
    private final int uploadTimeoutMinutes;

    public KbDocumentService(KbLibraryService libraries, KbDocumentRepo documents,
                             ObjectStorage storage, SearchIndex searchIndex,
                             @Value("${change.kb.upload-timeout-minutes:20}") int uploadTimeoutMinutes) {
        this.libraries = libraries;
        this.documents = documents;
        this.storage = storage;
        this.searchIndex = searchIndex;
        this.uploadTimeoutMinutes = uploadTimeoutMinutes;
    }

    /** 列表里的一行。`error` 只在 FAILED 时有值。 */
    public record DocumentView(long id, String fileName, long fileSize, String contentType,
                               String status, int chunkCount, String error,
                               LocalDateTime createdAt) {}

    public record DocumentPage(List<DocumentView> items, long total, int page, int size) {}

    /**
     * 某个库的文档列表（按 id 倒序，新的在前）。
     *
     * <p>先 {@code requireReadable}：能列文档的前提是能读这个库。私有库被非所有者
     * 访问时返回「知识库不存在」，不泄漏库里有没有文档。
     */
    public DocumentPage list(long libraryId, int page, int size) {
        libraries.requireReadable(libraryId);
        int p = Math.max(1, page);
        int s = size <= 0 ? 20 : Math.min(size, MAX_PAGE_SIZE);
        Page<KbDocument> result = documents.findByLibraryIdOrderByIdDesc(
                libraryId, PageRequest.of(p - 1, s));

        // 惰性超时：浏览器分片 PUT 失败/用户关掉标签页时，文档会永远停在 UPLOADING，
        // 而前端只要看到 UPLOADING 就会一直轮询（每 1.8s 一次，直到用户手动删）。
        // 预签名 15 分钟过期，超过 20 分钟的 UPLOADING 不可能再完成——在读列表时顺手
        // 标成 FAILED。为什么不另起定时任务：只为一种很少发生的清理多一个调度线程与
        // 一份生命周期管理不划算；列表读取本来就会碰到这些行。
        LocalDateTime cutoff = LocalDateTime.now().minusMinutes(uploadTimeoutMinutes);
        List<DocumentView> items = result.getContent().stream()
                .map(d -> {
                    if (KbDocument.STATUS_UPLOADING.equals(d.status)
                            && d.createdAt != null && d.createdAt.isBefore(cutoff)) {
                        d.status = KbDocument.STATUS_FAILED;
                        d.error = "上传超时（分片上传地址已过期），请重新上传";
                        documents.save(d);
                    }
                    return new DocumentView(d.id, d.fileName, d.fileSize, d.contentType,
                            d.status, d.chunkCount, d.error, d.createdAt);
                })
                .toList();
        return new DocumentPage(items, result.getTotalElements(), p, s);
    }

    /**
     * 删除一篇文档。只有上传者能删；公共库里由管理员上传的文档，其他管理员也能删
     * （公共库是管理员共同维护的）。**私有库的文档管理员不能删**——别人的个人数据
     * 不因为对方是管理员就归他管。
     *
     * <p>没有权限时抛 {@link KbNotFoundException}（当作不存在），不返回 403——
     * 否则可以拿它枚举「这个文档 id 存在」。
     */
    public void delete(long documentId) {
        long userId = CurrentUser.requireId();
        KbDocument doc = documents.findById(documentId)
                .orElseThrow(() -> new KbNotFoundException("文档不存在"));
        boolean owner = Objects.equals(doc.userId, userId);
        boolean adminCuratingPublicLibrary = CurrentUser.isAdmin()
                && libraries.isPublicLibrary(doc.libraryId);
        if (!owner && !adminCuratingPublicLibrary) {
            throw new KbNotFoundException("文档不存在");
        }

        // 1) ES：失败直接抛 SearchException（503），库里的记录保留，用户可重试。
        searchIndex.deleteDocument(doc.id);

        // 2) 对象与分片：尽力而为，失败只记日志——孤儿对象不影响正确性。
        try {
            storage.remove(doc.objectKey);
        } catch (RuntimeException e) {
            log.warn("删除文档 {} 的对象 {} 失败（不影响删库）：{}", doc.id, doc.objectKey, e.getMessage());
        }
        try {
            storage.removePrefix(doc.objectKey + ".part.");
        } catch (RuntimeException e) {
            log.warn("清理文档 {} 的分片失败（不影响删库）：{}", doc.id, e.getMessage());
        }

        // 3) 数据库行。
        documents.delete(doc);
    }
}
