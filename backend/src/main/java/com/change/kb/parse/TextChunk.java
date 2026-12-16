package com.change.kb.parse;

/**
 * 分块结果：写入向量库 / ES 的最小检索单元。
 *
 * <p>{@code index} 在同一文档内从 0 开始连续递增，是文档内定位与幂等覆盖写
 * （同一 documentId 重跑解析时先删后写）的稳定键；{@code heading} 原样透传自
 * {@link TextSection}（可能为 {@code null}），只用于展示和 ES 的 heading 字段，
 * <b>不拼进 content</b>——content 是纯正文，避免标题文字在检索时被重复计分。
 *
 * @param index   块序号，从 0 起连续递增
 * @param heading 所属标题路径，可为 {@code null}
 * @param content 块正文，非空白
 */
public record TextChunk(int index, String heading, String content) {
}
