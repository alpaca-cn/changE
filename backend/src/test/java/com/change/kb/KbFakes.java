package com.change.kb;

import com.change.kb.storage.ObjectStorage;
import com.change.kb.storage.StorageException;
import com.change.rag.EmbeddingClient;
import com.change.rag.EmbeddingException;
import com.change.rag.IndexChunk;
import com.change.rag.OcrClient;
import com.change.rag.OcrException;
import com.change.rag.SearchHit;
import com.change.rag.SearchIndex;
import com.change.rag.SearchRequest;
import com.change.rag.SearchResult;

import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 知识库测试的外部依赖替身。
 *
 * <p><b>为什么要在外部服务这一层做替身，而不是 mock 掉 Service</b>：
 * 上传 → 合并 → 解析 → 分块 → 向量化 → 写索引 → 检索 这条链路的 bug 基本都出在
 * 「服务之间的约定」上（chunk 的 id、userId 有没有传对、visibility 是库的还是文档的）。
 * 如果 mock 掉中间的 Service，这些约定就全被绕过了，测试照样绿。
 *
 * <p>所以这里只替换**进程外**的东西：对象存储、embedding、OCR、检索索引、异步触发；
 * 数据库、Tika、分块器、各 Service 全部用真的。内存里的 FakeSearchIndex 甚至实现了
 * 与 ES 相同的过滤语义（userId = 我 OR visibility = PUBLIC），于是「双用户隔离」
 * 能在整条链路上被验证到——不只是「SQL 里有没有 where user_id」。
 *
 * <p>这些类是 public 且字段 public 的：测试要直接往里塞数据、读调用记录。
 */
public final class KbFakes {

    private KbFakes() {}

    /** 内存对象存储。compose 会把分片按顺序拼起来，少一片就抛（模拟真实 MinIO 的失败）。 */
    public static class FakeObjectStorage implements ObjectStorage {

        public final Map<String, byte[]> objects = new ConcurrentHashMap<>();
        public final List<String> composeCalls = new CopyOnWriteArrayList<>();
        public final List<String> removedPrefixes = new CopyOnWriteArrayList<>();
        public final List<String> removedObjects = new CopyOnWriteArrayList<>();
        public final List<String> presignCalls = new CopyOnWriteArrayList<>();
        /** 调用顺序记录（ensureBucket / presign:key / …），用来钉「先建桶再签 URL」。 */
        public final List<String> calls = new CopyOnWriteArrayList<>();

        public volatile RuntimeException ensureBucketFailure;
        public volatile RuntimeException presignFailure;
        public volatile RuntimeException composeFailure;
        public volatile int ensureBucketCount;

        @Override
        public void ensureBucket() {
            calls.add("ensureBucket");
            if (ensureBucketFailure != null) {
                throw ensureBucketFailure;
            }
            ensureBucketCount++;
        }

        @Override
        public String presignedPutUrl(String objectKey, Duration expiry) {
            if (presignFailure != null) {
                throw presignFailure;
            }
            calls.add("presign:" + objectKey);
            presignCalls.add(objectKey);
            // 形状与真实 URL 一致：/{bucket}/{key}?X-Amz-Signature=...&X-Amz-Expires=...
            return "https://minio.test/change-kb/" + objectKey
                    + "?X-Amz-Signature=fake&X-Amz-Expires=" + expiry.toSeconds();
        }

        @Override
        public void compose(List<String> partKeys, String destKey) {
            composeCalls.add(destKey);
            if (composeFailure != null) {
                throw composeFailure;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (String key : partKeys) {
                byte[] part = objects.get(key);
                if (part == null) {
                    throw new StorageException("缺少分片 " + key + "（可能没有全部上传完）");
                }
                out.writeBytes(part);
            }
            objects.put(destKey, out.toByteArray());
        }

        @Override
        public byte[] read(String objectKey) {
            byte[] data = objects.get(objectKey);
            if (data == null) {
                throw new StorageException("读取文件失败（可能上传未完成）");
            }
            return data;
        }

        @Override
        public void remove(String objectKey) {
            removedObjects.add(objectKey);
            objects.remove(objectKey);
        }

        @Override
        public void removePrefix(String prefix) {
            removedPrefixes.add(prefix);
            objects.keySet().removeIf(k -> k.startsWith(prefix));
        }

        /** 把一份完整文件按分片大小切好放进「已上传」状态，模拟浏览器直传完成。 */
        public void putParts(String objectKey, int partCount, byte[] whole) {
            int size = whole.length;
            int base = Math.max(1, (size + partCount - 1) / partCount);
            for (int i = 0; i < partCount; i++) {
                int from = Math.min(size, i * base);
                int to = Math.min(size, from + base);
                byte[] part = new byte[to - from];
                System.arraycopy(whole, from, part, 0, part.length);
                objects.put(KbUploadService.partKey(objectKey, i + 1), part);
            }
        }

        public void reset() {
            objects.clear();
            composeCalls.clear();
            removedPrefixes.clear();
            removedObjects.clear();
            presignCalls.clear();
            calls.clear();
            ensureBucketFailure = null;
            presignFailure = null;
            composeFailure = null;
            ensureBucketCount = 0;
        }
    }

    /** 记录触发，不真的异步跑（流水线由测试直接调 {@code processor.process}）。 */
    public static class FakeTrigger implements DocumentProcessingTrigger {
        public final List<Long> triggered = new CopyOnWriteArrayList<>();
        public volatile RuntimeException failure;

        @Override
        public void trigger(long documentId) {
            if (failure != null) {
                throw failure;
            }
            triggered.add(documentId);
        }

        public void reset() {
            triggered.clear();
            failure = null;
        }
    }

    /** 假 embedding：返回固定 1024 维向量；可以注入失败模拟「DashScope 挂了/没配 key」。 */
    public static class FakeEmbeddings implements EmbeddingClient {
        public final List<String> inputs = new CopyOnWriteArrayList<>();
        public volatile RuntimeException failure;

        @Override
        public float[] embed(String text) {
            if (failure != null) {
                throw failure;
            }
            inputs.add(text);
            return vector(text);
        }

        @Override
        public List<float[]> embedAll(List<String> texts) {
            if (failure != null) {
                throw failure;
            }
            inputs.addAll(texts);
            List<float[]> out = new ArrayList<>(texts.size());
            for (String t : texts) {
                out.add(vector(t));
            }
            return out;
        }

        @Override
        public String model() {
            return "fake-embedding";
        }

        private static float[] vector(String text) {
            float[] v = new float[1024];
            v[0] = text == null ? 0 : text.length();
            v[1] = 1f;
            return v;
        }

        public void reset() {
            inputs.clear();
            failure = null;
        }
    }

    /** 假 OCR：可配「是否配置」、返回文本或失败。 */
    public static class FakeOcr implements OcrClient {
        public volatile boolean configured = true;
        public volatile String text = "识别出的文字";
        public volatile RuntimeException failure;
        public final List<String> contentTypes = new CopyOnWriteArrayList<>();

        @Override
        public String extractText(byte[] imageBytes, String contentType) {
            if (!configured) {
                throw new OcrException("未配置 OCR");
            }
            if (failure != null) {
                throw failure;
            }
            contentTypes.add(contentType);
            return text;
        }

        @Override
        public boolean configured() {
            return configured;
        }

        public void reset() {
            configured = true;
            text = "识别出的文字";
            failure = null;
            contentTypes.clear();
        }
    }

    /**
     * 内存检索索引。实现了与 EsSearchIndex 相同的**过滤语义**：
     * {@code userId == null || chunk.userId == userId || visibility == PUBLIC}，
     * 再按 libraryId 收窄。排序按入库顺序（测试不依赖真实相关性）。
     *
     * <p>当 {@code queryEmbedding == null}（embedding 失败降级）时只保留正文/标题里
     * 字面包含 query 的块，模拟「纯 BM25 一路」；有向量时也做同样的字面过滤，只是
     * 为了测试断言确定——不代表真实 kNN 的行为。
     */
    public static class FakeSearchIndex implements SearchIndex {
        public final Map<Long, List<IndexChunk>> byDocument = new ConcurrentHashMap<>();
        public final List<Long> deleteCalls = new CopyOnWriteArrayList<>();
        public final List<SearchRequest> requests = new CopyOnWriteArrayList<>();

        public volatile RuntimeException replaceFailure;
        public volatile RuntimeException deleteFailure;

        @Override
        public void replaceDocumentChunks(long documentId, List<IndexChunk> chunks) {
            if (replaceFailure != null) {
                throw replaceFailure;
            }
            byDocument.put(documentId, List.copyOf(chunks));
        }

        @Override
        public void deleteDocument(long documentId) {
            deleteCalls.add(documentId);
            if (deleteFailure != null) {
                throw deleteFailure;
            }
            byDocument.remove(documentId);
        }

        @Override
        public SearchResult hybridSearch(SearchRequest request) {
            requests.add(request);
            List<SearchHit> hits = new ArrayList<>();
            List<IndexChunk> all = new ArrayList<>();
            byDocument.values().forEach(all::addAll);
            for (IndexChunk c : all) {
                if (request.libraryId() != null && c.libraryId() != request.libraryId()) {
                    continue;
                }
                if (request.userId() != null
                        && c.userId() != request.userId()
                        && !"PUBLIC".equals(c.visibility())) {
                    continue;
                }
                if (!lexicalMatch(c, request.query())) {
                    continue;
                }
                if (hits.size() >= request.topK()) {
                    break;
                }
                int rank = hits.size() + 1;
                Integer knnRank = request.queryEmbedding() == null ? null : rank;
                hits.add(new SearchHit(c.chunkId(), c.documentId(), c.libraryId(), c.chunkIndex(),
                        c.heading(), c.content(), 1.0 / (60 + rank), rank, knnRank));
            }
            boolean degraded = request.queryEmbedding() == null;
            return new SearchResult(hits, 7, degraded);
        }

        private static boolean lexicalMatch(IndexChunk c, String query) {
            if (query == null || query.isBlank()) {
                return false;
            }
            return c.content().contains(query)
                    || (c.heading() != null && c.heading().contains(query));
        }

        /** 清空所有状态（每个测试开始前调用，避免上一个用例的 chunk 留下）。 */
        public void reset() {
            byDocument.clear();
            deleteCalls.clear();
            requests.clear();
            replaceFailure = null;
            deleteFailure = null;
        }
    }

    /** 让 FakeEmbeddings 的失败信息统一成一句话，测试断言时好找。 */
    public static EmbeddingException embeddingDown() {
        return new EmbeddingException("embedding 服务不可用（测试注入）");
    }
}
