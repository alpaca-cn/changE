package com.change.rag;

/**
 * 写入 Elasticsearch 的一个知识块（ES 文档）。
 *
 * <p>字段与 {@code docs/接口文档.md} 7.1 的 mapping 一一对应；多个字段是「冗余快照」而不是
 * 每次检索回查 MySQL 的原因：过滤（userId / visibility / libraryId）必须由 ES 在召回阶段
 * 自己完成，否则 topK 会先被别人的文档占满（详见 {@code KbSearchService} 的注释）。
 *
 * @param chunkId         ES 文档 {@code _id}，约定为 {@code documentId + ":" + chunkIndex}，
 *                        同一文档重处理时能按固定 id 覆盖；全库唯一
 * @param documentId      所属文档 id
 * @param libraryId       所属知识库 id
 * @param userId          上传者/所有者 id（与库的 userId 同源；公共库的文档仍记上传者）
 * @param visibility      可见性快照：{@code PUBLIC} / {@code PRIVATE}，与库的 visibility 一致
 * @param chunkIndex      块在文档内的 0 基序号（返回给前端展示用）
 * @param heading         所属标题（可空；PDF/纯文本通常没有）
 * @param content         块的正文（不含标题；标题单独放 heading，避免返回给用户时重复）
 * @param embedding       已算好的向量，长度必须等于 ES mapping 的 dims（默认 1024）
 * @param embeddingModel  生成该向量的模型名（排查「换模型后新旧向量混用」用）
 * @param createdAt       文档创建时间的 ISO-8601 字符串。ES 的 {@code date} 字段默认
 *                        {@code strict_date_optional_time}：可带时区（{@code ...Z}）也可不带
 *                        （按 UTC 解析），{@code LocalDateTime.toString()} 的输出现状可用
 */
public record IndexChunk(String chunkId, long documentId, long libraryId, long userId,
                         String visibility, int chunkIndex, String heading, String content,
                         float[] embedding, String embeddingModel, String createdAt) {
}
