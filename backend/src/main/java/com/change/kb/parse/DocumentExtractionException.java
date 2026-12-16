package com.change.kb.parse;

/**
 * 文档解析失败：文件损坏、内容为空、PDF 没有文本层（扫描件）、类型不支持等。
 *
 * <p>继承 {@link RuntimeException} 而不是受检异常：调用方（DocumentProcessor 的异步解析任务）
 * 会在统一的位置 catch 它，把 {@link #getMessage()} 写进文档的 error 字段展示给用户。
 * 所以 message 必须是中文、可读、能指导用户下一步（例如「可能是扫描件」），
 * 而不是把 POI/PDFBox 的英文堆栈原样丢出去。
 */
public class DocumentExtractionException extends RuntimeException {

    public DocumentExtractionException(String message) {
        super(message);
    }

    public DocumentExtractionException(String message, Throwable cause) {
        super(message, cause);
    }
}
