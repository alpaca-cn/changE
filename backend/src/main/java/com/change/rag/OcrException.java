package com.change.rag;

/**
 * OCR 失败（未配置 key / 网络 / 超时 / 限流 / 图片被拒 / 返回不可解析等）。
 *
 * <p>消息是中文可读短句，会直接写进文档的 {@code error} 字段，不要带 key 或整张图片的
 * base64（那会把 500 字的 error 列撑满，也会把图片内容带进日志/接口）。
 */
public class OcrException extends RuntimeException {

    public OcrException(String message) {
        super(message);
    }

    public OcrException(String message, Throwable cause) {
        super(message, cause);
    }
}
