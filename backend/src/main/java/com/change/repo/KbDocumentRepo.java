package com.change.repo;

import com.change.domain.KbDocument;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

/**
 * 知识库文档查询。
 *
 * <p>所有按 id 直接取的地方（complete / delete / 权限核对）都**先拿文档再校验归属**，
 * 不提供 `findByIdAndUserId` 这种「查不到就当不存在」的捷径：越权与不存在要返回
 * 同一种「找不到」，而校验逻辑集中在服务层一处。
 */
public interface KbDocumentRepo extends JpaRepository<KbDocument, Long> {

    /** complete 按上传会话找文档。upload_id 有唯一索引。 */
    Optional<KbDocument> findByUploadId(String uploadId);

    /** 文档列表：按库分页、新的在前。 */
    Page<KbDocument> findByLibraryIdOrderByIdDesc(Long libraryId, Pageable pageable);

    /** 库的文档总数（含 UPLOADING/PROCESSING）。 */
    long countByLibraryId(Long libraryId);

    /** 某个状态的文档数（列表里的 docReady / docFailed）。 */
    long countByLibraryIdAndStatus(Long libraryId, String status);
}
