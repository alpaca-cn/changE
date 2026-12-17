package com.change.kb.storage;

import java.time.Duration;
import java.util.List;

/**
 * 对象存储的最小接口。当前只有 MinIO 一个实现，但把它抽出来有两个实打实的好处：
 *
 * <ol>
 *   <li><b>测试不需要 MinIO。</b>上传/合并/删除/解析整条链路的测试用内存实现或 Mockito
 *       替身就能跑；否则每个测试要么起容器，要么连真实服务器。</li>
 *   <li><b>把「预签名 URL 是给浏览器用的」这件事显式化。</b>拿到 URL 的人不需要任何
 *       凭证就能 PUT 一个对象，所以 URL 的生成只能在这个接口里，业务层拿不到
 *       access key / secret key，也就无法自己拼出（或泄露）它们。</li>
 * </ol>
 *
 * <p>所有方法失败时抛 {@link StorageException}（带中文消息）。调用方按场景决定是
 * 直接回 503（init 时）还是把文档标成 FAILED（异步处理时）。
 */
public interface ObjectStorage {

    /**
     * 确认目标桶存在（不存在就创建）。**上传 init 在签 URL 之前必须调它**：
     * 预签名 URL 本身不创建桶，桶不存在时浏览器 PUT 会收到 404 NoSuchBucket——
     * 而 compose 才第一次 ensureBucket 就太晚了（分片还没传上去）。
     *
     * <p>实现应当幂等且缓存结果（成功后后续调用不再打网络）；失败抛 {@link StorageException}。
     */
    void ensureBucket();

    /**
     * 给一个对象生成预签名 PUT URL（浏览器直传用）。URL 自带有效期，过期作废。
     *
     * @param objectKey 对象路径（不含 bucket）
     * @param expiry    有效期
     */
    String presignedPutUrl(String objectKey, Duration expiry);

    /**
     * 服务端合并：把 {@code partKeys} 按顺序拼成 {@code destKey}。
     *
     * <p>只有一个分片时走 copyObject（MinIO 的 compose 要求至少两个源对象，单分片走
     * copy 更稳，也避免「合并 1 个分片」这种没意义的调用）。
     *
     * <p>合并**不下载再上传**：`composeObject` 在 MinIO 服务端完成拼接，后端不占带宽与
     * 内存，5 MB 的文件和后端无关。
     */
    void compose(List<String> partKeys, String destKey);

    /** 读出对象全部字节（解析 / OCR 用）。上限 64 MB，超过抛 StorageException。 */
    byte[] read(String objectKey);

    /** 删除一个对象。对象本来就不在时**不报错**（幂等）。 */
    void remove(String objectKey);

    /**
     * 删除某个前缀下的全部对象。用于清理分片（`{objectKey}.part.`）与解绑失败后的残留。
     * 前缀下什么都没有时不报错。
     */
    void removePrefix(String prefix);
}
