package com.change.agent;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * 智能体流式生成的工作线程池（WebSocket 对话用）。
 *
 * <h2>为什么单独一个池、只有 2~4 个线程</h2>
 *
 * 一条生成就是一次「模型流式调用（数秒）+ 若干工具（可能含知识库检索）」。它必须放在
 * WebSocket 容器线程之外跑：否则一条 30 秒的回答会把处理该连接消息的线程占死，
 * 用户点「停止」的上行帧就没人读了。
 *
 * <p>但也不能开大：每条生成都会占住一个到模型的流式连接，并可能带一张 base64 图片进上下文。
 * 4 GB 的服务器上，2 个常驻 + 最多 4 个并发已经够一个个人/朋友小圈子用；队列满时直接
 * 拒绝（调用方回 error 事件），比无限堆积在内存里好。
 *
 * <p>队列容量 20：一个用户最多一条生成在跑（WebSocket 处理器强制），20 条排队相当于
 * 20 个在线用户同时提问，已经超出 4 GB 机器的合理范围。
 */
@Configuration
public class AgentAsyncConfig {

    @Bean(name = "agentTaskExecutor")
    public ThreadPoolTaskExecutor agentTaskExecutor() {
        ThreadPoolTaskExecutor exec = new ThreadPoolTaskExecutor();
        exec.setCorePoolSize(2);
        exec.setMaxPoolSize(4);
        exec.setQueueCapacity(20);
        exec.setThreadNamePrefix("agent-");
        exec.setWaitForTasksToCompleteOnShutdown(true);
        exec.setAwaitTerminationSeconds(20);
        exec.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        exec.initialize();
        return exec;
    }
}
