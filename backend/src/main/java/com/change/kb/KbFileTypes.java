package com.change.kb;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 知识库允许的文件类型与扩展名工具。**白名单**，不是黑名单。
 *
 * <h2>为什么由扩展名决定 MIME，而不是信客户端传的 contentType</h2>
 *
 * {@code contentType} 是客户端随便填的：一个 {@code .exe} 可以自称 {@code application/pdf}。
 * 真正决定「用哪个解析器」与「OCR 时 data URL 的 MIME」的是文件本身，而目前可接受的
 * 三种文档 + 三种图片的扩展名是封闭集合。所以这里以扩展名为准归一化 MIME，客户端传的
 * contentType 只做展示/兜底，不参与任何分发判断。
 *
 * <p>反过来，扩展名也不能决定一切：PDF 其实是纯文本改名的也能过白名单，Tika 会按内容
 * 探测，解析失败就落到 FAILED。白名单挡的是「不支持的类型」与明显的伪装路径，不是
 * 恶意文件检测（个人项目不做杀毒）。
 */
public final class KbFileTypes {

    private KbFileTypes() {}

    /** 扩展名 → 归一化 MIME。顺序固定（LinkedHashMap），报错提示按它列。 */
    public static final Map<String, String> MIME_BY_EXTENSION = mimeMap();

    private static Map<String, String> mimeMap() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("pdf", "application/pdf");
        m.put("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document");
        m.put("txt", "text/plain");
        m.put("jpg", "image/jpeg");
        m.put("jpeg", "image/jpeg");
        m.put("png", "image/png");
        m.put("webp", "image/webp");
        // 不能用 Map.copyOf：它不保证迭代顺序，allowedList() 的提示语顺序会随机变。
        return java.util.Collections.unmodifiableMap(m);
    }

    /** 允许的扩展名清单（给报错信息用）。 */
    public static String allowedList() {
        return String.join(" / ", MIME_BY_EXTENSION.keySet());
    }

    /** 取小写扩展名（不含点）。没有扩展名返回空串。 */
    public static String extensionOf(String fileName) {
        if (fileName == null) {
            return "";
        }
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** 按扩展名归一化的 MIME；不在白名单里返回 null。 */
    public static String mimeOf(String fileName) {
        return MIME_BY_EXTENSION.get(extensionOf(fileName));
    }

    public static boolean isAllowed(String fileName) {
        return mimeOf(fileName) != null;
    }

    /** 是不是图片（走 OCR 而不是文本抽取）。 */
    public static boolean isImage(String fileName) {
        String mime = mimeOf(fileName);
        return mime != null && mime.startsWith("image/");
    }

    /**
     * 清洗上传时的文件名（只用于展示与取扩展名，**不参与对象路径**）。
     *
     * <p>老浏览器/某些客户端会把完整路径传上来（{@code C:\fakepath\体检报告.pdf}）。
     * 这里只取最后一段，并拒绝空名、控制字符与超长名。对象路径由 uploadId 生成，
     * 所以不需要担心 `../`——文件名里就算有也不会进 MinIO 的 key。
     */
    public static String sanitizeFileName(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("文件名不能为空");
        }
        String name = raw.trim();
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        name = name.replaceAll("[\\p{Cntrl}]", "").trim();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("文件名不能为空");
        }
        if (name.length() > 255) {
            throw new IllegalArgumentException("文件名不能超过 255 个字符");
        }
        return name;
    }
}
