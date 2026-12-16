package com.change.rag;

import java.util.List;

/**
 * 知识块索引端口：写（整篇文档替换/删除）与混合检索。
 *
 * <p>只暴露文档级操作（{@link #replaceDocumentChunks} / {@link #deleteDocument}），不暴露
 * 「按 chunk 增删」：文档重处理时「删旧 + 写新」必须是调用方一次表达出来的意图，拆成两步
 * 容易被中途失败/并发请求打出半旧半新的状态。实现里仍然是一次 delete_by_query + 一次
 * bulk，不是事务（ES 没有跨请求事务），但语义边界清晰。
 *
 * <p>检索的<b>权限过滤必须在实现内部完成</b>（ES 查询里带 filter），不能拿到结果后再筛：
 * 后者会让 topK 先被无权文档占满，还会把别人的正文读进应用内存。
 */
public interface SearchIndex {

    /**
     * 用 {@code chunks} 整体替换某文档的索引：先按 documentId 删旧，再批量写新。
     *
     * <p>{@code chunks} 为空（或 null）表示「这篇文档不再有任何块」：只删旧、不写新。
     *
     * @throws SearchException          ES 不可用/写入失败/部分条目失败
     * @throws IllegalArgumentException 入参与 documentId 不一致、向量缺失或维度不符等调用方错误
     */
    void replaceDocumentChunks(long documentId, List<IndexChunk> chunks);

    /**
     * 删除某文档的全部索引块。幂等：索引还不存在（index_not_found）视为成功——那等于没有
     * 旧数据可删，删一个从未成功索引过的文档不应该报错。
     *
     * @throws SearchException ES 不可用/删除失败
     */
    void deleteDocument(long documentId);

    /**
     * 混合检索：优先 ES 原生 RRF；ES 不支持时自动回退为 BM25 + kNN 两次查询并在应用侧
     * 做 RRF 融合（对调用方透明）。{@code queryEmbedding == null} 时只跑 BM25 并标 degraded。
     *
     * @throws SearchException          ES 不可用/查询失败/响应不可解析
     * @throws IllegalArgumentException query 为空、请求为 null
     */
    SearchResult hybridSearch(SearchRequest request);
}
