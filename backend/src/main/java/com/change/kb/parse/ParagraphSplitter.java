package com.change.kb.parse;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 「段落」的唯一权威定义：空行分隔。
 *
 * <p>抽取器与分块器共用它，原因是两边对「一段」的理解必须一致：
 * 抽取器把 docx 的多个正文段落用空行拼进一个 {@link TextSection}，
 * 分块器再按空行拆回段落做「小段合并 / 超长段滑窗」。如果一边按单换行、一边按空行，
 * 合并预算就会按错误的粒度计算（例如 PDF 里一段被折成 3 行，会被当成 3 段分别计费）。
 *
 * <p>规则：
 * <ul>
 *   <li>先把 CRLF / 单独 CR 统一成 LF（避免 Windows 文本按空行切不开）；</li>
 *   <li>空行 = 两个换行之间只有空白（空格、制表符、全角空格等）；连续多个空行算一个边界；
 *       注意必须开 {@link Pattern#UNICODE_CHARACTER_CLASS}——Java 正则的 {@code \s} 默认只认
 *       ASCII 空白，中文输入法残留的全角空格（U+3000）会让"空行"识别失败；</li>
 *   <li>单换行是段内换行，原样保留（PDF 自动折行、TXT 里一个段落的续行都靠它）；</li>
 *   <li>每段 {@code strip()} 后非空才保留——全空白段不产生 chunk。</li>
 * </ul>
 */
final class ParagraphSplitter {

    /**
     * 空行边界：换行 + 若干个"不是换行的空白" + 换行。
     *
     * <p>为什么用 {@code [^\S\n]} 而不是 {@code \s}：{@code \s} 把换行也算进"空白"，
     * 在连续空行 {@code "a\n\n\nb"} 上虽然也能切开，但"空行里允许哪些字符"与"边界本身"
     * 混在一起，不好推理；更重要的是 Java 正则默认的 {@code \s} 只认 ASCII，
     * 中文输入法残留的全角空格（U+3000）组成的空行会匹配不上。
     * 开 UNICODE_CHARACTER_CLASS 后 {@code [^\S\n]} = Unicode 空白里除换行以外的字符。
     */
    private static final Pattern BLANK_LINE_SEPARATOR =
            Pattern.compile("\\n[^\\S\\n]*\\n", Pattern.UNICODE_CHARACTER_CLASS);

    private ParagraphSplitter() {
    }

    /**
     * 把文本切成非空段落，返回的每段都已去掉首尾空白（{@code String#strip}，含全角空格等 Unicode 空白）。
     * {@code null} 或纯空白文本返回空列表。
     */
    static List<String> split(String text) {
        List<String> paragraphs = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return paragraphs;
        }
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        for (String raw : BLANK_LINE_SEPARATOR.split(normalized)) {
            String paragraph = raw.strip();
            if (!paragraph.isEmpty()) {
                paragraphs.add(paragraph);
            }
        }
        return paragraphs;
    }
}
