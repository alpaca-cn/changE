package com.change.kb;

import com.change.domain.KbDocument;
import com.change.rag.HybridSearchService;
import com.change.rag.SearchHit;
import com.change.rag.SearchResult;
import com.change.repo.KbDocumentRepo;
import com.change.security.CurrentUser;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识库检索的 HTTP 侧编排：**权限过滤 + 调混合检索 + 把 documentId 补成文件名**。
 *
 * <h2>用户过滤放在哪</h2>
 *
 * 过滤条件（`userId = 我 OR visibility = PUBLIC`）由 ES 查询自己完成（见
 * {@code EsSearchIndex}），**不是**在拿到结果后再筛。后者有两个问题：
 * <ul>
 *   <li>topK 会先被别人的文档占满，再筛掉就只剩几条——召回数量不可控；</li>
 *   <li>把别人的 chunk 正文读进应用内存再丢弃，等于在进程里过了一遍别人的数据。</li>
 * </ul>
 *
 * <p>所以这里只传「我是谁」。**管理员也传自己的 id**：个人库「仅本人可检索」，
 * 管理员没有越过这条线的特权（见 {@link KbLibraryService} 的隐私决定）。
 * 【个人库隐私】这条同时防住了「管理员账号被盗/误操作导致全员体检报告泄露」。
 *
 * <h2>为什么检索结果要回查一次数据库</h2>
 *
 * ES 里只存 chunk 与 id，不存文件名——文件名是可变的展示信息，存两份就会不同步。
 * 用一次 `findAllById` 批量补上；查不到对应文档的 hit 直接丢弃（ES 里可能残留
 * 已删文档的 chunk，或刚被删还没来得及清的）。
 */
@Service
public class KbSearchService {

    private final KbLibraryService libraries;
    private final KbDocumentRepo documents;
    private final HybridSearchService hybridSearch;

    public KbSearchService(KbLibraryService libraries, KbDocumentRepo documents,
                           HybridSearchService hybridSearch) {
        this.libraries = libraries;
        this.documents = documents;
        this.hybridSearch = hybridSearch;
    }

    /** 命中片段。`heading` 可空（PDF/纯文本没有标题层级）。 */
    public record HitView(long documentId, String fileName, int chunkIndex, String heading,
                          String content, double rrfScore, Integer bm25Rank, Integer knnRank) {}

    /** 检索结果。`degraded=true` 表示 embedding 不可用、只跑了 BM25 一路。 */
    public record SearchView(String query, long took, List<HitView> hits, boolean degraded) {}

    /**
     * 混合检索。
     *
     * @param q         查询词（必填，最长 500 字）
     * @param libraryId 可选：限定某个库；不传 = 当前用户可见的全部库
     * @param topK      默认 5，范围 1~20
     */
    public SearchView search(String q, Long libraryId, Integer topK) {
        long userId = CurrentUser.requireId();
        if (q == null || q.isBlank()) {
            throw new IllegalArgumentException("搜索词不能为空");
        }
        String query = q.trim();
        if (query.length() > 500) {
            query = query.substring(0, 500);
        }
        int k = topK == null ? 5 : topK;
        if (k < 1 || k > 20) {
            throw new IllegalArgumentException("topK 必须在 1 到 20 之间");
        }
        if (libraryId != null) {
            // 指定了库就先确认「这个库我看得到」：别人的私有库 → 404（当作不存在）
            libraries.requireReadable(libraryId);
        }

        // filterUserId 永远是当前用户：个人库仅本人可检索，管理员不例外。
        SearchResult result = hybridSearch.search(query, userId, libraryId, k, true);

        List<Long> docIds = result.hits().stream().map(SearchHit::documentId).distinct().toList();
        Map<Long, String> fileNames = new LinkedHashMap<>();
        if (!docIds.isEmpty()) {
            for (KbDocument d : documents.findAllById(docIds)) {
                fileNames.put(d.id, d.fileName);
            }
        }

        List<HitView> hits = new ArrayList<>(result.hits().size());
        for (SearchHit h : result.hits()) {
            String fileName = fileNames.get(h.documentId());
            if (fileName == null) {
                // 文档已被删、ES 残留：不展示，也不让 user 看到「(已删除)」这种谜语
                continue;
            }
            hits.add(new HitView(h.documentId(), fileName, h.chunkIndex(), h.heading(),
                    h.content(), h.score(), h.bm25Rank(), h.knnRank()));
        }
        return new SearchView(query, result.tookMs(), hits, result.degraded());
    }
}
