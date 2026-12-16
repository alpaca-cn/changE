package com.change.rag;

/**
 * 图片文字识别（OCR）端口。
 *
 * <p>与 {@link EmbeddingClient} 一样，抽成接口是为了让文档处理流水线能脱离外部服务测试。
 *
 * <p><b>为什么有 {@link #configured()}</b>：图片文档在「没配 OCR key」时应当给出明确失败
 * 原因（「未配置 OCR」），而不是发一个注定 401 的请求再翻译错误。Processor 会在调用
 * {@link #extractText} 前先看这个标志，前端也能据此提示去配置。
 */
public interface OcrClient {

    /**
     * 识别图片里的全部文字，按原顺序返回纯文本。
     *
     * <p>图片里确实没有文字时返回空串（由调用方决定是否算失败）；图片字节为空、
     * 缺 key、网络/服务/解析失败分别抛 {@link IllegalArgumentException} / {@link OcrException}。
     *
     * @param imageBytes  图片原始字节（不是 base64）
     * @param contentType 图片 MIME，例如 {@code image/png}；为空或不是 image/* 时按 JPEG 兜底
     */
    String extractText(byte[] imageBytes, String contentType);

    /** 是否具备调用 OCR 所需的最小配置（当前实现：api-key 非空）。 */
    boolean configured();
}
