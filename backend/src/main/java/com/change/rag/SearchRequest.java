package com.change.rag;

/**
 * 一次混合检索的入参。
 *
 * @param query          查询词（已由调用方保证非空白；{@code EsSearchIndex} 仍会 trim/校验）
 * @param queryEmbedding 查询向量。<b>可以为 null</b>：表示「向量那一路不可用」，索引只跑
 *                       BM25 并在 {@link SearchResult#degraded()} 里标 true。HybridSearchService
 *                       在 embedding 失败时就是这样传的
 * @param userId         当前用户 id；<b>为 null 表示不按用户过滤</b>（管理员看全部）。
 *                       非 null 时 ES 侧过滤条件是 {@code userId == 我 OR visibility == PUBLIC}
 * @param libraryId      可选：限定某个知识库；null 表示不限定
 * @param topK           期望返回条数；{@code EsSearchIndex} 会把 &lt;=0 归一到 5、&gt;50 截到 50
 *                       （50 是 RRF 的 rank_window_size，ES 要求 size &lt;= rank_window_size）
 * @param debugRanks     是否要「分路排名」（bm25Rank / knnRank）。
 *                       原生 RRF 只回融合总分，不回传每条在各路的排名，所以为 true 时索引会
 *                       额外补跑 BM25 与 kNN 两次查询来填排名（多两次往返）；为 false 时原生
 *                       路径不补查，两个排名为 null。回退路径与纯 BM25 路径本来就要跑这两路
 *                       / 一路，排名顺手可得，始终填充
 */
public record SearchRequest(String query, float[] queryEmbedding, Long userId, Long libraryId,
                            int topK, boolean debugRanks) {
}
