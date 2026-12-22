package com.change.agent;

/**
 * 对话里用户随消息上传的一个文件（P8：文件对话）。
 *
 * <p>{@code dataUrl} 形如 {@code data:application/pdf;base64,JVBERi0...}：原始字节的
 * base64 data URL。与旧的 {@code imageDataUrl} 同一种编码，但支持 pdf / docx / txt /
 * md / csv / 图片。只随当前这一轮生效，不落库（历史里只保留文件名标注）。
 *
 * @param name    原始文件名（含扩展名；后端按扩展名决定解析方式，不信任 mime）
 * @param mime    浏览器给的类型（只作展示兜底）
 * @param dataUrl data URL
 */
public record AgentAttachment(String name, String mime, String dataUrl) {
}
