package com.change.agent;

/**
 * 联网搜索失败（没配 key、被限流、网络不通、返回体不对）。
 *
 * <p>与 {@link LlmClient.LlmException} 同一层级：对用户来说都是「外部服务这次没成」，
 * 由 ApiErrors 翻成 400 + 一句中文；工具层则把 message 原样喂回模型，让它决定重试或如实说明。
 */
public class WebSearchException extends RuntimeException {
    public WebSearchException(String message) {
        super(message);
    }

    public WebSearchException(String message, Throwable cause) {
        super(message, cause);
    }
}
