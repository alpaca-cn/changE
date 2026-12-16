package com.change.rag;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link HybridSearchService} 的编排契约：**先 embed，再检索；embedding 失败降级为纯 BM25**。
 *
 * <p>不碰 HTTP：这里测的是两个外部依赖之间的「约定」——query 是否 trim、向量有没有传下去、
 * 失败时传 null 还是抛出去。ES 协议本身由 {@code EsSearchIndexTest} 对着桩测。
 */
class HybridSearchServiceTest {

    private static final float[] QUERY_VECTOR = new float[]{1f, 0.5f};

    /** 记录调用；可注入失败；可返回 null/空向量（模拟实现方异常）。 */
    private static final class FakeEmbeddings implements EmbeddingClient {
        final List<String> calls = new ArrayList<>();
        RuntimeException failure;
        float[] vector = QUERY_VECTOR;

        @Override
        public float[] embed(String text) {
            calls.add(text);
            if (failure != null) {
                throw failure;
            }
            return vector;
        }

        @Override
        public List<float[]> embedAll(List<String> texts) {
            throw new UnsupportedOperationException("检索只应调用 embed(String)");
        }

        @Override
        public String model() {
            return "fake-embedding";
        }
    }

    /** 记录 SearchRequest；可注入失败；结果可配。 */
    private static final class FakeIndex implements SearchIndex {
        final List<SearchRequest> requests = new ArrayList<>();
        RuntimeException failure;
        SearchResult result = new SearchResult(List.of(), 11, false);

        @Override
        public void replaceDocumentChunks(long documentId, List<IndexChunk> chunks) {
            throw new UnsupportedOperationException("检索测试不应写索引");
        }

        @Override
        public void deleteDocument(long documentId) {
            throw new UnsupportedOperationException("检索测试不应删索引");
        }

        @Override
        public SearchResult hybridSearch(SearchRequest request) {
            requests.add(request);
            if (failure != null) {
                throw failure;
            }
            return result;
        }
    }

    @Test
    void 先_embed_再把向量与过滤参数原样交给索引() {
        FakeEmbeddings embeddings = new FakeEmbeddings();
        FakeIndex index = new FakeIndex();
        SearchHit hit = new SearchHit("10:0", 10, 3, 0, "标题", "正文", 0.0325, 1, 2);
        index.result = new SearchResult(List.of(hit), 7, false);

        SearchResult result = new HybridSearchService(embeddings, index)
                .search("  深蹲膝盖疼  ", 7L, 3L, 5, true);

        // 查询词 trim 后再 embedding（首尾空格会让向量偏离，也会让 ES match 匹配不到）
        assertThat(embeddings.calls).containsExactly("深蹲膝盖疼");
        assertThat(index.requests).hasSize(1);
        SearchRequest req = index.requests.get(0);
        assertThat(req.query()).isEqualTo("深蹲膝盖疼");
        assertThat(req.queryEmbedding()).isSameAs(QUERY_VECTOR);
        assertThat(req.userId()).isEqualTo(7L);
        assertThat(req.libraryId()).isEqualTo(3L);
        assertThat(req.topK()).isEqualTo(5);
        assertThat(req.debugRanks()).isTrue();
        // 结果原样透传（tookMs / hits / degraded）
        assertThat(result).isSameAs(index.result);
        assertThat(result.hits()).containsExactly(hit);
        assertThat(result.tookMs()).isEqualTo(7);
        assertThat(result.degraded()).isFalse();
    }

    @Test
    void 管理员不按用户过滤时_userId_原样传_null() {
        FakeEmbeddings embeddings = new FakeEmbeddings();
        FakeIndex index = new FakeIndex();

        new HybridSearchService(embeddings, index).search("蛋白", null, null, 20, false);

        SearchRequest req = index.requests.get(0);
        assertThat(req.userId()).isNull();
        assertThat(req.libraryId()).isNull();
        assertThat(req.topK()).isEqualTo(20);
        assertThat(req.debugRanks()).isFalse();
    }

    @Test
    void embedding_失败时降级为纯_BM25_且_degraded_为_true() {
        FakeEmbeddings embeddings = new FakeEmbeddings();
        embeddings.failure = new EmbeddingException("embedding 服务不可用（测试注入）");
        FakeIndex index = new FakeIndex();
        // 假索引不一定会自己标 degraded；服务层必须兜底标 true
        index.result = new SearchResult(
                List.of(new SearchHit("10:0", 10, 3, 0, null, "深蹲", 1.0 / 61, 1, null)), 9, false);

        SearchResult result = new HybridSearchService(embeddings, index)
                .search("深蹲", 7L, null, 5, true);

        assertThat(embeddings.calls).containsExactly("深蹲");
        assertThat(index.requests).hasSize(1);
        SearchRequest req = index.requests.get(0);
        // 降级的关键：向量传 null，索引才知道只跑 BM25
        assertThat(req.queryEmbedding()).isNull();
        assertThat(req.query()).isEqualTo("深蹲");
        assertThat(req.userId()).isEqualTo(7L);
        assertThat(req.libraryId()).isNull();
        assertThat(req.topK()).isEqualTo(5);
        assertThat(req.debugRanks()).isTrue();
        assertThat(result.degraded()).isTrue();
        assertThat(result.hits()).hasSize(1);
        assertThat(result.tookMs()).isEqualTo(9);
    }

    @Test
    void 索引自己标了_degraded_时即使_embedding_成功也保留() {
        // 比如索引侧发现向量不可用（维度不符降级等），服务层不能把它覆盖成 false
        FakeEmbeddings embeddings = new FakeEmbeddings();
        FakeIndex index = new FakeIndex();
        index.result = new SearchResult(List.of(), 3, true);

        SearchResult result = new HybridSearchService(embeddings, index)
                .search("深蹲", null, null, 5, false);

        assertThat(result.degraded()).isTrue();
    }

    @Test
    void embedding_返回_null_或空数组也按降级处理() {
        FakeIndex index = new FakeIndex();

        FakeEmbeddings returnsNull = new FakeEmbeddings();
        returnsNull.vector = null;
        SearchResult r1 = new HybridSearchService(returnsNull, index).search("深蹲", null, null, 5, false);
        assertThat(index.requests.get(0).queryEmbedding()).isNull();
        assertThat(r1.degraded()).isTrue();

        FakeEmbeddings returnsEmpty = new FakeEmbeddings();
        returnsEmpty.vector = new float[0];
        SearchResult r2 = new HybridSearchService(returnsEmpty, index).search("深蹲", null, null, 5, false);
        assertThat(index.requests.get(1).queryEmbedding()).isNull();
        assertThat(r2.degraded()).isTrue();
    }

    @Test
    void 只吞_EmbeddingException_其他运行时异常照常抛出() {
        // embedding 实现里的真 bug（NPE/配置错）不能被伪装成「降级成功」
        FakeEmbeddings embeddings = new FakeEmbeddings();
        embeddings.failure = new IllegalStateException("实现 bug");
        FakeIndex index = new FakeIndex();

        assertThatThrownBy(() -> new HybridSearchService(embeddings, index)
                .search("深蹲", null, null, 5, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("实现 bug");
        assertThat(index.requests).isEmpty();
    }

    @Test
    void 索引抛_SearchException_照常往上报() {
        FakeEmbeddings embeddings = new FakeEmbeddings();
        FakeIndex index = new FakeIndex();
        index.failure = new SearchException("ES 不可达（测试注入）", 503);

        assertThatThrownBy(() -> new HybridSearchService(embeddings, index)
                .search("深蹲", null, null, 5, false))
                .isInstanceOf(SearchException.class)
                .hasMessageContaining("ES 不可达");
    }

    @Test
    void 空白_query_抛_IllegalArgumentException_且不触碰任何外部依赖() {
        FakeEmbeddings embeddings = new FakeEmbeddings();
        FakeIndex index = new FakeIndex();
        HybridSearchService service = new HybridSearchService(embeddings, index);

        for (String blank : new String[]{null, "", "   ", "\t\n"}) {
            assertThatThrownBy(() -> service.search(blank, 1L, 2L, 5, false))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("检索词");
        }
        // 空查询不值得调 embedding / ES
        assertThat(embeddings.calls).isEmpty();
        assertThat(index.requests).isEmpty();
    }
}
