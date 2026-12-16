package com.change.kb;

/**
 * 知识库域「找不到 / 不可见」。
 *
 * <p>越权访问与真的不存在**返回同一种异常**：如果对「别人的私有库」回 403，就等于告诉
 * 对方「这个 id 存在，只是不是你的」——攻击者可以拿它枚举库 id。设计文档对训练/饮食
 * 的越权核对也是这条规则（不返回 403，返回「找不到」）。
 */
public class KbNotFoundException extends RuntimeException {
    public KbNotFoundException(String message) {
        super(message);
    }
}
