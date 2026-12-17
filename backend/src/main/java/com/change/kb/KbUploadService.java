package com.change.kb;

import com.change.domain.KbDocument;
import com.change.domain.KbLibrary;
import com.change.kb.storage.ObjectStorage;
import com.change.kb.storage.StorageException;
import com.change.repo.KbDocumentRepo;
import com.change.security.CurrentUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/**
 * 分片上传的「初始化」与「合并」两步。中间那步（浏览器 PUT 每个分片到预签名 URL）
 * **不经过后端**——这正是设计目标：5 MB 的文件走的是浏览器 → MinIO 的直连，后端
 * 只签名、只合并，不转发字节。
 *
 * <h2>三步流程</h2>
 *
 * <ol>
 *   <li>{@link #init}：校验权限与类型 → 生成 uploadId 与对象路径 → 为每个分片签一个
 *       PUT URL（默认 15 分钟有效）→ 先插一行 {@code UPLOADING} 的文档 → 返回 URL 列表。</li>
 *   <li>浏览器并发 PUT 各分片到 {@code {objectKey}.part.{n}}。</li>
 *   <li>{@link #complete}：按 uploadId 找回文档 → 调 MinIO {@code composeObject}
 *       在服务端合并（**不是下载再上传**）→ 清掉分片 → 状态推到 PROCESSING →
 *       异步触发解析 + 向量化 → 返回 202。</li>
 * </ol>
 *
 * <h2>为什么要先插 UPLOADING 行</h2>
 *
 * 合并需要知道「这次上传属于哪个库、哪个对象路径、几个分片」。把这些塞进 uploadId
 * 编码成自描述令牌也可以，但那样改一个字段就破坏兼容，且服务端没有可查的审计记录。
 * 一行 UPLOADING 文档同时解决了元数据、归属校验与可见的「上传中」状态。
 *
 * <h2>边界与失败处理</h2>
 *
 * <ul>
 *   <li>文件大小 1 字节 ~ 20 MB（可配）；分片大小 256 KB ~ 5 MB；最多 100 片。</li>
 *   <li>分片合并失败（少传了某片 / MinIO 不可达）：文档标 FAILED 并写 error，
 *       接口仍回 202 + status=FAILED——客户端轮询列表看得到原因，不用猜。</li>
 *   <li>重复 complete：状态已不是 UPLOADING 时原样返回当前状态（幂等），不会重复合并。</li>
 *   <li>分片清理失败只记日志：合并已经成功，不能因为垃圾回收失败把文档打回失败。</li>
 * </ul>
 */
@Service
public class KbUploadService {

    private static final Logger log = LoggerFactory.getLogger(KbUploadService.class);

    private static final SecureRandom RANDOM = new SecureRandom();

    private final KbLibraryService libraries;
    private final KbDocumentRepo documents;
    private final ObjectStorage storage;
    private final DocumentProcessingTrigger trigger;
    private final DocumentProcessor processor;

    private final long maxFileBytes;
    private final long minChunkBytes;
    private final long maxChunkBytes;
    private final long defaultChunkBytes;
    private final int maxParts;
    private final Duration presignExpiry;

    public KbUploadService(
            KbLibraryService libraries,
            KbDocumentRepo documents,
            ObjectStorage storage,
            DocumentProcessingTrigger trigger,
            DocumentProcessor processor,
            @Value("${change.kb.max-file-size-mb:20}") int maxFileSizeMb,
            @Value("${change.kb.chunk-size-min:262144}") long minChunkBytes,
            @Value("${change.kb.chunk-size-max:5242880}") long maxChunkBytes,
            @Value("${change.kb.default-chunk-size:1048576}") long defaultChunkBytes,
            @Value("${change.kb.max-parts:100}") int maxParts,
            @Value("${change.kb.presign-expiry-minutes:15}") int presignExpiryMinutes) {
        this.libraries = libraries;
        this.documents = documents;
        this.storage = storage;
        this.trigger = trigger;
        this.processor = processor;
        this.maxFileBytes = maxFileSizeMb * 1024L * 1024L;
        this.minChunkBytes = minChunkBytes;
        this.maxChunkBytes = maxChunkBytes;
        this.defaultChunkBytes = defaultChunkBytes;
        this.maxParts = maxParts;
        this.presignExpiry = Duration.ofMinutes(presignExpiryMinutes);
    }

    /** init 入参。`chunkSize` 省略时用默认 1 MB。 */
    public record InitRequest(Long libraryId, String fileName, Long fileSize, String contentType, Long chunkSize) {}

    /** init 响应。`chunkUploadUrls[i]` 对应第 i+1 片。 */
    public record UploadInit(String uploadId, String objectKey, int chunks, List<String> chunkUploadUrls) {}

    /** complete 响应。`status` 是本次操作后的真实状态（PROCESSING 或 FAILED）。 */
    public record CompleteResult(long documentId, String status) {}

    /**
     * 第 {@code index} 片（从 1 开始）的对象路径。
     *
     * <p>分片与最终对象放在同一个前缀下（{@code {objectKey}.part.{n}}），清理时一次
     * {@code removePrefix("{objectKey}.part.")} 就能全删，不需要在库里记分片路径列表。
     */
    public static String partKey(String objectKey, int index) {
        return objectKey + ".part." + index;
    }

    /** 第一步：校验 + 建记录 + 签分片 URL。 */
    public UploadInit init(InitRequest req) {
        long userId = CurrentUser.requireId();
        if (req == null) {
            throw new IllegalArgumentException("请求体不能为空");
        }
        if (req.libraryId() == null) {
            throw new IllegalArgumentException("缺少 libraryId");
        }
        // 同时完成「库存在」「写得动」两项校验：非管理员往公共库传 → 403；别人的私有库 → 404
        KbLibrary library = libraries.requireWritable(req.libraryId());

        String fileName = KbFileTypes.sanitizeFileName(req.fileName());
        if (!KbFileTypes.isAllowed(fileName)) {
            throw new IllegalArgumentException("不支持的文件类型，目前支持：" + KbFileTypes.allowedList());
        }
        long fileSize = req.fileSize() == null ? 0L : req.fileSize();
        if (fileSize <= 0) {
            throw new IllegalArgumentException("文件大小必须大于 0");
        }
        if (fileSize > maxFileBytes) {
            throw new IllegalArgumentException("文件过大：单个文件不能超过 "
                    + (maxFileBytes / 1024 / 1024) + " MB");
        }
        long chunkSize = req.chunkSize() == null || req.chunkSize() <= 0
                ? defaultChunkBytes
                : req.chunkSize();
        if (chunkSize < minChunkBytes || chunkSize > maxChunkBytes) {
            // 下限是 MinIO composeObject 的硬约束（除最后一片外每片 ≥5 MiB），不是可调审美。
            throw new IllegalArgumentException("分片大小必须在 "
                    + mb(minChunkBytes) + " MB 到 " + mb(maxChunkBytes) + " MB 之间"
                    + "（小于 5 MiB 的分片无法被 MinIO 合并）");
        }
        long partsLong = (fileSize + chunkSize - 1) / chunkSize;
        if (partsLong > maxParts) {
            throw new IllegalArgumentException("分片过多（" + partsLong + " 片），上限 " + maxParts
                    + " 片；请调大 chunkSize 或换小一点的文件");
        }
        int parts = (int) partsLong;

        // 签 URL 之前先确保桶存在：预签名不创建桶，桶不在时浏览器的分片 PUT 会 404
        // NoSuchBucket（真机验证时踩到的第一个坑——compose 才首次建桶已经太晚）。
        // 成功后会缓存，后续 init 不再打网络；MinIO 不可达则在此抛 StorageException → 503。
        storage.ensureBucket();

        String uploadId = "u_" + randomHex(12);
        // 路径里只用 uploadId 与扩展名，**不含用户文件名**：文件名可能带空格/中文/../，
        // 进对象路径既难清理又有注入面。原始文件名存在库里，只用于展示。
        String ext = KbFileTypes.extensionOf(fileName);
        String objectKey = "kb/" + library.id + "/" + LocalDate.now().getYear() + "/" + uploadId + "." + ext;

        // 先签 URL 再写库：签名失败（MinIO 配置错/不可达）时 503 且不留下一条永远
        // UPLOADING 的孤儿记录。签名本身不要求对象已存在。
        List<String> urls = new ArrayList<>(parts);
        for (int i = 1; i <= parts; i++) {
            urls.add(storage.presignedPutUrl(partKey(objectKey, i), presignExpiry));
        }

        KbDocument doc = new KbDocument();
        doc.libraryId = library.id;
        doc.userId = userId;
        doc.uploadId = uploadId;
        doc.fileName = fileName;
        doc.fileSize = fileSize;
        doc.contentType = KbFileTypes.mimeOf(fileName);
        doc.objectKey = objectKey;
        doc.status = KbDocument.STATUS_UPLOADING;
        doc.partCount = parts;
        doc.chunkCount = 0;
        doc.createdAt = LocalDateTime.now();
        documents.save(doc);

        return new UploadInit(uploadId, objectKey, parts, List.copyOf(urls));
    }

    /** 第三步：合并分片 → 触发异步处理。 */
    public CompleteResult complete(String uploadId) {
        long userId = CurrentUser.requireId();
        if (uploadId == null || uploadId.isBlank()) {
            throw new IllegalArgumentException("缺少 uploadId");
        }
        KbDocument doc = documents.findByUploadId(uploadId.trim())
                .orElseThrow(() -> new KbNotFoundException("上传会话不存在或已过期"));
        // 上传会话只属于发起人。admin 也不能替别人 complete（文档归属仍是发起人）。
        if (!Objects.equals(doc.userId, userId)) {
            throw new KbNotFoundException("上传会话不存在或已过期");
        }
        // 幂等：重复 complete 不再合并，原样返回当前状态。
        if (!KbDocument.STATUS_UPLOADING.equals(doc.status)) {
            return new CompleteResult(doc.id, doc.status);
        }

        List<String> partKeys = new ArrayList<>(doc.partCount);
        for (int i = 1; i <= doc.partCount; i++) {
            partKeys.add(partKey(doc.objectKey, i));
        }
        try {
            storage.compose(partKeys, doc.objectKey);
        } catch (StorageException e) {
            log.warn("文档 {} 合并分片失败：{}", doc.id, e.getMessage());
            // 少传了分片 / 分片被清掉 / MinIO 抖动都落在这里。标 FAILED 让用户看得到原因，
            // 而不是永远 UPLOADING。接口照常 202，状态由响应与列表告诉客户端。
            processor.markFailed(doc.id, "合并分片失败：" + e.getMessage());
            return new CompleteResult(doc.id, KbDocument.STATUS_FAILED);
        }

        // 分片只是上传中间产物：合并成功后清掉，省空间也避免下次误用旧分片。
        // 清理失败不影响文档（已合并成功），记日志即可。
        try {
            storage.removePrefix(doc.objectKey + ".part.");
        } catch (RuntimeException e) {
            log.warn("文档 {} 清理分片失败（不影响处理）：{}", doc.id, e.getMessage());
        }

        doc.status = KbDocument.STATUS_PROCESSING;
        doc.chunkCount = 0;
        doc.error = null;
        documents.save(doc);

        try {
            trigger.trigger(doc.id);
        } catch (RuntimeException e) {
            // 线程池队列满 / 线程池已关闭：立刻标失败，别让文档挂在 PROCESSING。
            log.warn("文档 {} 未能投递到处理队列：{}", doc.id, e.getMessage());
            processor.markFailed(doc.id, "处理队列已满或不可用，请重新上传");
            return new CompleteResult(doc.id, KbDocument.STATUS_FAILED);
        }
        return new CompleteResult(doc.id, KbDocument.STATUS_PROCESSING);
    }

    private static String randomHex(int bytes) {
        byte[] buf = new byte[bytes];
        RANDOM.nextBytes(buf);
        return HexFormat.of().formatHex(buf);
    }

    /** 字节 → 整 MB（只用于报错文字；分片边界都是整 MB 配置）。 */
    private static long mb(long bytes) {
        return bytes / 1024 / 1024;
    }
}
