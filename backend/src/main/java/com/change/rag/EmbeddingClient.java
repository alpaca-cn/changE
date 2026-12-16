package com.change.rag;

import java.util.List;

/**
 * 文本向量化端口。
 *
 * <p>只暴露「把文本变成向量」这一件事，是为了让 {@code DocumentProcessor} 和
 * {@link HybridSearchService} 能脱离 DashScope 单测：测试里换一个返回固定向量的假实现即可，
 * 不用起 HTTP 桩；真实现（{@link DashScopeEmbeddingClient}）自己对着本地桩测协议。
 *
 * <p>{@link #embedAll(List)} 的顺序必须与入参一一对应，且返回的向量维度必须一致；
 * 调用方（{@code DocumentProcessor}）会按下标把向量和文本块重新配对，顺序错了不会报错，
 * 只会让检索结果悄悄变差——所以实现里必须按服务端返回的 {@code index} 归位。
 */
public interface EmbeddingClient {

    /** 把一段文本向量化。空文本属于调用方 bug，抛 {@link IllegalArgumentException}。 */
    float[] embed(String text);

    /**
     * 批量向量化，返回顺序与 {@code texts} 严格一致。
     *
     * <p>空列表返回空列表（不发请求）；实现内部会按服务商限制自动分批。
     *
     * @throws EmbeddingException 未配置 key、网络失败、超时、限流、返回条数/维度不符等
     */
    List<float[]> embedAll(List<String> texts);

    /** 当前使用的向量模型名。会原样写进 ES 的 {@code embeddingModel} 字段，换模型时便于排查。 */
    String model();
}
