package com.change.rag;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 混合检索的应用侧入口：**先把查询词向量化，再交给 {@link SearchIndex} 检索**。
 *
 * <h2>为什么「生成查询向量」放在索引之外</h2>
 *
 * {@link SearchIndex} 的实现（{@code EsSearchIndex}）只负责 ES 协议，不该知道 DashScope 的
 * 地址/key；把 embedding 放在这一层，换 embedding 供应商不影响索引，测试里也能用假
 * {@link EmbeddingClient} 直接驱动检索编排。
 *
 * <h2>降级语义</h2>
 *
 * 查询向量只是「锦上添花」：DashScope 没配 key、挂了、超时，都不该让整个知识库搜不了。
 * 所以这里捕获 {@link EmbeddingException}，把 {@code queryEmbedding} 置 null 继续检索，
 * 返回的 {@link SearchResult#degraded()} 为 true（纯 BM25 一路）。注意<b>只捕获
 * EmbeddingException</b>：其他 RuntimeException（比如代码 bug）照常往上报，否则真 bug
 * 会被伪装成「降级成功」。
 *
 * <p>空白 query 直接抛 {@link IllegalArgumentException}（400 级调用方错误），且不触碰任何
 * 外部服务——别为一个空查询去调一次 embedding 或 ES。
 */
@Component
public class HybridSearchService {

    private static final Logger log = LoggerFactory.getLogger(HybridSearchService.class);

    private final EmbeddingClient embeddings;
    private final SearchIndex index;

    public HybridSearchService(EmbeddingClient embeddings, SearchIndex index) {
        this.embeddings = embeddings;
        this.index = index;
    }

    /**
     * 执行一次混合检索。
     *
     * @param query      查询词；null/空白抛 {@link IllegalArgumentException}，否则 trim 后使用
     * @param userId     当前用户 id；null 表示不按用户过滤（管理员）
     * @param libraryId  可选：限定知识库；null 表示全部可见库
     * @param topK       期望条数（原样交给索引；索引侧做 1..50 的归一）
     * @param debugRanks 是否补查分路排名（见 {@link SearchRequest#debugRanks()}）
     * @return 命中列表 + 耗时 + 是否降级；embedding 失败时降级为纯 BM25，不抛 EmbeddingException
     * @throws SearchException 索引/ES 侧失败
     */
    public SearchResult search(String query, Long userId, Long libraryId, int topK, boolean debugRanks) {
        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException("检索词不能为空");
        }
        String q = query.trim();

        float[] queryEmbedding;
        boolean degraded = false;
        try {
            queryEmbedding = embeddings.embed(q);
            if (queryEmbedding == null || queryEmbedding.length == 0) {
                // 实现方返回 null/空数组属于异常情况；与其把空向量送进 ES（400），不如按降级处理
                queryEmbedding = null;
                degraded = true;
            }
        } catch (EmbeddingException e) {
            queryEmbedding = null;
            degraded = true;
            // 只记一句，不打印堆栈：这是可预期的降级（未配 key / 超时），不是崩溃
            log.warn("生成查询向量失败，降级为纯 BM25 检索：{}", e.getMessage());
        }

        SearchResult result = index.hybridSearch(
                new SearchRequest(q, queryEmbedding, userId, libraryId, topK, debugRanks));
        if (degraded && !result.degraded()) {
            // 索引不知道 embedding 曾经失败（它只看到 null 向量会自己标 true，但假实现可能不标）；
            // 这里统一兜底，保证「embedding 失败 => degraded=true」这个契约不依赖索引实现
            return new SearchResult(result.hits(), result.tookMs(), true);
        }
        return result;
    }
}
