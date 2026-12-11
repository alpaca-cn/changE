package com.change.web;

import com.change.web.Mailer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 把 {@link Mailer} 的实现暴露成 bean。 */
@Configuration
public class MailerConfig {

    @Bean
    @ConditionalOnMissingBean(Mailer.class)
    public Mailer mailer(org.springframework.mail.javamail.JavaMailSender sender,
                         org.springframework.core.env.Environment env) {
        return new SmtpMailer(sender,
                env.getProperty("spring.mail.username", ""),
                env.getProperty("spring.mail.host", ""));
    }
}
