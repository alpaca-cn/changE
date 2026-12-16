package com.change.kb;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * 知识库测试的外部依赖替身配置。
 *
 * <p>被替换的只有进程外依赖（MinIO / embedding / OCR / Elasticsearch）与异步触发；
 * 真实的 Service、SQLite、Tika、分块器、Spring Security 全部保留。
 *
 * <p>为什么用 {@code @Primary} 而不是 {@code @MockBean}：真正的实现类仍然会被实例化
 * （构造器不连网），测试可以顺便确认「它们在没有任何外部服务时也能被 Spring 创建」；
 * 而且 {@code @Bean} 返回的是有状态的 Fake，测试能直接读它记录的调用。
 */
@TestConfiguration
public class KbTestConfig {

    @Bean
    @Primary
    public KbFakes.FakeObjectStorage fakeObjectStorage() {
        return new KbFakes.FakeObjectStorage();
    }

    @Bean
    @Primary
    public KbFakes.FakeTrigger fakeTrigger() {
        return new KbFakes.FakeTrigger();
    }

    @Bean
    @Primary
    public KbFakes.FakeEmbeddings fakeEmbeddings() {
        return new KbFakes.FakeEmbeddings();
    }

    @Bean
    @Primary
    public KbFakes.FakeOcr fakeOcr() {
        return new KbFakes.FakeOcr();
    }

    @Bean
    @Primary
    public KbFakes.FakeSearchIndex fakeSearchIndex() {
        return new KbFakes.FakeSearchIndex();
    }
}
