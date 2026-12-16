package com.change.kb;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

/**
 * 生产用的异步触发：把处理丢给 {@code kbTaskExecutor} 线程池，立刻返回。
 *
 * <p><b>为什么不用 Kafka</b>：Kafka 的定位是「把解析 + 向量化异步化」，但 4 GB 的服务器
 * 装不下它（compose 里默认不启动，要演示时 {@code --profile mq}）。Spring 的线程池对
 * 「几百毫秒到几秒」的任务完全够用，代价是进程重启会丢掉队列里的任务——重启后把
 * 卡在 PROCESSING 的文档重新触发一次即可（见 {@code KbProcessingRecovery}，若尚未实现，
 * 这属于已知限制，文档里写清楚）。Kafka 的那套代码保留在部署配置里作为技术栈演示，
 * 不参与主链路。
 *
 * <p><b>为什么 catch Throwable 再标 FAILED 一次</b>：{@link DocumentProcessor#process}
 * 内部已经兜住了失败并写 FAILED，这里是最后一道保险——万一是 {@code Error} 或者
 * 写库本身炸了（比如 SQLite 被锁死），至少日志里有一行，不会让文档永远停在 PROCESSING。
 * 标记失败本身也可能再失败，所以那里只 log 不再抛。
 */
@Component
public class AsyncDocumentProcessingTrigger implements DocumentProcessingTrigger {

    private static final Logger log = LoggerFactory.getLogger(AsyncDocumentProcessingTrigger.class);

    private final DocumentProcessor processor;

    public AsyncDocumentProcessingTrigger(DocumentProcessor processor) {
        this.processor = processor;
    }

    @Override
    @Async("kbTaskExecutor")
    public void trigger(long documentId) {
        try {
            processor.process(documentId);
        } catch (Throwable t) {
            log.error("处理文档 {} 时出现未捕获异常", documentId, t);
            try {
                processor.markFailed(documentId, "处理失败：" + (t.getMessage() == null
                        ? t.getClass().getSimpleName() : t.getMessage()));
            } catch (Throwable again) {
                log.error("标记文档 {} 为 FAILED 也失败了", documentId, again);
            }
        }
    }
}
