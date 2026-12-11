package com.change.web;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;

/**
 * 用 Spring 的 {@link JavaMailSender} 发验证码。
 *
 * <p>SMTP 没配置时（{@code spring.mail.host} 为空）会退化成**打日志**，
 * 这样本地开发不需要真的配邮箱就能跑通注册流程。
 * 生产环境在 {@code .env} 里配好 QQ 邮箱授权码即可自动切换。
 */
@Component
public class SmtpMailer implements Mailer {

    private final JavaMailSender sender;
    private final String from;
    private final boolean configured;

    public SmtpMailer(JavaMailSender sender,
                      @Value("${spring.mail.username:}") String from,
                      @Value("${spring.mail.host:}") String host) {
        this.sender = sender;
        this.from = from;
        // 没配 host 时 Spring 也会给一个 JavaMailSender 实例，但它发不出去。
        // 用 host 是否为空来判断「是不是真的配了」，比 try-catch 更明确。
        this.configured = host != null && !host.isBlank() && from != null && !from.isBlank();
    }

    @Override
    public void sendCode(String email, String code, String scene) {
        if (code == null) {
            throw new IllegalStateException("验证码已过期");
        }
        if (!configured) {
            // 本地开发路径。**注意这条日志里含验证码**，生产绝不能走到这里。
            System.out.println("[Mailer] SMTP 未配置，验证码（" + scene + "）发给 " + email + "：" + code);
            return;
        }
        SimpleMailMessage m = new SimpleMailMessage();
        m.setFrom(from);
        m.setTo(email);
        m.setSubject("changE 验证码：" + code);
        m.setText("""
                你的 changE 验证码是：%s

                5 分钟内有效。如果不是你本人操作，忽略这封邮件即可。

                —— changE
                """.formatted(code));
        sender.send(m);
    }
}
