package com.change.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.LocalDateTime;

/**
 * 一篇上传到知识库的文档。
 *
 * <h2>上传的三步与这张表的关系</h2>
 *
 * <ol>
 *   <li>{@code init}：**先**插一行 {@code UPLOADING}，生成 {@code uploadId} 与对象路径，
 *       返回每个分片的预签名 PUT URL。浏览器随后直传 MinIO（不经过后端）。</li>
 *   <li>{@code complete}：按 {@code uploadId} 找回这一行，服务端 compose 合并分片，
 *       状态推到 {@code PROCESSING}，异步触发解析 + 向量化。</li>
 *   <li>处理流水线：{@code PROCESSING → READY}（写了 chunk）或 {@code FAILED}（写 error）。</li>
 * </ol>
 *
 * <p><b>为什么 uploadId 放在文档行上、而不是另建上传会话表</b>：一次上传只对应一篇文档，
 * 上传会话的元数据（分片数）本来就是它的属性；分开存会多一个「上传完了但文档还没建」
 * 的中间态。代价是文档列表从上传播那一刻起就能看到一条 UPLOADING 记录——这反而是
 * 我们想要的：用户能看到「正在上传/处理中」而不是一片空白。
 *
 * <h2>user_id 是上传者，不是可见性</h2>
 *
 * 公共库的文档由管理员上传，{@code userId} 记管理员；能不能被别人检索取决于所属
 * {@link KbLibrary#visibility}（ES 里的过滤条件也是它）。所以不要用
 * {@code document.userId} 判「别人能不能看」。
 */
@Entity
@Table(name = "kb_document")
public class KbDocument {

    public static final String STATUS_UPLOADING = "UPLOADING";
    public static final String STATUS_PROCESSING = "PROCESSING";
    public static final String STATUS_READY = "READY";
    public static final String STATUS_FAILED = "FAILED";

    /**
     * 状态白名单。**必须与 V15 的 CHECK (status IN (...)) 逐项一致（含顺序）**，
     * 由 SchemaTest 的枚举防漂移测试机械比对。
     */
    public static final java.util.List<String> STATUSES =
            java.util.List.of(STATUS_UPLOADING, STATUS_PROCESSING, STATUS_READY, STATUS_FAILED);

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    public Long id;

    @Column(name = "library_id", nullable = false)
    public Long libraryId;

    /** 上传者。公共库文档记管理员 id；可见性看 library.visibility。 */
    @Column(name = "user_id", nullable = false)
    public Long userId;

    /** 上传会话标识（`u_` + 24 位十六进制）。唯一索引钉在它上面。 */
    @Column(name = "upload_id", nullable = false, length = 64)
    public String uploadId;

    @Column(name = "file_name", nullable = false, length = 255)
    public String fileName;

    @Column(name = "file_size", nullable = false)
    public long fileSize;

    /** 按扩展名归一化后的 MIME，不用客户端随便传的值。 */
    @Column(name = "content_type", length = 100)
    public String contentType;

    /** MinIO 里的最终对象路径。分片在 `{objectKey}.part.{n}`，合并后删除。 */
    @Column(name = "object_key", nullable = false, length = 500)
    public String objectKey;

    /** UPLOADING / PROCESSING / READY / FAILED。 */
    @Column(nullable = false, length = 20)
    public String status = STATUS_UPLOADING;

    /** 分片数（上传概念）。complete 时按它逐个 compose。 */
    @Column(name = "part_count", nullable = false)
    public int partCount;

    /** 文本块数（检索概念）。READY 后才有值。 */
    @Column(name = "chunk_count", nullable = false)
    public int chunkCount;

    /** FAILED 时的中文原因，最多 500 字。 */
    @Column(length = 500)
    public String error;

    @JdbcTypeCode(SqlTypes.LOCAL_DATE_TIME)
    @Column(name = "created_at", nullable = false)
    public LocalDateTime createdAt;

    /** 这条文档是否还在处理中（前端轮询要据此决定是否继续等）。 */
    public boolean isInFlight() {
        return STATUS_UPLOADING.equals(status) || STATUS_PROCESSING.equals(status);
    }
}
