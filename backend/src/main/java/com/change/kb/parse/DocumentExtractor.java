package com.change.kb.parse;

import java.util.List;

/**
 * 把上传文件的原始字节抽成带标题层级的文本段。
 *
 * <p>实现必须是无状态的（可被单例 Spring Bean 并发调用），且对同输入可重复：
 * 同一个文件重跑解析应得到同样的 section 列表。
 *
 * <p>失败语义：损坏文件、空内容、扫描件 PDF、无法解析的类型一律抛
 * {@link DocumentExtractionException}（中文可读原因），不返回空列表——
 * 空列表会让上层把文档标成 READY 但 0 块，用户看到「上传成功却搜不到」。
 *
 * @see TikaDocumentExtractor
 */
public interface DocumentExtractor {

    /**
     * 抽取文本段。文件名与 contentType 都可为 {@code null}（例如直接传字节的调用方），
     * 此时实现会尽量按魔数/扩展名判断格式。
     *
     * @param bytes       文件原始字节；{@code null} 或空数组视为空文件
     * @param fileName    原始文件名（用于判断扩展名与传给 Tika）；可为 {@code null}
     * @param contentType 上传时声明的 MIME；可为 {@code null}，泛化 MIME 时回退到扩展名
     * @return 按文档顺序排列的文本段；至少一段
     * @throws DocumentExtractionException 文件损坏、为空、抽不出文字或类型不支持
     */
    List<TextSection> extract(byte[] bytes, String fileName, String contentType);
}
