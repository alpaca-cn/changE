package com.change.rag;

/**
 * 向量化失败（未配置 key / 网络 / 超时 / 限流 / 返回维度不符等）。
 *
 * <p>消息是给人看的中文短句，会直接写进文档的 {@code error} 字段或 HTTP 503 的错误体，
 * 所以不要把 key、完整请求体之类敏感内容拼进去。
 *
 * <p>为什么是运行时异常：调用链（Processor → EmbeddingClient）上没有一处能就地「恢复」，
 * 统一由 Processor 捕获并把文档标成 FAILED；检索侧（{@link HybridSearchService}）则专门
 * 捕获它来降级成纯 BM25。受检异常只会让中间层多写无意义的 throws。
 */
public class EmbeddingException extends RuntimeException {

    public EmbeddingException(String message) {
        super(message);
    }

    public EmbeddingException(String message, Throwable cause) {
        super(message, cause);
    }
}
