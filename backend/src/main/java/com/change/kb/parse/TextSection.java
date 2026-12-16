package com.change.kb.parse;

/**
 * 文档解析后得到的「带标题的文本段」，是抽取器与分块器之间的契约。
 *
 * <p>{@code heading} 可以为 {@code null}：PDF/TXT 没有标题结构，docx 里第一个标题之前的
 * 前言也属于这种情况。分块器只按 heading 是否相同来合并小段，因此：
 * <ul>
 *   <li>docx 的一个标题（含其下级标题路径）对应若干 section，正文段落用空行
 *       （{@code "\n\n"}）拼在 {@code text} 里；</li>
 *   <li>没有标题结构的 PDF/TXT 是「一段一个 section、heading=null」，
 *       相邻各段 heading 相同，由分块器按 token 预算合并。</li>
 * </ul>
 *
 * <p>{@code text} 允许为 {@code null} 或空白（分块器会跳过），但抽取器自己不会产出空段。
 *
 * @param heading 标题文本（含层级路径，如 {@code "一、饮食 > 蛋白质"}），可为 {@code null}
 * @param text    该标题下的正文；多个段落以空行分隔
 */
public record TextSection(String heading, String text) {
}
