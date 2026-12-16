package com.change.kb;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * 知识库文档处理线程池。
 *
 * <h2>为什么只有 1~2 个线程</h2>
 *
 * 文档解析（PDF/Word 抽文本）+ embedding 是 CPU 与内存都吃紧的活：一个 20 MB 的 PDF
 * 解析峰值可能上百 MB。4 GB 的服务器上，应用堆只有 1.1 GB，还要和 ES/MySQL 抢内存。
 * **并发处理不是吞吐来源，瓶颈是外部 embedding API 的限流**；开 8 个线程只会同时
 * 压 8 份文件进堆，换来 OOM。
 *
 * <p>core=1 / max=2 / queue=50：
 * <ul>
 *   <li>单篇处理通常 1~5 秒（PDF 解析 + 1~3 次 embedding 调用），一个线程足够；
 *       两篇同时上传时最多并发 2 个，再多排队。</li>
 *   <li>队列满（50 篇待处理）时拒绝：说明系统已经过载，让 complete 立刻失败并标
 *       FAILED 比默默堆在内存里好。</li>
 * </ul>
 *
 * <p>关闭时等 30 秒让在途任务收尾（{@code waitForTasksToCompleteOnShutdown}），
 * 避免重启发版时一批文档卡在 PROCESSING。超过 30 秒的直接中断——它们在重启后
 * 本来也需要恢复机制。
 */
@Configuration
@EnableAsync
public class KbAsyncConfig {

    @Bean(name = "kbTaskExecutor")
    public ThreadPoolTaskExecutor kbTaskExecutor() {
        ThreadPoolTaskExecutor exec = new ThreadPoolTaskExecutor();
        exec.setCorePoolSize(1);
        exec.setMaxPoolSize(2);
        exec.setQueueCapacity(50);
        exec.setThreadNamePrefix("kb-");
        exec.setWaitForTasksToCompleteOnShutdown(true);
        exec.setAwaitTerminationSeconds(30);
        exec.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        exec.initialize();
        return exec;
    }
}
