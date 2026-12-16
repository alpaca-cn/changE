package com.change.rag;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 基于 Elasticsearch 的 {@link SearchIndex} 实现：raw JSON + JDK {@link HttpClient} 手写。
 *
 * <h2>为什么不引 Elasticsearch 客户端 / Spring Data Elasticsearch</h2>
 *
 * 我们只用到 mapping、_bulk、_delete_by_query、_search 四个接口，全是短 JSON。手写的收益：
 * <ul>
 *   <li>不背一整套客户端依赖与版本兼容（ES 客户端 8.x 的传输层还带自己的 Jackson 版本）；</li>
 *   <li><b>原生 RRF retriever 是 8.15 才有的新 API</b>，老客户端 DSL 未必跟得上；raw JSON
 *       反而最贴近官方文档；</li>
 *   <li>ES 8.10（没有 retriever）与 8.15 的差异可以在这一层显式处理（见下）。</li>
 * </ul>
 *
 * <h2>原生 RRF 与回退：为什么两套都要有</h2>
 *
 * 生产/验证环境是 ES 8.15.0：retriever 框架在 8.14 引入、8.16 GA，8.15 已支持
 * {@code retriever.rrf}（8.15.0 release notes 里的 "Add retriever to the Search API"），
 * 可以在**一次** {@code _search} 里用 {@code standard}(BM25) + {@code knn} 两个子检索器
 * 做 RRF 融合。但开发机可能是 8.10.4：没有 retriever 框架，发过去会得到 HTTP 400
 * （{@code Unknown key for a START_OBJECT in [retriever]}）。
 *
 * <p>所以策略是：<b>先试原生；收到 400 就记住「这版 ES 不支持 retriever」，改走
 * BM25 + kNN 两次查询、在 Java 里按同一个 RRF 公式 {@code 1/(60+rank)} 融合，后续请求
 * 直接走回退</b>。回退路径的结果质量与原生一致（两路都跑了、公式相同），只是多一次
 * 往返，因此不算 degraded（degraded 只表示向量那一路没跑）。
 *
 * <p>为什么任何 400 都触发回退而不只认「Unknown key ... retriever」：不同 ES 版本对
 * 不认识的参数、或对 filter 摆放位置的报错措辞不同；把 400 一律当「原生请求形状不被
 * 接受」去回退，最坏情况是回退请求也失败（那时会抛带原文的 SearchException），而不会
 * 把可用性卡死。粘性标志是 {@code volatile}：一旦确认不支持，不值得每个请求都白跑一次
 * 注定 400 的原生请求。
 *
 * <h2>原生 RRF 请求形状（ES 8.15）</h2>
 * <pre>{@code
 * {
 *   "retriever": {
 *     "rrf": {
 *       "retrievers": [
 *         { "standard": { "query": { "match": { "content": "..." } }, "filter": {...} } },
 *         { "knn": { "field": "embedding", "query_vector": [...], "k": 50,
 *                    "num_candidates": 100, "filter": {...} } }
 *       ],
 *       "rank_constant": 60,
 *       "rank_window_size": 50
 *     }
 *   },
 *   "size": topK,
 *   "_source": ["chunkId", "documentId", "libraryId", "chunkIndex", "heading", "content"]
 * }
 * }</pre>
 *
 * <p>形状依据（核对自 Elastic 官方文档，2025 年当前版与 8.15 分支文档一致的部分）：
 * <ul>
 *   <li>{@code retriever.rrf.retrievers} 是**数组**，每个元素是「包装格式」的单键对象
 *       {@code {"standard": {...}}} / {@code {"knn": {...}}}（官方 RRF retriever 文档与
 *       Retrievers 示例均如此）。</li>
 *   <li>{@code rank_constant} 默认 60、{@code rank_window_size} 默认 10；官方文档明确
 *       {@code rank_window_size} 必须 &gt;= 顶层 {@code size}，所以 topK 上限取 50，
 *       与 {@code rank_window_size} 对齐（见 {@link #MAX_TOP_K}）。</li>
 *   <li><b>filter 放在两个子检索器上</b>，而不是 rrf 顶层：8.15 的 standard retriever
 *       文档列了 {@code filter}（"query object or list of query objects"），kNN retriever
 *       的 {@code filter} 从 8.x 起就是 kNN 检索的标准参数；而 RRF retriever 顶层的
 *       {@code filter} 是更晚版本才出现的写法，8.15.0 不一定认。放在子检索器上两个都确定
 *       支持，且语义清楚（两路都过滤，不是先召回再筛）。</li>
 *   <li>子检索器里的 {@code knn.k} 取 {@code rank_window_size}（50）、
 *       {@code num_candidates=100}：RRF 每个子检索器最多取 window 条参与融合，k 小于
 *       window 会让 kNN 一路白白少一半候选。</li>
 * </ul>
 *
 * <p>过滤条件（用户隔离的关键，必须在 ES 查询里做，不能拿回结果再筛）：
 * <ul>
 *   <li>{@code userId != null}：{@code bool.should[ term userId, term visibility=PUBLIC ]}
 *       + {@code minimum_should_match=1}，即「我的」或「公开的」；</li>
 *   <li>{@code libraryId != null}：{@code term libraryId}；</li>
 *   <li>两者同时存在时合成一个 bool：{@code filter:[term libraryId]} + 上面的 should 条件
 *       （bool 里 filter 与 should+minimum_should_match 是 AND 关系）；</li>
 *   <li>管理员（{@code userId == null}）不加用户条件；两者都 null 时不带 filter 字段。</li>
 * </ul>
 *
 * <h2>mapping 与中文分词</h2>
 *
 * mapping 按 {@code docs/接口文档.md} 7.1，另加 {@code heading}（text）：标题不进 content，
 * 但需要原样回给前端展示。{@code content} 用 {@code ik_max_word}；如果 ES 没装 IK 插件，
 * 建索引会 400（{@code analyzer [ik_max_word] has not been configured}），此时**自动降级为
 * {@code standard} 并记住**，保证没有插件的环境也能建库/检索（代价是中文 BM25 基本失效，
 * 只剩向量一路，日志/注释里写明）。{@code embedding} 的 dims 复用
 * {@code change.rag.embedding.dimensions}，避免「向量维度配置改了、mapping 还写死 1024」
 * 这种索引期才炸的错配。
 *
 * <h2>写路径的失败语义</h2>
 *
 * {@link #replaceDocumentChunks} 是「先按 documentId 删旧，再 _bulk 写新」。ES 没有跨请求
 * 事务，中间失败会留下空/半成品索引——由调用方（{@code DocumentProcessor}）标 FAILED 并
 * 调 {@link #deleteDocument} 清理，重试时整体重来。个人知识库场景不值得为原子切换引入
 * alias/版本号那套复杂度。<b>_bulk 的 HTTP 200 不等于成功</b>：必须检查响应里的
 * {@code errors} 与逐条 {@code items[].index.error}，否则 ES 会「静默丢块」而文档状态
 * 却变成 READY。
 *
 * <h2>构造器不连网</h2>
 *
 * Spring 测试上下文会在没有 ES 的环境里实例化本类：构造器只保存配置、创建 {@link HttpClient}，
 * 第一次真正访问 ES 时才发请求（{@link #ensureIndex()} 懒创建索引）。
 */
@Component
public class EsSearchIndex implements SearchIndex {

    private static final Logger log = LoggerFactory.getLogger(EsSearchIndex.class);

    /** RRF 公式里的 rank_constant。ES 默认值就是 60；与原生 RRF 保持同一常量。 */
    static final int RANK_CONSTANT = 60;

    /**
     * RRF 每个子检索器参与融合的窗口大小。也是 topK 的上限——ES 要求
     * {@code rank_window_size >= 顶层 size}，topK 超过 50 会被截到 50。
     */
    static final int RANK_WINDOW_SIZE = 50;

    /** kNN 的候选集大小。100 个候选里取前 50 与 BM25 融合，足够个人知识库规模。 */
    static final int KNN_NUM_CANDIDATES = 100;

    /** topK 不合法（&lt;=0）时的兜底值，与接口文档默认值一致。 */
    static final int DEFAULT_TOP_K = 5;

    /** topK 上限，必须等于 {@link #RANK_WINDOW_SIZE}。 */
    static final int MAX_TOP_K = RANK_WINDOW_SIZE;

    /** 检索只需要这些字段；不带 embedding，避免把 1024 维向量白白从 ES 传回来。 */
    private static final List<String> SOURCE_FIELDS =
            List.of("chunkId", "documentId", "libraryId", "chunkIndex", "heading", "content");

    private static final String DEFAULT_URI = "http://127.0.0.1:9200";
    private static final String DEFAULT_INDEX = "knowledge_chunks";
    private static final String DEFAULT_ANALYZER = "ik_max_word";
    private static final int DEFAULT_DIMENSIONS = 1024;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_ERROR_SNIPPET = 300;

    private final ObjectMapper json;
    private final HttpClient http;
    private final String baseUri;
    private final String index;
    private final int embeddingDimensions;
    private final Duration timeout;

    /** 建索引成功（或确认已存在）后置 true；之后不再 HEAD/PUT。 */
    private volatile boolean indexReady;

    /** 实际使用的分词器：IK 不可用时降级为 standard 并记住。 */
    private volatile String effectiveAnalyzer;

    /** 当前 ES 是否已被确认不支持原生 retriever（8.10 等）；true 后直接走应用侧 RRF 回退。 */
    private volatile boolean retrieverUnsupported;

    private final Object indexLock = new Object();

    public EsSearchIndex(
            ObjectMapper json,
            @Value("${change.rag.es.uri:http://127.0.0.1:9200}") String uri,
            @Value("${change.rag.es.index:knowledge_chunks}") String index,
            @Value("${change.rag.es.analyzer:ik_max_word}") String analyzer,
            @Value("${change.rag.es.timeout-seconds:15}") int timeoutSeconds,
            @Value("${change.rag.embedding.dimensions:1024}") int embeddingDimensions) {
        this.json = json;
        this.baseUri = uri == null || uri.isBlank() ? DEFAULT_URI : trimTrailingSlash(uri);
        this.index = index == null || index.isBlank() ? DEFAULT_INDEX : index.trim();
        String configuredAnalyzer = analyzer == null || analyzer.isBlank() ? DEFAULT_ANALYZER : analyzer.trim();
        this.effectiveAnalyzer = configuredAnalyzer;
        this.embeddingDimensions = embeddingDimensions > 0 ? embeddingDimensions : DEFAULT_DIMENSIONS;
        this.timeout = Duration.ofSeconds(Math.max(1, timeoutSeconds));
        // 仅创建客户端，不建立任何连接（构造期不连 ES，Spring 测试上下文才起得来）
        this.http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
    }

    // ───────────────────────────── 索引生命周期 ─────────────────────────────

    /**
     * 懒创建索引：HEAD 存在就过；404 才 PUT mapping。
     *
     * <p>双检锁 + {@code volatile indexReady}：并发请求（首篇文档处理与首次检索同时到）只
     * 建一次索引；HEAD 404 后 PUT 撞上另一实例/线程刚建好的索引会得到 400
     * {@code resource_already_exists_exception}，当作已存在处理（不算失败）。
     */
    private void ensureIndex() {
        if (indexReady) {
            return;
        }
        synchronized (indexLock) {
            if (indexReady) {
                return;
            }
            HttpRequest head = HttpRequest.newBuilder(URI.create(baseUri + "/" + index))
                    .timeout(timeout)
                    .header("Accept", "application/json")
                    .method("HEAD", HttpRequest.BodyPublishers.noBody())
                    .build();
            HttpResponse<String> headRes = execute(head, "检查索引");
            if (headRes.statusCode() == 200) {
                indexReady = true;
                return;
            }
            if (headRes.statusCode() != 404) {
                throw httpError("检查索引", headRes.statusCode(), headRes.body());
            }
            createIndex();
            indexReady = true;
        }
    }

    private void createIndex() {
        HttpResponse<String> res = execute(
                jsonRequest("PUT", "/" + index, mappingJson(effectiveAnalyzer)), "创建索引");
        if (res.statusCode() == 200 || res.statusCode() == 201) {
            return;
        }
        if (res.statusCode() == 400) {
            String raw = res.body() == null ? "" : res.body();
            if (isIndexAlreadyExists(raw)) {
                // 并发建索引：别的实例/线程先建好了。映射可能不是我们写的那份，但不该因此失败
                log.info("索引 {} 已被其它请求创建（resource_already_exists），直接复用", index);
                return;
            }
            if (!"standard".equalsIgnoreCase(effectiveAnalyzer) && looksLikeAnalyzerRejection(raw)) {
                // IK 插件没装：降级 standard 并记住，保证无插件环境也能建库（中文 BM25 会失效）
                log.warn("ES 不支持分词器 {}（多半是没装 IK 插件），索引 {} 改用 standard 分析器。"
                        + "中文 BM25 检索效果会明显下降，建议生产安装 IK 插件。ES 原文：{}",
                        effectiveAnalyzer, index, snippet(raw));
                effectiveAnalyzer = "standard";
                HttpResponse<String> retry = execute(
                        jsonRequest("PUT", "/" + index, mappingJson("standard")), "创建索引（standard 回退）");
                if (retry.statusCode() == 200 || retry.statusCode() == 201) {
                    return;
                }
                if (retry.statusCode() == 400 && isIndexAlreadyExists(retry.body())) {
                    return;
                }
                throw httpError("创建索引（standard 回退）", retry.statusCode(), retry.body());
            }
        }
        throw httpError("创建索引", res.statusCode(), res.body());
    }

    /** 建索引的 mapping：docs/接口文档.md 7.1 + heading。 */
    private String mappingJson(String analyzer) {
        ObjectNode root = json.createObjectNode();
        ObjectNode properties = root.putObject("mappings").putObject("properties");
        properties.putObject("chunkId").put("type", "keyword");
        properties.putObject("documentId").put("type", "long");
        properties.putObject("libraryId").put("type", "long");
        properties.putObject("userId").put("type", "long");
        properties.putObject("visibility").put("type", "keyword");
        properties.putObject("chunkIndex").put("type", "integer");
        properties.putObject("heading").put("type", "text");
        ObjectNode content = properties.putObject("content");
        content.put("type", "text");
        content.put("analyzer", analyzer);
        ObjectNode embedding = properties.putObject("embedding");
        embedding.put("type", "dense_vector");
        embedding.put("dims", embeddingDimensions);
        embedding.put("index", true);
        embedding.put("similarity", "cosine");
        properties.putObject("embeddingModel").put("type", "keyword");
        properties.putObject("createdAt").put("type", "date");
        return toJson(root);
    }

    /**
     * 判断 400 是不是「分词器不可用」。ES 的措辞随版本/插件略有不同，常见：
     * {@code analyzer [ik_max_word] has not been configured}、
     * {@code analyzer [ik_max_word] not found} / {@code failed to find analyzer}。
     * 必须同时提到 analyzer 且是「不存在/没配置」类原因，避免把 mapping 里其它 400 误判。
     */
    private boolean looksLikeAnalyzerRejection(String raw) {
        String lower = raw.toLowerCase(Locale.ROOT);
        boolean mentionsAnalyzer = lower.contains("analyzer")
                || lower.contains(effectiveAnalyzer.toLowerCase(Locale.ROOT));
        boolean explainsMissing = lower.contains("not been configured")
                || lower.contains("not found")
                || lower.contains("unknown")
                || lower.contains("failed to find")
                || lower.contains("no analyzer")
                || lower.contains("failed to parse mapping");
        return mentionsAnalyzer && explainsMissing;
    }

    // ───────────────────────────── 写入 / 删除 ─────────────────────────────

    @Override
    public void replaceDocumentChunks(long documentId, List<IndexChunk> chunks) {
        List<IndexChunk> safe = chunks == null ? List.of() : chunks;
        validateChunks(documentId, safe);
        ensureIndex();
        // 先删旧再写新：重处理同一文档时不会留下上一版的孤儿块。中间失败由调用方标 FAILED
        // 并调 deleteDocument 清理（见类注释「写路径的失败语义」）
        deleteByDocumentId(documentId, "清理旧索引");
        if (safe.isEmpty()) {
            return;
        }

        // NDJSON：每个 chunk 两行 —— 动作行 + 文档行；末尾必须有换行
        StringBuilder ndjson = new StringBuilder(safe.size() * 256);
        for (IndexChunk chunk : safe) {
            ObjectNode action = json.createObjectNode();
            action.putObject("index").put("_id", chunk.chunkId());
            ndjson.append(toJson(action)).append('\n');
            ndjson.append(toJson(toSource(chunk))).append('\n');
        }

        HttpRequest request = HttpRequest.newBuilder(
                        URI.create(baseUri + "/" + index + "/_bulk?refresh=true"))
                .timeout(timeout)
                .header("Content-Type", "application/x-ndjson")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(ndjson.toString(), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> res = execute(request, "批量写入索引");
        if (res.statusCode() / 100 != 2) {
            throw httpError("批量写入索引", res.statusCode(), res.body());
        }
        checkBulkErrors(res.body());
    }

    @Override
    public void deleteDocument(long documentId) {
        // 不 ensureIndex：删一个从未成功索引过的文档时索引可能根本不存在，_delete_by_query
        // 会 404 index_not_found —— 那等于「没有旧数据可删」，按幂等成功处理
        deleteByDocumentId(documentId, "删除文档索引");
    }

    /** 入参自检：在发任何 HTTP 之前把调用方错误（id 错位、向量缺失/维度不符）挡下来。 */
    private void validateChunks(long documentId, List<IndexChunk> chunks) {
        for (int i = 0; i < chunks.size(); i++) {
            IndexChunk c = chunks.get(i);
            if (c == null) {
                throw new IllegalArgumentException("待写入索引的 chunk 不能为空（第 " + (i + 1) + " 条）");
            }
            if (c.documentId() != documentId) {
                throw new IllegalArgumentException("第 " + (i + 1) + " 个 chunk 的 documentId="
                        + c.documentId() + " 与参数 documentId=" + documentId + " 不一致");
            }
            if (c.chunkId() == null || c.chunkId().isBlank()) {
                throw new IllegalArgumentException("第 " + (i + 1) + " 个 chunk 缺少 chunkId");
            }
            if (c.embedding() == null) {
                throw new IllegalArgumentException("chunk " + c.chunkId() + " 缺少 embedding，无法写入向量索引");
            }
            if (c.embedding().length != embeddingDimensions) {
                throw new IllegalArgumentException("chunk " + c.chunkId() + " 的向量维度为 "
                        + c.embedding().length + "，与索引维度 " + embeddingDimensions
                        + " 不一致（检查 change.rag.embedding.dimensions）");
            }
            for (float v : c.embedding()) {
                if (!Float.isFinite(v)) {
                    // NaN/Infinity 序列化进 JSON 会让 ES 直接报解析错误；提前给出带 chunkId 的清楚错误
                    throw new IllegalArgumentException("chunk " + c.chunkId() + " 的向量包含 NaN/Infinity，无法写入索引");
                }
            }
        }
    }

    /** 把 {@link IndexChunk} 转成 ES 文档源（字段与 mapping 一一对应）。 */
    private ObjectNode toSource(IndexChunk c) {
        ObjectNode doc = json.createObjectNode();
        doc.put("chunkId", c.chunkId());
        doc.put("documentId", c.documentId());
        doc.put("libraryId", c.libraryId());
        doc.put("userId", c.userId());
        doc.put("visibility", c.visibility());
        doc.put("chunkIndex", c.chunkIndex());
        if (c.heading() == null) {
            doc.putNull("heading");
        } else {
            doc.put("heading", c.heading());
        }
        doc.put("content", c.content());
        ArrayNode vector = doc.putArray("embedding");
        for (float v : c.embedding()) {
            vector.add(v);
        }
        doc.put("embeddingModel", c.embeddingModel());
        // createdAt 是 ISO-8601 字符串（LocalDateTime.toString() 的输出可被 ES date 解析，无时区按 UTC）
        if (c.createdAt() == null) {
            doc.putNull("createdAt");
        } else {
            doc.put("createdAt", c.createdAt());
        }
        return doc;
    }

    /** 按 documentId 删旧块（term 查 long 字段）。索引不存在时视为没有旧数据。 */
    private void deleteByDocumentId(long documentId, String what) {
        ObjectNode body = json.createObjectNode();
        body.putObject("query").putObject("term").put("documentId", documentId);
        HttpResponse<String> res = execute(
                jsonRequest("POST", "/" + index + "/_delete_by_query?refresh=true", toJson(body)), what);
        if (res.statusCode() == 404 && isIndexNotFound(res.body())) {
            return;
        }
        if (res.statusCode() / 100 != 2) {
            throw httpError(what, res.statusCode(), res.body());
        }
        checkDeleteByQueryFailures(res.body(), what);
    }

    /**
     * 检查 `_bulk` 的逐条结果。HTTP 200 只代表请求被接收；某条 mapping/维度错误时 ES 会返回
     * {@code errors: true} 且该条 {@code items[].index.error} 有原因，其余条可能已写入。
     * 这里必须抛错（而不是看 HTTP 状态），否则调用方会把「丢了一半块」的文档标成 READY。
     */
    private void checkBulkErrors(String responseBody) {
        JsonNode root = parseJsonObject(responseBody, "批量写入索引");
        if (!root.path("errors").asBoolean(false)) {
            return;
        }
        JsonNode items = root.path("items");
        int failed = 0;
        String firstReason = null;
        if (items.isArray()) {
            for (JsonNode item : items) {
                JsonNode op = item.path("index");
                if (!op.isObject()) {
                    // 兼容其它动作名（理论上只用 index）；取 item 里的第一个对象
                    op = item.isObject() && item.elements().hasNext()
                            ? item.elements().next() : json.createObjectNode();
                }
                JsonNode error = op.path("error");
                if (error.isObject()) {
                    failed++;
                    if (firstReason == null) {
                        String reason = error.path("reason").asText(error.toString());
                        firstReason = "chunkId=" + op.path("_id").asText("?")
                                + "，status=" + op.path("status").asInt(-1) + "，原因：" + reason;
                    }
                }
            }
        }
        String detail = firstReason != null
                ? "首个失败：" + firstReason
                : "ES 未给出逐条原因，原文：" + snippet(responseBody);
        throw new SearchException("ES 批量写入索引失败：" + (failed > 0 ? failed + " 条" : "存在")
                + "写入失败（HTTP 200 但 errors=true）。" + detail, 0);
    }

    /** 检查 _delete_by_query 的分片级失败（HTTP 200 但 failures 非空）。 */
    private void checkDeleteByQueryFailures(String responseBody, String what) {
        if (responseBody == null || responseBody.isBlank()) {
            return;
        }
        JsonNode root = parseJsonObject(responseBody, what);
        JsonNode failures = root.path("failures");
        if (failures.isArray() && !failures.isEmpty()) {
            throw new SearchException("ES " + what + "失败：_delete_by_query 有 " + failures.size()
                    + " 个分片失败，首个原因：" + snippet(failures.get(0).toString()), 0);
        }
    }

    // ───────────────────────────── 混合检索 ─────────────────────────────

    @Override
    public SearchResult hybridSearch(SearchRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("检索请求不能为空");
        }
        String query = request.query() == null ? "" : request.query().trim();
        if (query.isEmpty()) {
            throw new IllegalArgumentException("检索词不能为空");
        }
        float[] queryEmbedding = request.queryEmbedding();
        if (queryEmbedding != null && queryEmbedding.length != embeddingDimensions) {
            throw new SearchException("查询向量维度为 " + queryEmbedding.length
                    + "，与索引维度 " + embeddingDimensions
                    + " 不一致（检查 change.rag.embedding.dimensions 与 embedding 模型是否匹配）。", 0);
        }
        int topK = normalizeTopK(request.topK());
        long startedNanos = System.nanoTime();
        ensureIndex();

        if (queryEmbedding == null) {
            // 只跑 BM25：向量一路不可用（HybridSearchService 在 embedding 失败时传 null）
            return bm25Only(request, query, topK, startedNanos);
        }
        if (!retrieverUnsupported) {
            SearchResult nativeResult = nativeRrf(request, query, queryEmbedding, topK, startedNanos);
            if (nativeResult != null) {
                return nativeResult;
            }
            // nativeRrf 返回 null 表示「当前 ES 不支持 retriever，400 已触发回退并置位」
        }
        return fallbackRrf(request, query, queryEmbedding, topK, startedNanos);
    }

    /**
     * 原生 RRF 路径。返回 null 表示收到 400（当前 ES 不支持 retriever），调用方走回退。
     */
    private SearchResult nativeRrf(SearchRequest request, String query, float[] queryEmbedding,
                                   int topK, long startedNanos) {
        ObjectNode body = nativeRrfBody(request, query, queryEmbedding, topK);
        HttpResponse<String> res = execute(searchRequest(body), "原生 RRF 检索");
        if (res.statusCode() == 400) {
            // 8.10 等老版本不认识 retriever：记住并回退。只打一次 warn（粘性标志），不刷屏
            retrieverUnsupported = true;
            log.warn("当前 ES 不支持原生 RRF retriever（HTTP 400），后续检索改用 BM25 + kNN 两次查询 + "
                    + "应用侧 RRF 融合。ES 原文：{}", snippet(res.body()));
            return null;
        }
        if (res.statusCode() / 100 != 2) {
            throw httpError("原生 RRF 检索", res.statusCode(), res.body());
        }

        RouteResult nativeResult = parseSearchResponse(res.body(), "原生 RRF 检索");
        List<SearchHit> hits = new ArrayList<>(nativeResult.hits().size());
        for (RawHit r : nativeResult.hits()) {
            hits.add(new SearchHit(r.chunkId(), r.documentId(), r.libraryId(), r.chunkIndex(),
                    r.heading(), r.content(), r.score(), null, null));
        }

        if (request.debugRanks() && !hits.isEmpty()) {
            // 原生 RRF 只回融合后的总分，不回传每条在各路的排名；调试模式下补跑两路原始查询，
            // 把「第 1 名来自 BM25、第 2 名来自 kNN」这类信息填回去。多两次往返，只在调试时付
            RouteResult bm25 = runSearch(bm25Body(request, query, RANK_WINDOW_SIZE), "BM25 调试排名检索");
            RouteResult knn = runSearch(knnBody(request, queryEmbedding, RANK_WINDOW_SIZE), "kNN 调试排名检索");
            Map<String, Integer> bm25Ranks = ranksOf(bm25.hits());
            Map<String, Integer> knnRanks = ranksOf(knn.hits());
            List<SearchHit> enriched = new ArrayList<>(hits.size());
            for (SearchHit h : hits) {
                enriched.add(new SearchHit(h.chunkId(), h.documentId(), h.libraryId(), h.chunkIndex(),
                        h.heading(), h.content(), h.score(),
                        bm25Ranks.get(h.chunkId()), knnRanks.get(h.chunkId())));
            }
            hits = enriched;
        }

        long tookMs = nativeResult.took() != null ? nativeResult.took() : elapsedMs(startedNanos);
        return new SearchResult(hits, tookMs, false);
    }

    /** 回退路径：BM25 与 kNN 各查一次（各自的 window=50），Java 侧用同一 RRF 公式融合。 */
    private SearchResult fallbackRrf(SearchRequest request, String query, float[] queryEmbedding,
                                     int topK, long startedNanos) {
        RouteResult bm25 = runSearch(bm25Body(request, query, RANK_WINDOW_SIZE), "BM25 检索");
        RouteResult knn = runSearch(knnBody(request, queryEmbedding, RANK_WINDOW_SIZE), "kNN 检索");
        List<SearchHit> fused = fuse(bm25.hits(), knn.hits(), topK);
        // ES 没给 took（或只给了一路）时退回实际耗时
        long tookMs = bm25.took() != null && knn.took() != null
                ? bm25.took() + knn.took()
                : elapsedMs(startedNanos);
        return new SearchResult(fused, tookMs, false);
    }

    /**
     * 纯 BM25 路径（{@code queryEmbedding == null}）：只查一路，返回 degraded=true。
     * score 统一成「单路 RRF」{@code 1/(60+rank)}，保证与两路结果的 score 量纲一致；
     * knnRank 恒为 null，bm25Rank 就是这一路的排名（顺手可得，无论 debugRanks 与否都填）。
     */
    private SearchResult bm25Only(SearchRequest request, String query, int topK, long startedNanos) {
        RouteResult bm25 = runSearch(bm25Body(request, query, RANK_WINDOW_SIZE), "BM25 检索");
        List<SearchHit> hits = new ArrayList<>();
        int limit = Math.min(topK, bm25.hits().size());
        for (int i = 0; i < limit; i++) {
            RawHit r = bm25.hits().get(i);
            int rank = i + 1;
            hits.add(new SearchHit(r.chunkId(), r.documentId(), r.libraryId(), r.chunkIndex(),
                    r.heading(), r.content(), 1.0 / (RANK_CONSTANT + rank), rank, null));
        }
        long tookMs = bm25.took() != null ? bm25.took() : elapsedMs(startedNanos);
        return new SearchResult(hits, tookMs, true);
    }

    /**
     * Java 侧 RRF 融合：{@code score = Σ 1/(rank_constant + rank)}，rank 从 1 开始。
     *
     * <p>只认排名不认原始分：BM25 的分数与余弦相似度量纲完全不同，加权求和要调参且不稳；
     * RRF 天然免疫这个差异（与 ES 原生 RRF 的公式一致）。
     *
     * <p>同分时的确定性排序：先看 bm25Rank（更靠前/有 BM25 命中的优先，null 最后），再看
     * knnRank，最后按 chunkId 字典序。没有这层 tie-break 时同分文档的顺序取决于哈希/遍历
     * 顺序，测试会闪、用户体验也不稳定。
     */
    private List<SearchHit> fuse(List<RawHit> bm25Hits, List<RawHit> knnHits, int topK) {
        Map<String, FusedHit> merged = new LinkedHashMap<>();
        for (int i = 0; i < bm25Hits.size(); i++) {
            RawHit r = bm25Hits.get(i);
            FusedHit f = merged.computeIfAbsent(r.chunkId(), k -> new FusedHit(r));
            if (f.bm25Rank == null) {
                f.bm25Rank = i + 1;
            }
        }
        for (int i = 0; i < knnHits.size(); i++) {
            RawHit r = knnHits.get(i);
            FusedHit f = merged.computeIfAbsent(r.chunkId(), k -> new FusedHit(r));
            if (f.knnRank == null) {
                f.knnRank = i + 1;
            }
        }
        List<FusedHit> ordered = new ArrayList<>(merged.values());
        for (FusedHit f : ordered) {
            f.score = (f.bm25Rank == null ? 0.0 : 1.0 / (RANK_CONSTANT + f.bm25Rank))
                    + (f.knnRank == null ? 0.0 : 1.0 / (RANK_CONSTANT + f.knnRank));
        }
        ordered.sort(Comparator
                .comparingDouble((FusedHit f) -> f.score).reversed()
                .thenComparingInt(f -> f.bm25Rank == null ? Integer.MAX_VALUE : f.bm25Rank)
                .thenComparingInt(f -> f.knnRank == null ? Integer.MAX_VALUE : f.knnRank)
                .thenComparing(FusedHit::chunkId));
        List<SearchHit> out = new ArrayList<>(Math.min(topK, ordered.size()));
        for (int i = 0; i < ordered.size() && i < topK; i++) {
            FusedHit f = ordered.get(i);
            out.add(new SearchHit(f.raw.chunkId(), f.raw.documentId(), f.raw.libraryId(),
                    f.raw.chunkIndex(), f.raw.heading(), f.raw.content(), f.score,
                    f.bm25Rank, f.knnRank));
        }
        return out;
    }

    private static Map<String, Integer> ranksOf(List<RawHit> hits) {
        Map<String, Integer> ranks = new HashMap<>();
        for (int i = 0; i < hits.size(); i++) {
            ranks.putIfAbsent(hits.get(i).chunkId(), i + 1);
        }
        return ranks;
    }

    private static int normalizeTopK(int topK) {
        if (topK <= 0) {
            return DEFAULT_TOP_K;
        }
        return Math.min(topK, MAX_TOP_K);
    }

    // ───────────────────────────── 请求体构造 ─────────────────────────────

    private ObjectNode nativeRrfBody(SearchRequest request, String query, float[] queryEmbedding, int topK) {
        ObjectNode root = json.createObjectNode();
        ObjectNode rrf = root.putObject("retriever").putObject("rrf");
        ArrayNode retrievers = rrf.putArray("retrievers");

        ObjectNode standard = retrievers.addObject().putObject("standard");
        standard.putObject("query").putObject("match").put("content", query);
        ObjectNode filter = buildFilter(request);
        if (filter != null) {
            standard.set("filter", filter);
        }

        ObjectNode knn = retrievers.addObject().putObject("knn");
        knn.put("field", "embedding");
        ArrayNode queryVector = knn.putArray("query_vector");
        for (float v : queryEmbedding) {
            queryVector.add(v);
        }
        // RRF 的子检索器窗口由 rank_window_size 决定；k 小于 window 会让 kNN 少给候选
        knn.put("k", RANK_WINDOW_SIZE);
        knn.put("num_candidates", KNN_NUM_CANDIDATES);
        if (filter != null) {
            // 同一个 filter 对象不能挂到两个父节点上（Jackson 树节点共享会埋隐患），深拷贝一份
            knn.set("filter", filter.deepCopy());
        }

        rrf.put("rank_constant", RANK_CONSTANT);
        rrf.put("rank_window_size", RANK_WINDOW_SIZE);
        root.put("size", topK);
        root.set("_source", sourceFields());
        return root;
    }

    /** 回退/调试用的 BM25 查询：match content + 可选的同一套过滤条件。 */
    private ObjectNode bm25Body(SearchRequest request, String query, int window) {
        ObjectNode root = json.createObjectNode();
        root.put("size", window);
        ObjectNode bool = root.putObject("query").putObject("bool");
        bool.putArray("must").addObject().putObject("match").put("content", query);
        ObjectNode filter = buildFilter(request);
        if (filter != null) {
            bool.putArray("filter").add(filter);
        }
        root.set("_source", sourceFields());
        return root;
    }

    /** 回退/调试用的 kNN 查询：k 与 size 都为 window（50），候选数 100。 */
    private ObjectNode knnBody(SearchRequest request, float[] queryEmbedding, int window) {
        ObjectNode root = json.createObjectNode();
        root.put("size", window);
        ObjectNode knn = root.putObject("knn");
        knn.put("field", "embedding");
        ArrayNode queryVector = knn.putArray("query_vector");
        for (float v : queryEmbedding) {
            queryVector.add(v);
        }
        knn.put("k", window);
        knn.put("num_candidates", Math.max(KNN_NUM_CANDIDATES, window));
        ObjectNode filter = buildFilter(request);
        if (filter != null) {
            knn.set("filter", filter);
        }
        root.set("_source", sourceFields());
        return root;
    }

    /**
     * 用户/库过滤条件。返回 null 表示不需要 filter 字段。
     *
     * <p>形状：
     * <ul>
     *   <li>只有 userId：{@code {"bool":{"should":[term userId, term visibility=PUBLIC],"minimum_should_match":1}}}</li>
     *   <li>只有 libraryId：{@code {"term":{"libraryId": N}}}</li>
     *   <li>两者都有：{@code {"bool":{"filter":[term libraryId],"should":[term userId, term visibility=PUBLIC],"minimum_should_match":1}}}</li>
     * </ul>
     * 这是一个完整的 query 对象，既能直接放在 kNN 的 {@code filter} 上，也能作为
     * standard retriever 的 {@code filter}，还能放进 BM25 bool 的 {@code filter} 数组里——
     * 三条查询路径共用同一份过滤语义，不会出现「回退路径漏了用户隔离」这种事。
     */
    private ObjectNode buildFilter(SearchRequest request) {
        Long userId = request.userId();
        Long libraryId = request.libraryId();
        if (userId == null && libraryId == null) {
            return null;
        }
        ObjectNode filter = json.createObjectNode();
        if (userId == null) {
            filter.putObject("term").put("libraryId", libraryId);
            return filter;
        }
        ObjectNode bool = filter.putObject("bool");
        if (libraryId != null) {
            // bool 里 filter 与 should(minimum_should_match=1) 是 AND：库属于我可见，且（我的 或 公开）
            bool.putArray("filter").addObject().putObject("term").put("libraryId", libraryId);
        }
        ArrayNode should = bool.putArray("should");
        should.addObject().putObject("term").put("userId", userId);
        should.addObject().putObject("term").put("visibility", "PUBLIC");
        bool.put("minimum_should_match", 1);
        return filter;
    }

    private ArrayNode sourceFields() {
        ArrayNode arr = json.createArrayNode();
        for (String field : SOURCE_FIELDS) {
            arr.add(field);
        }
        return arr;
    }

    // ───────────────────────────── 响应解析 ─────────────────────────────

    /** 跑一次普通查询（BM25 / kNN / 调试排名）：校验 HTTP 状态并解析命中与 took。 */
    private RouteResult runSearch(ObjectNode body, String what) {
        HttpResponse<String> res = execute(searchRequest(body), what);
        if (res.statusCode() / 100 != 2) {
            throw httpError(what, res.statusCode(), res.body());
        }
        return parseSearchResponse(res.body(), what);
    }

    private RouteResult parseSearchResponse(String responseBody, String what) {
        JsonNode root = parseJsonObject(responseBody, what);
        JsonNode hitsNode = root.path("hits").path("hits");
        if (!hitsNode.isArray()) {
            throw new SearchException("ES " + what + "返回的响应缺少 hits.hits 数组。原文："
                    + snippet(responseBody), 0);
        }
        List<RawHit> raw = new ArrayList<>(hitsNode.size());
        for (JsonNode hit : hitsNode) {
            JsonNode source = hit.path("_source");
            if (!source.isObject()) {
                // 正常 mapping 不会关 _source；缺了就没法拿到 chunk 正文，与其返回空结果不如报错
                throw new SearchException("ES " + what + "返回的命中缺少 _source，无法读取 chunk 内容。", 0);
            }
            String chunkId = textOrNull(source.get("chunkId"));
            if (chunkId == null || chunkId.isBlank()) {
                chunkId = textOrNull(hit.get("_id"));
            }
            if (chunkId == null || chunkId.isBlank()) {
                throw new SearchException("ES " + what + "返回的命中缺少 chunkId 与 _id。", 0);
            }
            raw.add(new RawHit(
                    chunkId,
                    source.path("documentId").asLong(0L),
                    source.path("libraryId").asLong(0L),
                    source.path("chunkIndex").asInt(0),
                    textOrNull(source.get("heading")),
                    textOrNull(source.get("content")),
                    hit.path("_score").asDouble(0.0)));
        }
        JsonNode tookNode = root.get("took");
        Long took = tookNode != null && tookNode.isNumber() ? tookNode.asLong() : null;
        return new RouteResult(raw, took);
    }

    private JsonNode parseJsonObject(String body, String what) {
        JsonNode root;
        try {
            root = json.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (IOException e) {
            throw new SearchException("ES " + what + "返回的不是合法 JSON。原文：" + snippet(body), 0, e);
        }
        if (root == null || !root.isObject()) {
            throw new SearchException("ES " + what + "返回的不是 JSON 对象。原文：" + snippet(body), 0);
        }
        return root;
    }

    // ───────────────────────────── HTTP 基础设施 ─────────────────────────────

    private HttpRequest searchRequest(ObjectNode body) {
        return jsonRequest("POST", "/" + index + "/_search", toJson(body));
    }

    private HttpRequest jsonRequest(String method, String path, String body) {
        return HttpRequest.newBuilder(URI.create(baseUri + path))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
    }

    private HttpResponse<String> execute(HttpRequest request, String what) {
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (HttpTimeoutException e) {
            throw new SearchException("ES " + what + "超时（超过 " + timeout.toSeconds() + " 秒）："
                    + baseUri + " 没有在限定时间内响应。检查 ES 是否健康，或调大 change.rag.es.timeout-seconds。",
                    0, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SearchException("访问 Elasticsearch（" + what + "）时被中断。", 0, e);
        } catch (IOException e) {
            // 最常见的是 ES 没起 / uri 写错 / 端口不通。把地址带上，否则只能看到一句「失败」
            throw new SearchException("连不上 Elasticsearch（" + baseUri + "）：" + e.getMessage()
                    + "。确认 ES 已启动且 change.rag.es.uri 正确。", 0, e);
        }
    }

    private SearchException httpError(String what, int status, String body) {
        String hint = switch (status) {
            case 401, 403 -> "ES 要求认证或拒绝访问（检查 change.rag.es.uri 与安全配置）。";
            case 404 -> "索引或接口不存在（可能索引被外部删除/重建）。";
            case 429 -> "ES 被限流了，稍后重试。";
            default -> status / 100 == 5 ? "ES 服务端错误，稍后重试。" : "请求被 ES 拒绝。";
        };
        return new SearchException("ES " + what + "失败（HTTP " + status + "）：" + hint
                + " 原文：" + snippet(body), status);
    }

    // ───────────────────────────── 小工具 ─────────────────────────────

    private String toJson(JsonNode node) {
        try {
            return json.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            // 全是 JsonNode 组成的树，序列化不会真的失败；真失败属于编码错误，不静默吞
            throw new IllegalStateException("序列化 ES 请求体失败", e);
        }
    }

    private static String textOrNull(JsonNode node) {
        // 注意 MissingNode 不是 NullNode：字段缺省时 path() 返回 MissingNode，asText() 是空串
        return node == null || node.isNull() || node.isMissingNode() ? null : node.asText();
    }

    private static boolean isIndexNotFound(String body) {
        if (body == null) {
            return false;
        }
        String lower = body.toLowerCase(Locale.ROOT);
        return lower.contains("index_not_found_exception") || lower.contains("no such index");
    }

    private static boolean isIndexAlreadyExists(String body) {
        if (body == null) {
            return false;
        }
        String lower = body.toLowerCase(Locale.ROOT);
        return lower.contains("resource_already_exists_exception") || lower.contains("already exists");
    }

    private static String snippet(String body) {
        String s = body == null ? "" : body.strip();
        return s.length() <= MAX_ERROR_SNIPPET ? s : s.substring(0, MAX_ERROR_SNIPPET) + "…";
    }

    private static long elapsedMs(long startedNanos) {
        return Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
    }

    private static String trimTrailingSlash(String s) {
        String out = s.trim();
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }

    // ───────────────────────────── 内部数据结构 ─────────────────────────────

    /** 从 ES 响应里解析出来的一条原始命中（还没算融合分 / 排名）。 */
    private record RawHit(String chunkId, long documentId, long libraryId, int chunkIndex,
                          String heading, String content, double score) {
    }

    /** 一次 _search 的结果：命中 + ES 的 took（缺失为 null）。 */
    private record RouteResult(List<RawHit> hits, Long took) {
    }

    /** Java 侧 RRF 融合中间态：一条 chunk 的原始信息 + 两路排名 + 融合分。 */
    private static final class FusedHit {
        final RawHit raw;
        Integer bm25Rank;
        Integer knnRank;
        double score;

        FusedHit(RawHit raw) {
            this.raw = raw;
        }

        String chunkId() {
            return raw.chunkId();
        }
    }
}
