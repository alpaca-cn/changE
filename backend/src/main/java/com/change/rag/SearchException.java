package com.change.rag;

/**
 * 检索/索引访问 Elasticsearch 失败。
 *
 * <p>消息是中文可读短句，会经 {@code ApiErrors} 原样变成 HTTP 503 的 {@code error} 字段，
 * 或写进文档的 {@code error} 字段；不含 key/请求体等敏感内容。
 *
 * <p>{@link #status()} 保存 ES 返回的 HTTP 状态码（如 400/404/500）；连不上、超时、
 * 响应解析失败、bulk 部分失败（HTTP 200 但 errors=true）这类「没有可用的 ES 状态码」的
 * 情况记 0。上层需要按状态区分「503 稍后重试」还是别的处理时可以用它；只展示消息时
 * 直接 {@code getMessage()} 即可。
 */
public class SearchException extends RuntimeException {

    private final int status;

    public SearchException(String message) {
        this(message, 0, null);
    }

    public SearchException(String message, Throwable cause) {
        this(message, 0, cause);
    }

    /**
     * @param status ES 返回的 HTTP 状态码；0 表示没有可用的状态码（网络/超时/解析等）
     */
    public SearchException(String message, int status) {
        this(message, status, null);
    }

    public SearchException(String message, int status, Throwable cause) {
        super(message, cause);
        this.status = status;
    }

    /** ES 返回的 HTTP 状态码；非 HTTP 层失败为 0。 */
    public int status() {
        return status;
    }
}
