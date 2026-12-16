package com.change.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.Assertions.within;

/**
 * {@link EsSearchIndex} 的协议契约测试：真实 JDK HttpClient → 本地 {@link StubServer}。
 *
 * <p>覆盖四块：
 * <ol>
 *   <li><b>建索引</b>：HEAD 404 → PUT mapping（字段/维度/分词器与 docs 7.1 一致）；
 *       已存在不重复 PUT；IK 不可用自动回退 standard 并记住；并发创建（already exists）不报错。</li>
 *   <li><b>写/删</b>：replace 先 _delete_by_query 再 _bulk（NDJSON 两行一条、_id=chunkId、
 *       refresh=true）；_bulk 的 errors=true 必须抛错；空 chunks 只删不写；delete 幂等。</li>
 *   <li><b>混合检索</b>：原生 RRF 请求形状（retrievers 数组、rank_constant/rank_window_size、
 *       过滤分别落在 standard/knn 子检索器上）；debugRanks 补查分路排名；
 *       400 → BM25 + kNN 两次查询 + Java RRF 融合并粘性记住；queryEmbedding=null → 纯 BM25
 *       且 degraded=true、knnRank=null；tookMs 取 ES 的 took。</li>
 *   <li><b>失败可读</b>：非 2xx 带 HTTP 状态与中文原因；超时/连不上/响应不可解析/非法入参。</li>
 * </ol>
 *
 * <p>为让向量好断言，测试把索引维度配成 4（构造器参数），向量用整数/2 的幂。
 */
class EsSearchIndexTest {

    private static final String INDEX = "knowledge_chunks";
    private static final int DIM = 4;

    private final ObjectMapper json = new ObjectMapper();
    private StubServer stub;

    @BeforeEach
    void startStub() throws IOException {
        stub = new StubServer();
    }

    @AfterEach
    void stopStub() {
        stub.close();
    }

    private EsSearchIndex index() {
        return index("ik_max_word", 5);
    }

    private EsSearchIndex index(String analyzer, int timeoutSeconds) {
        return new EsSearchIndex(json, stub.baseUrl(), INDEX, analyzer, timeoutSeconds, DIM);
    }

    private JsonNode body(StubServer.Request req) throws IOException {
        return json.readTree(req.body());
    }

    private StubServer.Response unexpected(StubServer.Request req) {
        return new StubServer.Response(599, "unexpected request: " + req.method() + " " + req.path());
    }

    /** 索引已存在，删除/写入都成功。 */
    private StubServer.Responder indexExistsWriteOk() {
        return req -> {
            if (req.is("HEAD", "/" + INDEX)) {
                return new StubServer.Response(200, "");
            }
            if (req.is("POST", "/" + INDEX + "/_delete_by_query")) {
                return new StubServer.Response(200, "{\"deleted\":1,\"failures\":[]}");
            }
            if (req.is("POST", "/" + INDEX + "/_bulk")) {
                return new StubServer.Response(200, "{\"errors\":false,\"items\":[]}");
            }
            return unexpected(req);
        };
    }

    /** 索引已存在；POST _search 交给 handler；其余请求 599（多发/漏发会立刻暴露）。 */
    private StubServer.Responder indexExistsSearch(StubServer.Responder handler) {
        return req -> {
            if (req.is("HEAD", "/" + INDEX)) {
                return new StubServer.Response(200, "");
            }
            if (req.is("POST", "/" + INDEX + "/_search")) {
                return handler.handle(req);
            }
            return unexpected(req);
        };
    }

    /** 4 维向量；不传则用 [1,2,3,4]。 */
    private static IndexChunk chunk(long docId, int idx, String content, float... embedding) {
        float[] vec = embedding.length == 0 ? new float[]{1f, 2f, 3f, 4f} : embedding;
        return new IndexChunk(docId + ":" + idx, docId, 3L, 7L, "PRIVATE", idx, "标题",
                content, vec, "text-embedding-v3", "2026-12-16T10:00:00");
    }

    /** 一条命中的构造参数；heading 可 null（PDF/纯文本）。 */
    private record HitSpec(String chunkId, long documentId, int chunkIndex, String heading,
                           String content, double score) {
    }

    private static HitSpec hit(String chunkId, double score) {
        int colon = chunkId.indexOf(':');
        long docId = Long.parseLong(chunkId.substring(0, colon));
        int idx = Integer.parseInt(chunkId.substring(colon + 1));
        return new HitSpec(chunkId, docId, idx, "标题" + chunkId, "正文" + chunkId, score);
    }

    /** 造 ES _search 响应；{@code took < 0} 表示响应里不带 took。 */
    private String searchResponse(int took, List<HitSpec> specs) {
        ObjectNode root = json.createObjectNode();
        if (took >= 0) {
            root.put("took", took);
        }
        root.put("timed_out", false);
        ArrayNode hits = root.putObject("hits").putArray("hits");
        for (HitSpec s : specs) {
            ObjectNode h = hits.addObject();
            h.put("_index", INDEX);
            h.put("_id", s.chunkId());
            h.put("_score", s.score());
            ObjectNode src = h.putObject("_source");
            src.put("chunkId", s.chunkId());
            src.put("documentId", s.documentId());
            src.put("libraryId", 3L);
            src.put("chunkIndex", s.chunkIndex());
            if (s.heading() == null) {
                src.putNull("heading");
            } else {
                src.put("heading", s.heading());
            }
            src.put("content", s.content());
        }
        return root.toString();
    }

    private static final float[] QUERY_VECTOR = new float[]{1f, 0.5f, 0f, 0f};

    private void assertUserAndLibraryFilter(JsonNode filter) {
        JsonNode bool = filter.path("bool");
        assertThat(bool.isObject()).isTrue();
        assertThat(bool.path("filter").isArray()).isTrue();
        assertThat(bool.path("filter").get(0).path("term").path("libraryId").asLong()).isEqualTo(3L);
        JsonNode should = bool.path("should");
        assertThat(should.isArray()).isTrue();
        assertThat(should.size()).isEqualTo(2);
        assertThat(should.get(0).path("term").path("userId").asLong()).isEqualTo(7L);
        assertThat(should.get(1).path("term").path("visibility").asText()).isEqualTo("PUBLIC");
        assertThat(bool.path("minimum_should_match").asInt()).isEqualTo(1);
    }

    // ═════════════════════════ 一、建索引 ═════════════════════════

    @Test
    void 索引不存在时_HEAD_404_后_PUT_mapping_字段形状与文档一致() throws Exception {
        stub.respond(req -> {
            if (req.is("HEAD", "/" + INDEX)) {
                return new StubServer.Response(404, "");
            }
            if (req.is("PUT", "/" + INDEX)) {
                return new StubServer.Response(200, "{\"acknowledged\":true}");
            }
            if (req.is("POST", "/" + INDEX + "/_delete_by_query")) {
                return new StubServer.Response(200, "{\"deleted\":0,\"failures\":[]}");
            }
            if (req.is("POST", "/" + INDEX + "/_bulk")) {
                return new StubServer.Response(200, "{\"errors\":false,\"items\":[]}");
            }
            return unexpected(req);
        });

        index().replaceDocumentChunks(10, List.of(chunk(10, 0, "深蹲膝盖疼")));

        assertThat(stub.requests()).extracting(StubServer.Request::method, StubServer.Request::path)
                .containsExactly(
                        tuple("HEAD", "/" + INDEX),
                        tuple("PUT", "/" + INDEX),
                        tuple("POST", "/" + INDEX + "/_delete_by_query"),
                        tuple("POST", "/" + INDEX + "/_bulk"));

        JsonNode mapping = body(stub.requests("PUT", "/" + INDEX).get(0));
        JsonNode props = mapping.path("mappings").path("properties");
        // 字段集合与 docs/接口文档.md 7.1 + heading 完全一致，不多不少
        assertThat(props.size()).isEqualTo(11);
        assertThat(props.path("chunkId").path("type").asText()).isEqualTo("keyword");
        assertThat(props.path("documentId").path("type").asText()).isEqualTo("long");
        assertThat(props.path("libraryId").path("type").asText()).isEqualTo("long");
        assertThat(props.path("userId").path("type").asText()).isEqualTo("long");
        assertThat(props.path("visibility").path("type").asText()).isEqualTo("keyword");
        assertThat(props.path("chunkIndex").path("type").asText()).isEqualTo("integer");
        assertThat(props.path("heading").path("type").asText()).isEqualTo("text");
        assertThat(props.path("content").path("type").asText()).isEqualTo("text");
        assertThat(props.path("content").path("analyzer").asText()).isEqualTo("ik_max_word");
        assertThat(props.path("embedding").path("type").asText()).isEqualTo("dense_vector");
        assertThat(props.path("embedding").path("dims").asInt()).isEqualTo(DIM);
        assertThat(props.path("embedding").path("index").asBoolean()).isTrue();
        assertThat(props.path("embedding").path("similarity").asText()).isEqualTo("cosine");
        assertThat(props.path("embeddingModel").path("type").asText()).isEqualTo("keyword");
        assertThat(props.path("createdAt").path("type").asText()).isEqualTo("date");
    }

    @Test
    void 索引已存在时_HEAD_200_不重复_PUT_且后续操作不再_HEAD() {
        stub.respond(indexExistsWriteOk());
        EsSearchIndex idx = index();

        idx.replaceDocumentChunks(10, List.of(chunk(10, 0, "a")));
        idx.replaceDocumentChunks(10, List.of(chunk(10, 1, "b")));

        assertThat(stub.requests("HEAD", "/" + INDEX)).hasSize(1);
        assertThat(stub.requests("PUT", "/" + INDEX)).isEmpty();
        assertThat(stub.requests("POST", "/" + INDEX + "/_delete_by_query")).hasSize(2);
        assertThat(stub.requests("POST", "/" + INDEX + "/_bulk")).hasSize(2);
    }

    @Test
    void IK_分词器不被支持时自动回退_standard_并记住() throws Exception {
        stub.respond(req -> {
            if (req.is("HEAD", "/" + INDEX)) {
                return new StubServer.Response(404, "");
            }
            if (req.is("PUT", "/" + INDEX)) {
                String analyzer = body(req).path("mappings").path("properties")
                        .path("content").path("analyzer").asText();
                if ("ik_max_word".equals(analyzer)) {
                    return new StubServer.Response(400,
                            "{\"error\":{\"root_cause\":[{\"type\":\"mapper_parsing_exception\","
                                    + "\"reason\":\"analyzer [ik_max_word] has not been configured\"}],"
                                    + "\"type\":\"mapper_parsing_exception\","
                                    + "\"reason\":\"Failed to parse mapping: analyzer [ik_max_word] has not been configured\"},"
                                    + "\"status\":400}");
                }
                return new StubServer.Response(200, "{\"acknowledged\":true}");
            }
            if (req.is("POST", "/" + INDEX + "/_delete_by_query")) {
                return new StubServer.Response(200, "{\"deleted\":0,\"failures\":[]}");
            }
            if (req.is("POST", "/" + INDEX + "/_bulk")) {
                return new StubServer.Response(200, "{\"errors\":false,\"items\":[]}");
            }
            return unexpected(req);
        });
        EsSearchIndex idx = index();

        idx.replaceDocumentChunks(10, List.of(chunk(10, 0, "a")));
        idx.replaceDocumentChunks(10, List.of(chunk(10, 1, "b")));

        // 第一次 PUT ik_max_word 被 400 拒；自动改用 standard 重试成功
        List<StubServer.Request> puts = stub.requests("PUT", "/" + INDEX);
        assertThat(puts).hasSize(2);
        assertThat(body(puts.get(0)).path("mappings").path("properties").path("content").path("analyzer").asText())
                .isEqualTo("ik_max_word");
        assertThat(body(puts.get(1)).path("mappings").path("properties").path("content").path("analyzer").asText())
                .isEqualTo("standard");
        // 记住：第二次 replace 不再 HEAD、也不再 PUT
        assertThat(stub.requests("HEAD", "/" + INDEX)).hasSize(1);
        assertThat(stub.requests("POST", "/" + INDEX + "/_bulk")).hasSize(2);
    }

    @Test
    void 建索引_400_不是分词器问题_直接抛带状态的中文错误且不误回退() {
        stub.respond(req -> {
            if (req.is("HEAD", "/" + INDEX)) {
                return new StubServer.Response(404, "");
            }
            if (req.is("PUT", "/" + INDEX)) {
                return new StubServer.Response(400,
                        "{\"error\":{\"type\":\"mapper_parsing_exception\","
                                + "\"reason\":\"Failed to parse mapping: unknown field [embedding]\"},\"status\":400}");
            }
            return unexpected(req);
        });

        Throwable thrown = catchThrowable(
                () -> index().replaceDocumentChunks(10, List.of(chunk(10, 0, "a"))));

        assertThat(thrown).isInstanceOf(SearchException.class)
                .hasMessageContaining("创建索引")
                .hasMessageContaining("HTTP 400")
                .hasMessageContaining("unknown field [embedding]");
        assertThat(((SearchException) thrown).status()).isEqualTo(400);
        // 不是分词器问题 → 不应重试 standard；也不应继续删/写
        assertThat(stub.requests("PUT", "/" + INDEX)).hasSize(1);
        assertThat(stub.requests("POST", "/" + INDEX + "/_bulk")).isEmpty();
    }

    @Test
    void 并发建索引撞上_resource_already_exists_当作已存在() {
        stub.respond(req -> {
            if (req.is("HEAD", "/" + INDEX)) {
                return new StubServer.Response(404, "");
            }
            if (req.is("PUT", "/" + INDEX)) {
                return new StubServer.Response(400,
                        "{\"error\":{\"type\":\"resource_already_exists_exception\","
                                + "\"reason\":\"index [knowledge_chunks/abc] already exists\"},\"status\":400}");
            }
            if (req.is("POST", "/" + INDEX + "/_delete_by_query")) {
                return new StubServer.Response(200, "{\"deleted\":0,\"failures\":[]}");
            }
            if (req.is("POST", "/" + INDEX + "/_bulk")) {
                return new StubServer.Response(200, "{\"errors\":false,\"items\":[]}");
            }
            return unexpected(req);
        });

        // 两个实例同时首写：HEAD 都 404，一个 PUT 成功、另一个 PUT 撞 already exists，都不该失败
        index().replaceDocumentChunks(10, List.of(chunk(10, 0, "a")));

        assertThat(stub.requests("PUT", "/" + INDEX)).hasSize(1);
        assertThat(stub.requests("POST", "/" + INDEX + "/_bulk")).hasSize(1);
    }

    // ═════════════════════════ 二、写 / 删 ═════════════════════════

    @Test
    void replace_先删旧再_bulk_写入_请求形状正确() throws Exception {
        stub.respond(indexExistsWriteOk());
        IndexChunk first = new IndexChunk("10:0", 10, 3, 7, "PRIVATE", 0, "一、饮食",
                "每天 1.6 g/kg", new float[]{1f, 2f, 3f, 4f}, "text-embedding-v3",
                "2026-12-16T10:00:00");
        IndexChunk second = new IndexChunk("10:1", 10, 3, 7, "PUBLIC", 1, null,
                "深蹲膝盖疼", new float[]{5f, 6f, 7f, 8f}, "text-embedding-v3",
                "2026-12-16T10:00:01");

        index().replaceDocumentChunks(10, List.of(first, second));

        List<StubServer.Request> reqs = stub.requests();
        assertThat(reqs).extracting(StubServer.Request::method, StubServer.Request::path)
                .containsExactly(
                        tuple("HEAD", "/" + INDEX),
                        tuple("POST", "/" + INDEX + "/_delete_by_query"),
                        tuple("POST", "/" + INDEX + "/_bulk"));

        // 删旧：term documentId，refresh=true（不 refresh 的话紧接着的检索看不到删除）
        StubServer.Request delete = reqs.get(1);
        assertThat(delete.query()).isEqualTo("refresh=true");
        assertThat(body(delete).path("query").path("term").path("documentId").asLong()).isEqualTo(10L);

        // 写新：NDJSON，每个 chunk 两行（动作行 + 文档行），_id=chunkId，末尾换行
        StubServer.Request bulk = reqs.get(2);
        assertThat(bulk.query()).isEqualTo("refresh=true");
        assertThat(bulk.contentType()).startsWith("application/x-ndjson");
        assertThat(bulk.body()).endsWith("\n");
        String[] lines = bulk.body().split("\n");
        assertThat(lines).hasSize(4);

        assertThat(json.readTree(lines[0]).path("index").path("_id").asText()).isEqualTo("10:0");
        JsonNode doc0 = json.readTree(lines[1]);
        assertThat(doc0.path("chunkId").asText()).isEqualTo("10:0");
        assertThat(doc0.path("documentId").asLong()).isEqualTo(10L);
        assertThat(doc0.path("libraryId").asLong()).isEqualTo(3L);
        assertThat(doc0.path("userId").asLong()).isEqualTo(7L);
        assertThat(doc0.path("visibility").asText()).isEqualTo("PRIVATE");
        assertThat(doc0.path("chunkIndex").asInt()).isZero();
        assertThat(doc0.path("heading").asText()).isEqualTo("一、饮食");
        assertThat(doc0.path("content").asText()).isEqualTo("每天 1.6 g/kg");
        assertThat(doc0.path("embedding").size()).isEqualTo(4);
        assertThat(doc0.path("embedding").get(0).asDouble()).isEqualTo(1.0);
        assertThat(doc0.path("embedding").get(3).asDouble()).isEqualTo(4.0);
        assertThat(doc0.path("embeddingModel").asText()).isEqualTo("text-embedding-v3");
        assertThat(doc0.path("createdAt").asText()).isEqualTo("2026-12-16T10:00:00");

        assertThat(json.readTree(lines[2]).path("index").path("_id").asText()).isEqualTo("10:1");
        JsonNode doc1 = json.readTree(lines[3]);
        // heading 为 null 时显式写 null（字段存在、值为 null），便于 _source 回读保持一致
        assertThat(doc1.has("heading")).isTrue();
        assertThat(doc1.path("heading").isNull()).isTrue();
        assertThat(doc1.path("visibility").asText()).isEqualTo("PUBLIC");
        assertThat(doc1.path("chunkIndex").asInt()).isEqualTo(1);
        assertThat(doc1.path("embedding").get(0).asDouble()).isEqualTo(5.0);
        assertThat(doc1.path("createdAt").asText()).isEqualTo("2026-12-16T10:00:01");
    }

    @Test
    void chunks_为空或_null_时只删旧不写_bulk() {
        stub.respond(indexExistsWriteOk());
        EsSearchIndex idx = index();

        idx.replaceDocumentChunks(10, List.of());
        idx.replaceDocumentChunks(10, null);

        // 「空列表」表示这篇文档不再有任何块：旧块必须删掉，但绝不能发空 _bulk（ES 会 400）
        assertThat(stub.requests("POST", "/" + INDEX + "/_delete_by_query")).hasSize(2);
        assertThat(stub.requests("POST", "/" + INDEX + "/_bulk")).isEmpty();
    }

    @Test
    void bulk_返回_errors_true_时抛错并带出失败条目原因() {
        stub.respond(req -> {
            if (req.is("HEAD", "/" + INDEX)) {
                return new StubServer.Response(200, "");
            }
            if (req.is("POST", "/" + INDEX + "/_delete_by_query")) {
                return new StubServer.Response(200, "{\"deleted\":0,\"failures\":[]}");
            }
            if (req.is("POST", "/" + INDEX + "/_bulk")) {
                return new StubServer.Response(200,
                        "{\"took\":3,\"errors\":true,\"items\":["
                                + "{\"index\":{\"_id\":\"10:0\",\"status\":201}},"
                                + "{\"index\":{\"_id\":\"10:1\",\"status\":400,"
                                + "\"error\":{\"type\":\"mapper_parsing_exception\","
                                + "\"reason\":\"failed to parse field [createdAt]\"}}}]}");
            }
            return unexpected(req);
        });

        Throwable thrown = catchThrowable(
                () -> index().replaceDocumentChunks(10, List.of(chunk(10, 0, "a"), chunk(10, 1, "b"))));

        // HTTP 200 但 errors=true：不能当成功，否则文档变 READY 而块已经丢了
        assertThat(thrown).isInstanceOf(SearchException.class)
                .hasMessageContaining("批量写入索引")
                .hasMessageContaining("errors=true")
                .hasMessageContaining("1 条")
                .hasMessageContaining("10:1")
                .hasMessageContaining("failed to parse field [createdAt]");
        assertThat(((SearchException) thrown).status()).isZero();
    }

    @Test
    void bulk_非_2xx_抛带状态与原文的_SearchException() {
        stub.respond(req -> {
            if (req.is("HEAD", "/" + INDEX)) {
                return new StubServer.Response(200, "");
            }
            if (req.is("POST", "/" + INDEX + "/_delete_by_query")) {
                return new StubServer.Response(200, "{\"deleted\":0,\"failures\":[]}");
            }
            if (req.is("POST", "/" + INDEX + "/_bulk")) {
                return new StubServer.Response(503,
                        "{\"error\":{\"type\":\"cluster_block_exception\","
                                + "\"reason\":\"blocked by: [FORBIDDEN/12/index read-only]\"},\"status\":503}");
            }
            return unexpected(req);
        });

        Throwable thrown = catchThrowable(
                () -> index().replaceDocumentChunks(10, List.of(chunk(10, 0, "a"))));

        assertThat(thrown).isInstanceOf(SearchException.class)
                .hasMessageContaining("批量写入索引")
                .hasMessageContaining("HTTP 503")
                .hasMessageContaining("cluster_block_exception");
        assertThat(((SearchException) thrown).status()).isEqualTo(503);
    }

    @Test
    void 入参校验_documentId_不一致或向量异常时在发请求前报错() {
        EsSearchIndex idx = index();

        assertThatThrownBy(() -> idx.replaceDocumentChunks(10, List.of(chunk(11, 0, "x"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("documentId");

        IndexChunk noVector = new IndexChunk("10:0", 10, 3, 7, "PRIVATE", 0, null, "x",
                null, "text-embedding-v3", "2026-12-16T10:00:00");
        assertThatThrownBy(() -> idx.replaceDocumentChunks(10, List.of(noVector)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("embedding");

        assertThatThrownBy(() -> idx.replaceDocumentChunks(10, List.of(chunk(10, 0, "x", 1f, 2f, 3f))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("维度")
                .hasMessageContaining("3")
                .hasMessageContaining("4");

        assertThatThrownBy(() -> idx.replaceDocumentChunks(10,
                List.of(chunk(10, 0, "x", 1f, Float.NaN, 3f, 4f))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("NaN");

        IndexChunk blankId = new IndexChunk("  ", 10, 3, 7, "PRIVATE", 0, null, "x",
                new float[]{1f, 2f, 3f, 4f}, "text-embedding-v3", "2026-12-16T10:00:00");
        assertThatThrownBy(() -> idx.replaceDocumentChunks(10, List.of(blankId)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("chunkId");

        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void deleteDocument_按_documentId_删除并检查分片失败() throws Exception {
        stub.respond(req -> {
            if (req.is("POST", "/" + INDEX + "/_delete_by_query")) {
                return new StubServer.Response(200, "{\"deleted\":3,\"failures\":[]}");
            }
            return unexpected(req);
        });

        index().deleteDocument(42);

        List<StubServer.Request> reqs = stub.requests();
        assertThat(reqs).hasSize(1);
        assertThat(reqs.get(0).method()).isEqualTo("POST");
        assertThat(reqs.get(0).path()).isEqualTo("/" + INDEX + "/_delete_by_query");
        assertThat(reqs.get(0).query()).isEqualTo("refresh=true");
        assertThat(body(reqs.get(0)).path("query").path("term").path("documentId").asLong()).isEqualTo(42L);
        // 删文档不触发 HEAD/建索引：删一个从未成功索引过的文档不该顺手建空索引
        assertThat(stub.requests("HEAD", "/" + INDEX)).isEmpty();

        // HTTP 200 但分片失败：不能让用户以为删干净了（会留下检索得到的幽灵块）
        stub.respond(req -> new StubServer.Response(200,
                "{\"deleted\":0,\"failures\":[{\"shard\":0,\"index\":\"knowledge_chunks\","
                        + "\"reason\":{\"type\":\"x\",\"reason\":\"boom\"}}]}"));
        Throwable thrown = catchThrowable(() -> index().deleteDocument(42));
        assertThat(thrown).isInstanceOf(SearchException.class)
                .hasMessageContaining("删除文档索引")
                .hasMessageContaining("分片失败")
                .hasMessageContaining("boom");
        assertThat(((SearchException) thrown).status()).isZero();
    }

    @Test
    void deleteDocument_索引不存在时幂等成功_其他_404_仍报错() {
        stub.respond(req -> new StubServer.Response(404,
                "{\"error\":{\"type\":\"index_not_found_exception\","
                        + "\"reason\":\"no such index [knowledge_chunks]\"},\"status\":404}"));

        index().deleteDocument(42); // 不抛：索引不存在 == 没有旧数据可删
        assertThat(stub.requests()).hasSize(1);

        stub.respond(req -> new StubServer.Response(404, "{\"error\":\"some other 404\"}"));
        Throwable thrown = catchThrowable(() -> index().deleteDocument(42));
        assertThat(thrown).isInstanceOf(SearchException.class)
                .hasMessageContaining("HTTP 404")
                .hasMessageContaining("some other 404");
        assertThat(((SearchException) thrown).status()).isEqualTo(404);
    }

    // ═════════════════════════ 三、混合检索 ═════════════════════════

    @Test
    void 原生_RRF_请求形状_无过滤_并解析命中与_took() throws Exception {
        // 第二条 heading 为 null（PDF/纯文本场景）
        HitSpec noHeading = new HitSpec("11:2", 11, 2, null, "没有标题的正文", 0.0161);
        stub.respond(indexExistsSearch(req -> new StubServer.Response(200,
                searchResponse(12, List.of(hit("10:0", 0.0325), noHeading)))));

        SearchResult result = index().hybridSearch(
                new SearchRequest("深蹲膝盖疼", QUERY_VECTOR, null, null, 3, false));

        // debugRanks=false：除了那次原生 RRF 查询，不应有补查
        List<StubServer.Request> searches = stub.requests("POST", "/" + INDEX + "/_search");
        assertThat(searches).hasSize(1);
        JsonNode reqBody = body(searches.get(0));
        assertThat(reqBody.has("query")).isFalse();
        assertThat(reqBody.has("knn")).isFalse();

        JsonNode rrf = reqBody.path("retriever").path("rrf");
        JsonNode retrievers = rrf.path("retrievers");
        assertThat(retrievers.isArray()).isTrue();
        assertThat(retrievers.size()).isEqualTo(2);

        // 子检索器 1：standard（BM25 match content）
        JsonNode standard = retrievers.get(0).path("standard");
        assertThat(standard.path("query").path("match").path("content").asText()).isEqualTo("深蹲膝盖疼");
        assertThat(standard.has("filter")).isFalse();

        // 子检索器 2：knn（field embedding / query_vector / k / num_candidates）
        JsonNode knn = retrievers.get(1).path("knn");
        assertThat(knn.path("field").asText()).isEqualTo("embedding");
        assertThat(knn.path("query_vector").size()).isEqualTo(4);
        assertThat(knn.path("query_vector").get(0).asDouble()).isEqualTo(1.0);
        assertThat(knn.path("query_vector").get(1).asDouble()).isEqualTo(0.5);
        assertThat(knn.path("k").asInt()).isEqualTo(50);
        assertThat(knn.path("num_candidates").asInt()).isEqualTo(100);
        assertThat(knn.has("filter")).isFalse();

        // RRF 参数与顶层 size
        assertThat(rrf.path("rank_constant").asInt()).isEqualTo(60);
        assertThat(rrf.path("rank_window_size").asInt()).isEqualTo(50);
        assertThat(rrf.has("filter")).isFalse(); // 无过滤条件时不带 filter 字段
        assertThat(reqBody.path("size").asInt()).isEqualTo(3);

        // 只取需要的字段，别把 1024 维 embedding 传回来
        List<String> sourceFields = new ArrayList<>();
        reqBody.path("_source").forEach(n -> sourceFields.add(n.asText()));
        assertThat(sourceFields).containsExactly(
                "chunkId", "documentId", "libraryId", "chunkIndex", "heading", "content");

        // 解析结果：保留原生 RRF 的分数与顺序；tookMs 用 ES 的 took
        assertThat(result.degraded()).isFalse();
        assertThat(result.tookMs()).isEqualTo(12);
        assertThat(result.hits()).hasSize(2);
        SearchHit first = result.hits().get(0);
        assertThat(first.chunkId()).isEqualTo("10:0");
        assertThat(first.documentId()).isEqualTo(10L);
        assertThat(first.libraryId()).isEqualTo(3L);
        assertThat(first.chunkIndex()).isZero();
        assertThat(first.heading()).isEqualTo("标题10:0");
        assertThat(first.content()).isEqualTo("正文10:0");
        assertThat(first.score()).isEqualTo(0.0325);
        assertThat(first.bm25Rank()).isNull();
        assertThat(first.knnRank()).isNull();

        SearchHit second = result.hits().get(1);
        assertThat(second.chunkId()).isEqualTo("11:2");
        assertThat(second.documentId()).isEqualTo(11L);
        assertThat(second.chunkIndex()).isEqualTo(2);
        assertThat(second.heading()).isNull();
        assertThat(second.content()).isEqualTo("没有标题的正文");
        assertThat(second.score()).isEqualTo(0.0161);
    }

    @Test
    void 原生_RRF_用户与库过滤分别落在两个子检索器上() throws Exception {
        stub.respond(indexExistsSearch(req -> new StubServer.Response(200, searchResponse(5, List.of()))));

        index().hybridSearch(new SearchRequest("蛋白", QUERY_VECTOR, 7L, 3L, 5, false));

        JsonNode reqBody = body(stub.requests("POST", "/" + INDEX + "/_search").get(0));
        JsonNode rrf = reqBody.path("retriever").path("rrf");
        JsonNode retrievers = rrf.path("retrievers");
        JsonNode standardFilter = retrievers.get(0).path("standard").path("filter");
        JsonNode knnFilter = retrievers.get(1).path("knn").path("filter");
        assertUserAndLibraryFilter(standardFilter);
        assertUserAndLibraryFilter(knnFilter);
        assertThat(standardFilter).isEqualTo(knnFilter);
        // 没有把 filter 放到 rrf 顶层（8.15.0 的 rrf 顶层 filter 不一定支持）
        assertThat(rrf.has("filter")).isFalse();
    }

    @Test
    void 过滤条件_只有用户时只用_should_只有库时是_term() throws Exception {
        stub.respond(indexExistsSearch(req -> new StubServer.Response(200, searchResponse(5, List.of()))));
        EsSearchIndex idx = index();

        idx.hybridSearch(new SearchRequest("蛋白", QUERY_VECTOR, 7L, null, 5, false));
        idx.hybridSearch(new SearchRequest("蛋白", QUERY_VECTOR, null, 3L, 5, false));

        List<StubServer.Request> searches = stub.requests("POST", "/" + INDEX + "/_search");
        assertThat(searches).hasSize(2);

        // 只有 userId：bool.should(userId, visibility=PUBLIC) + minimum_should_match=1
        JsonNode userOnly = body(searches.get(0)).path("retriever").path("rrf")
                .path("retrievers").get(0).path("standard").path("filter");
        assertThat(userOnly.path("bool").isObject()).isTrue();
        assertThat(userOnly.path("bool").has("filter")).isFalse();
        assertThat(userOnly.path("bool").path("should").size()).isEqualTo(2);
        assertThat(userOnly.path("bool").path("should").get(0).path("term").path("userId").asLong()).isEqualTo(7L);
        assertThat(userOnly.path("bool").path("should").get(1).path("term").path("visibility").asText()).isEqualTo("PUBLIC");
        assertThat(userOnly.path("bool").path("minimum_should_match").asInt()).isEqualTo(1);
        assertThat(userOnly.has("term")).isFalse();

        // 只有 libraryId：直接是 term libraryId
        JsonNode libraryOnly = body(searches.get(1)).path("retriever").path("rrf")
                .path("retrievers").get(0).path("standard").path("filter");
        assertThat(libraryOnly.path("term").path("libraryId").asLong()).isEqualTo(3L);
        assertThat(libraryOnly.has("bool")).isFalse();
        // kNN 侧也带同一过滤条件
        JsonNode libraryOnlyKnn = body(searches.get(1)).path("retriever").path("rrf")
                .path("retrievers").get(1).path("knn").path("filter");
        assertThat(libraryOnlyKnn).isEqualTo(libraryOnly);
    }

    @Test
    void 原生_RRF_debugRanks_为_true_时补查两路原始排名() throws Exception {
        stub.respond(indexExistsSearch(req -> {
            JsonNode b = body(req);
            if (b.has("retriever")) {
                // 原生 RRF 顺序：[11:0, 10:0]，分数是 ES 算好的融合分
                return new StubServer.Response(200,
                        searchResponse(12, List.of(hit("11:0", 0.0325), hit("10:0", 0.0161))));
            }
            if (b.has("knn")) {
                return new StubServer.Response(200, searchResponse(4, List.of(hit("11:0", 0.9), hit("12:0", 0.8))));
            }
            return new StubServer.Response(200, searchResponse(3, List.of(hit("10:0", 9.0), hit("11:0", 8.0))));
        }));

        SearchResult result = index().hybridSearch(
                new SearchRequest("深蹲膝盖疼", QUERY_VECTOR, 7L, 3L, 2, true));

        List<StubServer.Request> searches = stub.requests("POST", "/" + INDEX + "/_search");
        assertThat(searches).hasSize(3);
        JsonNode nativeBody = body(searches.get(0));
        assertThat(nativeBody.has("retriever")).isTrue();

        // 第 2 次：BM25 原始排名查询（window=50，同一过滤条件）
        JsonNode bm25Body = body(searches.get(1));
        assertThat(bm25Body.has("retriever")).isFalse();
        assertThat(bm25Body.has("knn")).isFalse();
        assertThat(bm25Body.path("size").asInt()).isEqualTo(50);
        assertThat(bm25Body.path("query").path("bool").path("must").get(0).path("match").path("content").asText())
                .isEqualTo("深蹲膝盖疼");
        assertUserAndLibraryFilter(bm25Body.path("query").path("bool").path("filter").get(0));
        assertThat(bm25Body.path("query").path("bool").path("filter").get(0))
                .isEqualTo(nativeBody.path("retriever").path("rrf").path("retrievers").get(0)
                        .path("standard").path("filter"));

        // 第 3 次：kNN 原始排名查询（k=50, num_candidates=100, size=50, 同一过滤条件与查询向量）
        JsonNode knnBody = body(searches.get(2));
        assertThat(knnBody.has("retriever")).isFalse();
        assertThat(knnBody.path("size").asInt()).isEqualTo(50);
        assertThat(knnBody.path("knn").path("field").asText()).isEqualTo("embedding");
        assertThat(knnBody.path("knn").path("k").asInt()).isEqualTo(50);
        assertThat(knnBody.path("knn").path("num_candidates").asInt()).isEqualTo(100);
        assertThat(knnBody.path("knn").path("query_vector").get(0).asDouble()).isEqualTo(1.0);
        assertThat(knnBody.path("knn").path("query_vector").get(1).asDouble()).isEqualTo(0.5);
        assertUserAndLibraryFilter(knnBody.path("knn").path("filter"));

        // 命中顺序与分数保留原生 RRF 的；补查只用于填 bm25Rank/knnRank
        assertThat(result.degraded()).isFalse();
        assertThat(result.tookMs()).isEqualTo(12);
        assertThat(result.hits()).hasSize(2);
        SearchHit b = result.hits().get(0);
        assertThat(b.chunkId()).isEqualTo("11:0");
        assertThat(b.score()).isEqualTo(0.0325);
        assertThat(b.bm25Rank()).isEqualTo(2); // BM25 列表里排第 2
        assertThat(b.knnRank()).isEqualTo(1);  // kNN 列表里排第 1
        SearchHit a = result.hits().get(1);
        assertThat(a.chunkId()).isEqualTo("10:0");
        assertThat(a.score()).isEqualTo(0.0161);
        assertThat(a.bm25Rank()).isEqualTo(1);
        assertThat(a.knnRank()).isNull(); // 不在 kNN 列表里
    }

    @Test
    void 原生_RRF_返回_400_时回退两路查询并_Java_侧融合_且记住回退() throws Exception {
        stub.respond(indexExistsSearch(req -> {
            JsonNode b = body(req);
            if (b.has("retriever")) {
                // ES 8.10 的典型报错：不认识顶层 retriever
                return new StubServer.Response(400,
                        "{\"error\":{\"root_cause\":[{\"type\":\"parsing_exception\","
                                + "\"reason\":\"Unknown key for a START_OBJECT in [retriever].\"}],"
                                + "\"type\":\"parsing_exception\","
                                + "\"reason\":\"Unknown key for a START_OBJECT in [retriever].\"},\"status\":400}");
            }
            if (b.has("knn")) {
                // kNN 列表：[11:0, 12:0]
                return new StubServer.Response(200, searchResponse(4, List.of(hit("11:0", 0.9), hit("12:0", 0.8))));
            }
            // BM25 列表：[10:0, 11:0]
            return new StubServer.Response(200, searchResponse(3, List.of(hit("10:0", 9.0), hit("11:0", 8.0))));
        }));
        EsSearchIndex idx = index();
        SearchRequest request = new SearchRequest("深蹲膝盖疼", QUERY_VECTOR, 7L, 3L, 2, true);

        SearchResult first = idx.hybridSearch(request);

        // 融合：11:0 = BM25#2 + kNN#1 = 1/62 + 1/61；10:0 = BM25#1 = 1/61；12:0 = kNN#2 = 1/62（被 topK=2 截掉）
        assertThat(first.degraded()).isFalse(); // 两路都跑了，不算降级
        assertThat(first.tookMs()).isEqualTo(7); // BM25 took 3 + kNN took 4
        assertThat(first.hits()).hasSize(2);
        SearchHit b = first.hits().get(0);
        assertThat(b.chunkId()).isEqualTo("11:0");
        assertThat(b.score()).isCloseTo(1.0 / 62 + 1.0 / 61, within(1e-12));
        assertThat(b.bm25Rank()).isEqualTo(2);
        assertThat(b.knnRank()).isEqualTo(1);
        SearchHit a = first.hits().get(1);
        assertThat(a.chunkId()).isEqualTo("10:0");
        assertThat(a.score()).isCloseTo(1.0 / 61, within(1e-12));
        assertThat(a.bm25Rank()).isEqualTo(1);
        assertThat(a.knnRank()).isNull();

        List<StubServer.Request> searches = stub.requests("POST", "/" + INDEX + "/_search");
        assertThat(searches).hasSize(3); // 原生 400 + BM25 + kNN
        assertThat(body(searches.get(0)).has("retriever")).isTrue();
        JsonNode bm25Body = body(searches.get(1));
        assertThat(bm25Body.path("size").asInt()).isEqualTo(50);
        assertThat(bm25Body.path("query").path("bool").path("must").get(0).path("match").path("content").asText())
                .isEqualTo("深蹲膝盖疼");
        assertUserAndLibraryFilter(bm25Body.path("query").path("bool").path("filter").get(0));
        JsonNode knnBody = body(searches.get(2));
        assertThat(knnBody.path("size").asInt()).isEqualTo(50);
        assertThat(knnBody.path("knn").path("k").asInt()).isEqualTo(50);
        assertThat(knnBody.path("knn").path("num_candidates").asInt()).isEqualTo(100);
        assertUserAndLibraryFilter(knnBody.path("knn").path("filter"));

        // 第二次检索：粘性回退，不再白跑一次注定 400 的原生请求
        SearchResult second = idx.hybridSearch(request);
        assertThat(second.hits()).extracting(SearchHit::chunkId).containsExactly("11:0", "10:0");
        List<StubServer.Request> all = stub.requests("POST", "/" + INDEX + "/_search");
        assertThat(all).hasSize(5);
        assertThat(body(all.get(0)).has("retriever")).isTrue();
        assertThat(body(all.get(3)).has("retriever")).isFalse();
        assertThat(body(all.get(4)).has("retriever")).isFalse();
    }

    @Test
    void 回退融合_同分时_BM25_优先_且顺序确定() throws Exception {
        stub.respond(indexExistsSearch(req -> {
            JsonNode b = body(req);
            if (b.has("retriever")) {
                return new StubServer.Response(400,
                        "{\"error\":{\"type\":\"parsing_exception\",\"reason\":\"Unknown key for a START_OBJECT in [retriever].\"},\"status\":400}");
            }
            if (b.has("knn")) {
                return new StubServer.Response(200, searchResponse(1, List.of(hit("31:0", 0.9))));
            }
            return new StubServer.Response(200, searchResponse(1, List.of(hit("30:0", 9.0))));
        }));

        SearchResult result = index().hybridSearch(
                new SearchRequest("深蹲", QUERY_VECTOR, null, null, 2, false));

        // 30:0 与 31:0 都是 1/61；bm25Rank 非空者排前，避免同分顺序随遍历顺序漂移
        assertThat(result.hits()).extracting(SearchHit::chunkId).containsExactly("30:0", "31:0");
        assertThat(result.hits().get(0).score()).isCloseTo(1.0 / 61, within(1e-12));
        assertThat(result.hits().get(1).score()).isCloseTo(1.0 / 61, within(1e-12));
        // 回退路径本来就跑了两路；即便 debugRanks=false，排名也顺手填上（不额外花往返）
        assertThat(result.hits().get(0).bm25Rank()).isEqualTo(1);
        assertThat(result.hits().get(0).knnRank()).isNull();
        assertThat(result.hits().get(1).bm25Rank()).isNull();
        assertThat(result.hits().get(1).knnRank()).isEqualTo(1);
    }

    @Test
    void queryEmbedding_为_null_时只跑_BM25_标_degraded_且_knnRank_为_null() throws Exception {
        stub.respond(indexExistsSearch(req -> {
            JsonNode b = body(req);
            if (b.has("retriever") || b.has("knn")) {
                return new StubServer.Response(599, "降级路径不应发向量/原生请求");
            }
            return new StubServer.Response(200,
                    searchResponse(6, List.of(hit("10:0", 9.0), hit("11:0", 7.0), hit("12:0", 5.0))));
        }));

        SearchResult result = index().hybridSearch(
                new SearchRequest("蛋白", null, 7L, null, 2, true));

        assertThat(result.degraded()).isTrue();
        assertThat(result.tookMs()).isEqualTo(6);
        assertThat(result.hits()).hasSize(2);
        SearchHit first = result.hits().get(0);
        assertThat(first.chunkId()).isEqualTo("10:0");
        assertThat(first.score()).isCloseTo(1.0 / 61, within(1e-12)); // 单路 RRF：1/(60+1)
        assertThat(first.bm25Rank()).isEqualTo(1);
        assertThat(first.knnRank()).isNull();
        SearchHit second = result.hits().get(1);
        assertThat(second.chunkId()).isEqualTo("11:0");
        assertThat(second.score()).isCloseTo(1.0 / 62, within(1e-12));
        assertThat(second.bm25Rank()).isEqualTo(2);
        assertThat(second.knnRank()).isNull();

        List<StubServer.Request> searches = stub.requests("POST", "/" + INDEX + "/_search");
        assertThat(searches).hasSize(1);
        JsonNode b = body(searches.get(0));
        assertThat(b.has("retriever")).isFalse();
        assertThat(b.has("knn")).isFalse();
        assertThat(b.path("size").asInt()).isEqualTo(50);
        assertThat(b.path("query").path("bool").path("must").get(0).path("match").path("content").asText())
                .isEqualTo("蛋白");
        // 降级不能变成越权：纯 BM25 同样带用户过滤
        JsonNode filter = b.path("query").path("bool").path("filter").get(0);
        assertThat(filter.path("bool").path("should").get(0).path("term").path("userId").asLong()).isEqualTo(7L);
        assertThat(filter.path("bool").path("should").get(1).path("term").path("visibility").asText()).isEqualTo("PUBLIC");
        assertThat(filter.path("bool").path("minimum_should_match").asInt()).isEqualTo(1);
    }

    @Test
    void 原生_RRF_非_400_错误报_SearchException_且不置粘性回退() throws Exception {
        stub.respond(indexExistsSearch(req -> new StubServer.Response(500,
                "{\"error\":{\"type\":\"internal\",\"reason\":\"boom\"},\"status\":500}")));
        EsSearchIndex idx = index();
        SearchRequest request = new SearchRequest("深蹲", QUERY_VECTOR, null, null, 5, false);

        Throwable thrown = catchThrowable(() -> idx.hybridSearch(request));
        assertThat(thrown).isInstanceOf(SearchException.class)
                .hasMessageContaining("原生 RRF 检索")
                .hasMessageContaining("HTTP 500")
                .hasMessageContaining("boom");
        assertThat(((SearchException) thrown).status()).isEqualTo(500);

        // 500 是临时故障，不是「不支持 retriever」：下一次仍应尝试原生
        stub.respond(indexExistsSearch(req -> new StubServer.Response(200,
                searchResponse(8, List.of(hit("10:0", 0.5))))));
        SearchResult result = idx.hybridSearch(request);
        assertThat(result.hits()).hasSize(1);
        List<StubServer.Request> searches = stub.requests("POST", "/" + INDEX + "/_search");
        assertThat(searches).hasSize(2);
        assertThat(body(searches.get(1)).has("retriever")).isTrue();
    }

    @Test
    void 响应不可解析时给出可读_SearchException() {
        EsSearchIndex idx = index();
        SearchRequest request = new SearchRequest("深蹲", QUERY_VECTOR, null, null, 5, false);

        stub.respond(indexExistsSearch(req -> new StubServer.Response(200, "<html>bad gateway</html>")));
        assertThatThrownBy(() -> idx.hybridSearch(request))
                .isInstanceOf(SearchException.class)
                .hasMessageContaining("JSON")
                .hasMessageContaining("bad gateway");

        stub.respond(indexExistsSearch(req -> new StubServer.Response(200, "{}")));
        assertThatThrownBy(() -> idx.hybridSearch(request))
                .isInstanceOf(SearchException.class)
                .hasMessageContaining("hits.hits");

        stub.respond(indexExistsSearch(req -> new StubServer.Response(200,
                "{\"hits\":{\"hits\":[{\"_id\":\"10:0\",\"_score\":1.0}]}}")));
        assertThatThrownBy(() -> idx.hybridSearch(request))
                .isInstanceOf(SearchException.class)
                .hasMessageContaining("_source");
    }

    @Test
    void 非法请求在访问_ES_前被挡下() {
        EsSearchIndex idx = index();

        // 查询向量维度与索引不一致：多发一次注定 400 的请求没有意义，提前报中文错
        assertThatThrownBy(() -> idx.hybridSearch(new SearchRequest("深蹲", new float[]{1f, 2f, 3f}, null, null, 5, false)))
                .isInstanceOf(SearchException.class)
                .hasMessageContaining("维度")
                .hasMessageContaining("3")
                .hasMessageContaining("4");

        assertThatThrownBy(() -> idx.hybridSearch(new SearchRequest("   ", null, null, null, 5, false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("检索词");
        assertThatThrownBy(() -> idx.hybridSearch(null))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(stub.requests()).isEmpty();
    }

    @Test
    void topK_越界归一_0_变_5_超过_50_截到_50_且无_took_时用实际耗时() throws Exception {
        // 响应不带 took：tookMs 退回实际墙钟耗时（>=0）
        stub.respond(indexExistsSearch(req -> new StubServer.Response(200, searchResponse(-1, List.of()))));
        EsSearchIndex idx = index();

        SearchResult r0 = idx.hybridSearch(new SearchRequest("深蹲", QUERY_VECTOR, null, null, 0, false));
        SearchResult r100 = idx.hybridSearch(new SearchRequest("深蹲", QUERY_VECTOR, null, null, 100, false));

        assertThat(r0.tookMs()).isGreaterThanOrEqualTo(0);
        assertThat(r0.hits()).isEmpty();
        assertThat(r0.degraded()).isFalse();

        List<StubServer.Request> searches = stub.requests("POST", "/" + INDEX + "/_search");
        assertThat(searches).hasSize(2);
        // 0/负数按默认 5；100 截到 rank_window_size=50（ES 要求 size <= rank_window_size）
        assertThat(body(searches.get(0)).path("size").asInt()).isEqualTo(5);
        assertThat(body(searches.get(1)).path("size").asInt()).isEqualTo(50);
        assertThat(body(searches.get(0)).path("retriever").path("rrf").path("rank_window_size").asInt())
                .isEqualTo(50);
    }

    @Test
    void ES_超时_报秒数与阶段() {
        EsSearchIndex idx = index("ik_max_word", 1);
        stub.respond(indexExistsSearch(req -> {
            Thread.sleep(1500);
            return new StubServer.Response(200, searchResponse(1, List.of(hit("10:0", 0.5))));
        }));

        Throwable thrown = catchThrowable(() -> idx.hybridSearch(
                new SearchRequest("深蹲", QUERY_VECTOR, null, null, 5, false)));

        assertThat(thrown).isInstanceOf(SearchException.class)
                .hasMessageContaining("原生 RRF 检索")
                .hasMessageContaining("超时")
                .hasMessageContaining("1 秒");
        assertThat(((SearchException) thrown).status()).isZero();
    }

    @Test
    void 连不上_ES_时给出地址与中文原因() throws IOException {
        StubServer dead = new StubServer();
        String deadUrl = dead.baseUrl();
        dead.close();
        EsSearchIndex idx = new EsSearchIndex(json, deadUrl, INDEX, "ik_max_word", 2, DIM);

        Throwable thrown = catchThrowable(() -> idx.hybridSearch(
                new SearchRequest("深蹲", null, null, null, 5, false)));

        assertThat(thrown).isInstanceOf(SearchException.class)
                .hasMessageContaining("连不上 Elasticsearch")
                .hasMessageContaining(deadUrl)
                .hasMessageContaining("change.rag.es.uri");
        assertThat(((SearchException) thrown).status()).isZero();
    }
}
