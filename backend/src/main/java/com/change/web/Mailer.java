package com.change.web;

/**
 * 发验证码邮件。
 *
 * <p>抽成接口而不是直接在控制器里用 {@code JavaMailSender}：本地开发通常没有
 * SMTP 凭据，而「注册流程能不能跑通」不该被邮件配置挡住。
 * 日志实现让人能直接从控制台抄出验证码来测。
 */
public interface Mailer {

    /**
     * 发一封验证码邮件。
     *
     * @throws RuntimeException 发送失败。调用方会把它变成一句能看懂的话，
     *                          并把刚生成的验证码作废（否则用户收不到码却被限流 60 秒）。
     */
    void sendCode(String email, String code, String scene);
}
