package com.change.kb;

/**
 * 「上传完成 → 异步解析 + 向量化」的触发口。
 *
 * <p><b>为什么单独抽一个接口</b>：处理器本身（{@link DocumentProcessor}）是同步的、可单独
 * 测试的；而「在后台跑」是部署形态的细节。测试里把它替换成记录调用的假实现，就能确定性地
 * 验证「complete 之后确实触发了处理」，而不用 sleep 等线程池。生产实现是
 * {@link AsyncDocumentProcessingTrigger}。
 */
public interface DocumentProcessingTrigger {

    /** 触发一篇文档的处理。**必须尽快返回**，调用方（complete 请求）不等它跑完。 */
    void trigger(long documentId);
}
