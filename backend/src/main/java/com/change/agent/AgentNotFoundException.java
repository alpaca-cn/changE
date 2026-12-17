package com.change.agent;

/**
 * 智能体会话「找不到 / 不是你的」。
 *
 * <p>与知识库同一条规则：越权访问与不存在返回同一种 404，不泄漏「这个会话 id 存在」。
 */
public class AgentNotFoundException extends RuntimeException {
    public AgentNotFoundException(String message) {
        super(message);
    }
}
