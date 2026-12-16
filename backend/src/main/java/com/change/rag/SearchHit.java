package com.change.rag;

/**
 * 一条检索命中。
 *
 * @param chunkId    ES 文档 id（{@code documentId:chunkIndex}）
 * @param documentId 所属文档 id；上层用它回查文件名
 * @param libraryId  所属知识库 id
 * @param chunkIndex 文档内块序号
 * @param heading    标题，可空
 * @param content    块正文
 * @param score      <b>RRF 分数</b>（不是 BM25 原始分，也不是余弦相似度）：
 *                   <ul>
 *                     <li>原生 RRF 路径：直接取 ES 返回的 {@code _score}（ES 按
 *                         {@code Σ 1/(60 + rank)} 算好的融合分）；</li>
 *                     <li>应用侧回退路径：Java 里用同一个公式 {@code 1/(60+rank)} 对两路排名
 *                         求和（rank 从 1 开始）；</li>
 *                     <li>纯 BM25 降级路径：单路分数 {@code 1/(60+bm25Rank)}，与「只有一个
 *                         子检索器的 RRF」一致，保证 score 的量纲在任何路径下都可比。</li>
 *                   </ul>
 * @param bm25Rank   BM25 一路的 1 基排名；该条不在 BM25 结果里、或原生 RRF 且
 *                   {@code debugRanks=false} 时为 null
 * @param knnRank    kNN 一路的 1 基排名；该条不在 kNN 结果里、纯 BM25 降级、或原生 RRF
 *                   且 {@code debugRanks=false} 时为 null
 */
public record SearchHit(String chunkId, long documentId, long libraryId, int chunkIndex,
                        String heading, String content, double score,
                        Integer bm25Rank, Integer knnRank) {
}
