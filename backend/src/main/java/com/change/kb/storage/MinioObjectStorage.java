package com.change.kb.storage;

import io.minio.BucketExistsArgs;
import io.minio.ComposeObjectArgs;
import io.minio.ComposeSource;
import io.minio.CopyObjectArgs;
import io.minio.CopySource;
import io.minio.GetObjectArgs;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.ListObjectsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.RemoveObjectArgs;
import io.minio.RemoveObjectsArgs;
import io.minio.Result;
import io.minio.http.Method;
import io.minio.messages.DeleteError;
import io.minio.messages.DeleteObject;
import io.minio.messages.Item;
import okhttp3.OkHttpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 基于 MinIO Java SDK 的对象存储实现。
 *
 * <h2>为什么用 SDK 而不手写 SigV4</h2>
 *
 * 预签名 URL 的签名错一个字节就是 403，而 403 的正文只有一句
 * {@code SignatureDoesNotMatch}——你没法从它看出是 host、路径、query 还是时间戳错了。
 * 这一层的复杂度全在协议细节上，没有业务逻辑，不值得手写。RAG / Agent 的「不引框架」
 * 原则针对的是会接管业务状态的东西（LangChain4j 的记忆、ES 客户端的查询 DSL 封装），
 * 不是这种纯协议库。
 *
 * <h2>两个客户端：内网读写 + 公网预签名</h2>
 *
 * 应用在 Docker 网络里用 {@code http://minio:9000} 访问 MinIO，但浏览器拿到的预签名
 * URL 里的 host 是**浏览器能解析的地址**（域名或公网 IP）。签名与 Host 头绑定，所以
 * 不能用内网地址签完再让浏览器去访问公网地址——必须用公网地址那一个客户端来签。
 * 公网 URL 由 Nginx 按路径 {@code /{bucket}/} 反代到 MinIO，并原样转发 Host。
 *
 * <p>未配置公网地址时退回内网地址（本地开发：MinIO 端口直接映射到 9100，浏览器能连）。
 *
 * <h2>为什么显式指定 region</h2>
 *
 * MinIO SDK 在没设 region 时，预签名前会先发一次 {@code GET /{bucket}?location} 去问
 * 桶在哪个 region。这既多一次网络往返，也会让「生成 URL」在 MinIO 暂时不可达时直接失败。
 * 单机 MinIO 的默认 region 是 {@code us-east-1}，显式设上就完全不需要这次查询。
 *
 * <h2>桶的创建</h2>
 *
 * 第一次真正用的时候（懒加载）检查桶是否存在，不存在就建。**不在构造器里连 MinIO**：
 * 否则 MinIO 晚起、临时重启都会让整个应用起不来，而知识库只是应用的一部分。
 */
@Component
public class MinioObjectStorage implements ObjectStorage {

    private static final Logger log = LoggerFactory.getLogger(MinioObjectStorage.class);

    /** read() 的安全上限：上传校验是 20 MB，这里留余量，防止配置写错把堆打爆。 */
    static final long MAX_READ_BYTES = 64L * 1024 * 1024;

    private final MinioClient internal;
    private final MinioClient publicClient;
    private final String bucket;

    /** 桶是否已确认存在。volatile：只做一次，失败下次重试。 */
    private volatile boolean bucketReady;

    public MinioObjectStorage(
            @Value("${change.minio.endpoint:http://127.0.0.1:9000}") String endpoint,
            @Value("${change.minio.access-key:changeadmin}") String accessKey,
            @Value("${change.minio.secret-key:changeadmin123}") String secretKey,
            @Value("${change.minio.bucket:change-kb}") String bucket,
            @Value("${change.minio.public-endpoint:}") String publicEndpoint,
            @Value("${change.minio.region:us-east-1}") String region) {
        this.bucket = bucket;
        this.internal = buildClient(endpoint, accessKey, secretKey, region);
        // 公网地址为空 = 浏览器与后端用同一个地址（本地开发直连 MinIO 端口）
        String external = publicEndpoint == null || publicEndpoint.isBlank() ? endpoint : publicEndpoint;
        this.publicClient = external.equals(endpoint)
                ? this.internal
                : buildClient(external, accessKey, secretKey, region);
    }

    private static MinioClient buildClient(String endpoint, String accessKey, String secretKey, String region) {
        OkHttpClient http = new OkHttpClient.Builder()
                // 合并/读取大对象可能慢一点；默认 10 秒在 2 Mbps 的服务器上不够稳定。
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(120, TimeUnit.SECONDS)
                .writeTimeout(120, TimeUnit.SECONDS)
                .build();
        return MinioClient.builder()
                .endpoint(endpoint)
                .credentials(accessKey, secretKey)
                .region(region)
                .httpClient(http)
                .build();
    }

    @Override
    public String presignedPutUrl(String objectKey, Duration expiry) {
        try {
            return publicClient.getPresignedObjectUrl(GetPresignedObjectUrlArgs.builder()
                    .method(Method.PUT)
                    .bucket(bucket)
                    .object(objectKey)
                    .expiry((int) expiry.toSeconds(), TimeUnit.SECONDS)
                    .build());
        } catch (Exception e) {
            throw new StorageException("生成上传地址失败：" + brief(e), e);
        }
    }

    @Override
    public void compose(List<String> partKeys, String destKey) {
        if (partKeys == null || partKeys.isEmpty()) {
            throw new StorageException("没有可合并的分片");
        }
        if (destKey == null || destKey.isBlank()) {
            throw new StorageException("缺少合并目标路径");
        }
        ensureBucket();
        try {
            if (partKeys.size() == 1) {
                // 单分片：copy 成最终对象。MinIO 的 compose 在只有一个源时也能用，但 copy
                // 的语义更直接，也少一层服务端拼接。
                internal.copyObject(CopyObjectArgs.builder()
                        .bucket(bucket)
                        .object(destKey)
                        .source(CopySource.builder()
                                .bucket(bucket)
                                .object(partKeys.get(0))
                                .build())
                        .build());
                return;
            }
            List<ComposeSource> sources = new ArrayList<>(partKeys.size());
            for (String key : partKeys) {
                sources.add(ComposeSource.builder().bucket(bucket).object(key).build());
            }
            internal.composeObject(ComposeObjectArgs.builder()
                    .bucket(bucket)
                    .object(destKey)
                    .sources(sources)
                    .build());
        } catch (Exception e) {
            // 只带底层原因；「合并分片失败」这个上下文由调用方（KbUploadService）加，
            // 否则会拼出「合并分片失败：合并分片失败：...」。
            throw new StorageException(brief(e), e);
        }
    }

    @Override
    public byte[] read(String objectKey) {
        ensureBucket();
        try (InputStream in = internal.getObject(GetObjectArgs.builder()
                .bucket(bucket)
                .object(objectKey)
                .build())) {
            byte[] bytes = in.readAllBytes();
            if (bytes.length > MAX_READ_BYTES) {
                throw new StorageException("文件过大（" + bytes.length + " 字节），超过解析上限");
            }
            return bytes;
        } catch (StorageException e) {
            throw e;
        } catch (Exception e) {
            throw new StorageException("读取文件失败（可能上传未完成）：" + brief(e), e);
        }
    }

    @Override
    public void remove(String objectKey) {
        try {
            internal.removeObject(RemoveObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectKey)
                    .build());
        } catch (Exception e) {
            // MinIO 的 removeObject 对不存在的对象本来就不报错；这里再兜一层：对象
            // 本来就不在（NoSuchKey）不是失败，否则「删一篇上传到一半的文档」会 500。
            if (!isNotFound(e)) {
                throw new StorageException("删除对象失败：" + brief(e), e);
            }
        }
    }

    @Override
    public void removePrefix(String prefix) {
        if (prefix == null || prefix.isBlank()) {
            return;
        }
        try {
            List<DeleteObject> dead = new ArrayList<>();
            for (Result<Item> r : internal.listObjects(ListObjectsArgs.builder()
                    .bucket(bucket)
                    .prefix(prefix)
                    .recursive(true)
                    .build())) {
                dead.add(new DeleteObject(r.get().objectName()));
            }
            if (dead.isEmpty()) {
                return;
            }
            // removeObjects 是惰性的：必须迭代结果，删除才会真的发出去。
            for (Result<DeleteError> r : internal.removeObjects(RemoveObjectsArgs.builder()
                    .bucket(bucket)
                    .objects(dead)
                    .build())) {
                DeleteError err = r.get();
                log.warn("清理对象失败：{}（{}）", err.objectName(), err.message());
            }
        } catch (Exception e) {
            throw new StorageException("清理对象失败：" + brief(e), e);
        }
    }

    /**
     * 懒加载：确认 bucket 存在，不存在则建。只在第一次真正访问对象存储时执行。
     *
     * <p>公开给 {@code KbUploadService.init} 调（签分片 URL 之前必须确保桶在，见
     * {@link ObjectStorage#ensureBucket()} 的说明）。compose/read 也会调它兜底。
     */
    @Override
    public void ensureBucket() {
        if (bucketReady) {
            return;
        }
        synchronized (this) {
            if (bucketReady) {
                return;
            }
            try {
                boolean exists = internal.bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
                if (!exists) {
                    try {
                        internal.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
                        log.info("已创建 MinIO 桶：{}", bucket);
                    } catch (Exception e) {
                        // 并发创建时另一个实例可能刚建好：再确认一次，存在就不算失败。
                        if (!internal.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
                            throw e;
                        }
                    }
                }
                bucketReady = true;
            } catch (Exception e) {
                throw new StorageException("连不上对象存储（MinIO）：" + brief(e), e);
            }
        }
    }

    private static boolean isNotFound(Exception e) {
        String msg = e.getMessage();
        return msg != null && (msg.contains("NoSuchKey") || msg.contains("NoSuchObject")
                || msg.contains("does not exist"));
    }

    /** 把异常压成一句短消息；不要把完整 URL（可能带签名）写进日志或返回给前端。 */
    private static String brief(Exception e) {
        String msg = e.getMessage();
        if (msg == null || msg.isBlank()) {
            return e.getClass().getSimpleName();
        }
        // URL 里的 query 带签名，截掉
        int q = msg.indexOf('?');
        if (q > 0) {
            msg = msg.substring(0, q);
        }
        return msg.length() > 200 ? msg.substring(0, 200) + "…" : msg;
    }

    /** 供测试检查：桶名。 */
    String bucket() {
        return bucket;
    }
}
