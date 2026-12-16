package com.change.kb.parse;

import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFStyle;
import org.apache.poi.xwpf.usermodel.XWPFStyles;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.apache.tika.io.TikaInputStream;
import org.apache.tika.metadata.HttpHeaders;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.sax.ToTextContentHandler;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPPrBase;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTDecimalNumber;
import org.springframework.stereotype.Component;
import org.xml.sax.ContentHandler;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.StringWriter;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 基于 Tika / POI 的默认文档抽取器，负责把上传的字节变成带标题层级的 {@link TextSection}。
 *
 * <h2>各格式的处理方式与原因</h2>
 * <ul>
 *   <li><b>docx → POI {@code XWPFDocument}</b>：不直接用 Tika 对 docx 的纯文本输出。
 *       Tika 的 OOXML 解析会把标题和正文摊平成同样的文本行，Heading 样式信息全部丢失，
 *       我们就无法按标题分段、也无法给块带上「一、饮食 &gt; 蛋白质」这种层级路径。
 *       POI 能读到 {@code w:pStyle}、styles.xml 与 {@code w:outlineLvl}，代价是要自己
 *       处理样式名变体（中英文 Word 的 Heading 样式 ID/名字不同）。</li>
 *   <li><b>pdf → Tika {@code AutoDetectParser}</b>（PDF 模块 → PDFBox）：抽文本后按空行分段。
 *       扫描件只有图像没有文本层，抽出来是空的——这时必须抛出带「可能是扫描件」的中文原因，
 *       而不是安静地返回空列表（否则文档会被标成 READY 却永远搜不到）。</li>
 *   <li><b>txt → 自己按 UTF-8 解码</b>：txt 的「解析」就是去 BOM + 按空行分段，不必绕 Tika；
 *       直接解码还能把编码问题（非 UTF-8 字节变成 U+FFFD）暴露在明面上。产品约定上传的
 *       txt 一律 UTF-8（前端输入框/记事本默认保存即为 UTF-8）。</li>
 *   <li><b>其他类型 → Tika 兜底</b>（例如 csv、旧版 doc/xls 等 Tika 模块认得的格式）：
 *       抽不出文字就抛异常。图片不走这里（图片由 OCR 客户端处理）。</li>
 * </ul>
 *
 * <h2>懒初始化 Tika（为什么不是构造器里 new）</h2>
 * <p>{@code new AutoDetectParser()} 会通过 ServiceLoader 扫描并实例化 classpath 上所有解析器，
 * 是 Spring 启动路径上最重的一笔开销之一；而服务启动后可能很久都没有 PDF 文档要解析，
 * 甚至部署环境里只用 docx/txt。所以 parser 用 volatile + 双重检查懒加载：第一次真正需要
 * Tika（PDF 或兜底类型）时才付这笔成本。双检锁保证并发首调也只初始化一次；每次 {@code parse}
 * 各自新建 {@link Metadata}/{@link ParseContext}/输出 writer，不在调用间共享可变解析状态
 * （Tika 自己的 {@code Tika} 门面同样复用单个 parser 实例）。
 *
 * <h2>编码与空白约定</h2>
 * <ul>
 *   <li>txt 统一按 UTF-8 解码并剥掉开头的 BOM（{@code U+FEFF}）；Windows 记事本存的 UTF-8
 *       常带 BOM，不剥掉它会粘在第一段开头，污染向量化文本。</li>
 *   <li>段落定义与分块器共用 {@link ParagraphSplitter}（空行分段、单换行保留为段内换行）。
 *       docx 的正文段落用空行拼进同一个 section；PDF/TXT 是「一段一个 section、heading=null」，
 *       由分块器按同 heading 合并。</li>
 *   <li>行尾统一成 {@code \n}（见 {@link ParagraphSplitter}），不把 {@code \r} 带进 chunk。</li>
 * </ul>
 *
 * <h2>错误语义</h2>
 * <p>损坏文件、空文件、抽不出文字、没有文本层的 PDF 一律抛 {@link DocumentExtractionException}，
 * message 是给最终用户看的中文原因（含文件名与底层异常摘要，便于排查）；异常链保留原始 cause
 * 供日志打印。绝不以空列表表示失败。
 */
@Component
public class TikaDocumentExtractor implements DocumentExtractor {

    private static final String DOCX_MIME =
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    private static final String PDF_MIME = "application/pdf";
    private static final String TEXT_MIME = "text/plain";

    /** Word 标题样式名/ID：Heading 1..6 / heading1 / 标题 1 / 标题2，允许 "Heading 1 Char" 这类派生名。 */
    private static final Pattern HEADING_NAME =
            Pattern.compile("^(?:heading|标题)\\s*([1-6])(?![0-9])", Pattern.CASE_INSENSITIVE);

    private static final String HEADING_PATH_SEPARATOR = " > ";

    /**
     * 懒加载的 Tika 解析器。volatile + 双重检查：读路径无锁，只有第一次（或初始化失败后重试）
     * 才进入同步块。初始化失败不会缓存半个对象——下次调用会重试，异常由调用方包装成解析失败。
     */
    private volatile AutoDetectParser tikaParser;

    // 无参构造器由编译器生成：构造器里不做任何 Tika/POI 初始化，Spring 启动不被拖慢。

    @Override
    public List<TextSection> extract(byte[] bytes, String fileName, String contentType) {
        // 空文件在入口统一拒绝：各分支都会各自失败，但给用户的提示应当一致、可读
        if (bytes == null || bytes.length == 0) {
            throw new DocumentExtractionException("文件内容为空，无法解析" + describe(fileName));
        }
        return switch (resolveFormat(fileName, contentType)) {
            case DOCX -> extractDocx(bytes, fileName);
            case TXT -> extractTxt(bytes, fileName);
            case PDF -> extractWithTika(bytes, fileName, contentType, Format.PDF);
            case OTHER -> extractWithTika(bytes, fileName, contentType, Format.OTHER);
        };
    }

    // ───────────────────────── 格式判定 ─────────────────────────

    private enum Format {
        DOCX, PDF, TXT, OTHER
    }

    /**
     * MIME 优先、扩展名兜底：
     * 前端/对象存储给出的 MIME 可能是 {@code application/octet-stream}，此时扩展名才是可靠信号；
     * 反过来扩展名可能被浏览器乱写（例如统一叫 .bin），认得出的 MIME 优先。
     * 只认三种明确支持的 MIME，其他（text/csv、application/msword…）落到 Tika 兜底。
     */
    private static Format resolveFormat(String fileName, String contentType) {
        String mime = normalizeContentType(contentType);
        if (DOCX_MIME.equals(mime)) {
            return Format.DOCX;
        }
        if (PDF_MIME.equals(mime)) {
            return Format.PDF;
        }
        if (TEXT_MIME.equals(mime)) {
            return Format.TXT;
        }
        String extension = extensionOf(fileName);
        return switch (extension) {
            case "docx" -> Format.DOCX;
            case "pdf" -> Format.PDF;
            case "txt" -> Format.TXT;
            default -> Format.OTHER;
        };
    }

    private static String normalizeContentType(String contentType) {
        if (contentType == null) {
            return "";
        }
        int semicolon = contentType.indexOf(';');
        String base = semicolon >= 0 ? contentType.substring(0, semicolon) : contentType;
        return base.strip().toLowerCase(Locale.ROOT);
    }

    private static String extensionOf(String fileName) {
        if (fileName == null) {
            return "";
        }
        String name = fileName.strip();
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) {
            return "";
        }
        return name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    // ───────────────────────── txt ─────────────────────────

    private List<TextSection> extractTxt(byte[] bytes, String fileName) {
        String text = new String(bytes, StandardCharsets.UTF_8);
        // 只剥开头的一个 BOM：正文中间出现的 U+FEFF 是零宽不换行空格，保留原样
        if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
            text = text.substring(1);
        }
        List<String> paragraphs = ParagraphSplitter.split(text);
        if (paragraphs.isEmpty()) {
            throw new DocumentExtractionException("文本文件里没有可提取的文字" + describe(fileName));
        }
        List<TextSection> sections = new ArrayList<>(paragraphs.size());
        for (String paragraph : paragraphs) {
            sections.add(new TextSection(null, paragraph));
        }
        return sections;
    }

    // ───────────────────────── docx（POI） ─────────────────────────

    private List<TextSection> extractDocx(byte[] bytes, String fileName) {
        List<TextSection> sections;
        try (XWPFDocument document = new XWPFDocument(new ByteArrayInputStream(bytes))) {
            sections = readDocx(document);
        } catch (DocumentExtractionException e) {
            throw e;
        } catch (Exception e) {
            // POI 对损坏文件抛的异常很杂：IOException、POIXMLException、NotOfficeXmlFileException、
            // InvalidFormatException，甚至 XMLBeans 的运行时异常。统一包成中文可读的解析失败。
            throw new DocumentExtractionException("解析 Word 文档失败" + describe(fileName)
                    + "：文件可能已损坏或不是有效的 .docx（" + brief(e) + "）", e);
        }
        // 解析成功但没有任何正文（空文档/只有空白段落/只有标题没正文）：同样视为抽不出文字
        if (sections.isEmpty()) {
            throw new DocumentExtractionException("Word 文档里没有可提取的文字" + describe(fileName));
        }
        return sections;
    }

    /**
     * 按文档顺序遍历 body 元素（段落与表格是交错的，不能先读所有段落再读所有表格，
     * 否则表格会跑到文末、丢掉它在原文里的位置），维护标题栈并累积正文段落。
     */
    private static List<TextSection> readDocx(XWPFDocument document) {
        List<TextSection> sections = new ArrayList<>();
        // 标题栈：只保留当前标题的祖先链（level 严格递增）。level 越大越靠里（Deque 头部是最内层）。
        Deque<HeadingFrame> headingStack = new ArrayDeque<>();
        List<String> body = new ArrayList<>();
        String currentHeading = null;
        XWPFStyles styles = document.getStyles();

        for (IBodyElement element : document.getBodyElements()) {
            if (element instanceof XWPFParagraph paragraph) {
                String text = paragraph.getText();
                if (text == null || text.isBlank()) {
                    continue;
                }
                String stripped = text.strip();
                int level = headingLevel(paragraph, styles);
                if (level > 0) {
                    // 新标题：先把上一个标题的正文落成 section（没有正文就不产出空 section），
                    // 再按层级弹栈：H1 → H2 → H3 后再来个 H2，H3 及同级都要出栈
                    flushDocxSection(sections, currentHeading, body);
                    while (!headingStack.isEmpty() && headingStack.peek().level() >= level) {
                        headingStack.pop();
                    }
                    headingStack.push(new HeadingFrame(level, stripped));
                    currentHeading = joinHeadingPath(headingStack);
                } else {
                    body.add(stripped);
                }
            } else if (element instanceof XWPFTable table) {
                // 表格：一行拼成 "单元格 | 单元格" 作为一个段落，保留「哪个值属于哪一行」的上下文。
                // 不把每个单元格拆成独立段落——那样一列数字会散落成互不相干的块，
                // 检索到 "31g" 时看不出是鸡胸肉还是别的食物。
                body.addAll(tableRows(table));
            }
            // 其余块元素（XWPFSDT 内容控件等）忽略：正文都在段落/表格里，POI 5.2 不会展开
            // 内容控件内部的段落，这是已知限制；遇到时不会出错，只是那部分文字不参与检索。
        }
        flushDocxSection(sections, currentHeading, body);
        return sections;
    }

    private static void flushDocxSection(List<TextSection> sections, String heading, List<String> body) {
        if (body.isEmpty()) {
            return;
        }
        sections.add(new TextSection(heading, String.join("\n\n", body)));
        body.clear();
    }

    /** 标题栈帧：级别（1 起）+ 标题文本。 */
    private record HeadingFrame(int level, String text) {
    }

    private static String joinHeadingPath(Deque<HeadingFrame> stack) {
        StringBuilder path = new StringBuilder();
        Iterator<HeadingFrame> outerToInner = stack.descendingIterator();
        while (outerToInner.hasNext()) {
            if (path.length() > 0) {
                path.append(HEADING_PATH_SEPARATOR);
            }
            path.append(outerToInner.next().text());
        }
        return path.toString();
    }

    /**
     * 判断段落是不是标题、是几级（0 = 不是标题）。
     *
     * <p>识别顺序（先直接格式、后样式表）：
     * <ol>
     *   <li>段落自身 pPr 上的 {@code outlineLvl}：Word 的「大纲级别」是标题最本质的语义，
     *       有些生成器不写样式表只写它。val 0..8 → 1..9 级；val=9 表示正文级，
     *       即使段落挂着 Heading 样式也按正文处理（Word 里手动把标题降级为正文的写法）。</li>
     *   <li>段落 pStyle 的 ID 本身：{@code Heading1}、{@code 标题 2}、{@code Heading 1} 等。</li>
     *   <li>pStyle 指向的 styles.xml 样式：先看样式名（中文版 Word 常把样式 ID 存成
     *       {@code "1"}，样式名才是 {@code heading 1}），再看样式自身 pPr 的 outlineLvl，
     *       最后沿 basedOn 链向上找（自定义样式常常只是基于 Heading 2 改了个字体）。</li>
     * </ol>
     */
    private static int headingLevel(XWPFParagraph paragraph, XWPFStyles styles) {
        Integer direct = outlineLevel(paragraph.getCTP().isSetPPr() ? paragraph.getCTP().getPPr() : null);
        if (direct != null) {
            return direct >= 9 ? 0 : direct + 1;
        }
        String styleId = paragraph.getStyle();
        int fromStyleId = headingLevelFromName(styleId);
        if (fromStyleId > 0) {
            return fromStyleId;
        }
        return headingLevelOfStyle(styles, styleId, new HashSet<>());
    }

    /**
     * 从样式表里解析标题级别：样式 ID → 样式名 → outlineLvl → basedOn 链。
     * {@code visited} 防止样式表里 basedOn 成环时无限递归（坏文档/手改 XML 可能出现）。
     */
    private static int headingLevelOfStyle(XWPFStyles styles, String styleId, Set<String> visited) {
        if (styles == null || styleId == null || styleId.isBlank() || !visited.add(styleId)) {
            return 0;
        }
        XWPFStyle style = styles.getStyle(styleId);
        if (style == null) {
            return 0;
        }
        int fromId = headingLevelFromName(style.getStyleId());
        if (fromId > 0) {
            return fromId;
        }
        int fromName = headingLevelFromName(style.getName());
        if (fromName > 0) {
            return fromName;
        }
        Integer outline = outlineLevel(style.getCTStyle().getPPr());
        if (outline != null) {
            // 样式自己显式写了 outlineLvl=9 = 明确声明「正文级」，不再沿 basedOn 往上继承标题
            return outline >= 9 ? 0 : outline + 1;
        }
        String basedOn = style.getBasisStyleID();
        if (basedOn != null && !basedOn.equals(styleId)) {
            return headingLevelOfStyle(styles, basedOn, visited);
        }
        return 0;
    }

    /**
     * 从名字识别标题级别：
     * <ul>
     *   <li>{@code Heading 1} / {@code Heading1} / {@code heading 1 Char} / {@code 标题 1} / {@code 标题2} → 1..6；</li>
     *   <li>只有 {@code Heading} / {@code 标题} 而不带级别 → 1 级；</li>
     *   <li>其他一律 0（{@code 副标题}、{@code 标题说明} 不以 heading/标题 开头，不会误判）。</li>
     * </ul>
     */
    private static int headingLevelFromName(String name) {
        if (name == null) {
            return 0;
        }
        String s = name.strip();
        if (s.isEmpty()) {
            return 0;
        }
        Matcher matcher = HEADING_NAME.matcher(s);
        if (matcher.find()) {
            return Integer.parseInt(matcher.group(1));
        }
        if (s.equalsIgnoreCase("heading") || s.equals("标题")) {
            return 1;
        }
        return 0;
    }

    /**
     * 读 pPr 上的 outlineLvl（0 基，0 = 1 级标题、9 = 正文）。未设置或值非法返回 {@code null}，
     * 以便调用方区分「没写」与「写了 9（正文级）」。
     */
    private static Integer outlineLevel(CTPPrBase pPr) {
        if (pPr == null || !pPr.isSetOutlineLvl()) {
            return null;
        }
        CTDecimalNumber number = pPr.getOutlineLvl();
        if (number == null) {
            return null;
        }
        BigInteger value = number.getVal();
        if (value == null) {
            return null;
        }
        int level = value.intValue();
        return (level < 0 || level > 9) ? null : level;
    }

    /** 表格 → 每行一个 "单元格 | 单元格" 字符串（按 body 顺序提取单元格内段落与嵌套表格）。 */
    private static List<String> tableRows(XWPFTable table) {
        List<String> rows = new ArrayList<>();
        for (XWPFTableRow row : table.getRows()) {
            List<String> cells = new ArrayList<>();
            for (XWPFTableCell cell : row.getTableCells()) {
                String text = cellText(cell);
                if (!text.isEmpty()) {
                    cells.add(text);
                }
            }
            if (!cells.isEmpty()) {
                rows.add(String.join(" | ", cells));
            }
        }
        return rows;
    }

    private static String cellText(XWPFTableCell cell) {
        List<String> parts = new ArrayList<>();
        for (IBodyElement element : cell.getBodyElements()) {
            if (element instanceof XWPFParagraph paragraph) {
                String text = paragraph.getText();
                if (text != null && !text.isBlank()) {
                    parts.add(text.strip());
                }
            } else if (element instanceof XWPFTable nested) {
                parts.addAll(tableRows(nested));
            }
        }
        return String.join(" ", parts);
    }

    // ───────────────────────── Tika：pdf 与兜底类型 ─────────────────────────

    private List<TextSection> extractWithTika(byte[] bytes, String fileName, String contentType, Format format) {
        String raw;
        try {
            raw = parseWithTika(bytes, fileName, contentType);
        } catch (Exception e) {
            // 为什么 catch Exception 而不是只 catch TikaException：PDFBox/POI 底层会抛
            // IOException、SAXException、IllegalArgumentException 甚至运行时异常；
            // 对调用方而言它们都是同一件事——这份文件解析失败。
            if (format == Format.PDF) {
                throw new DocumentExtractionException("解析 PDF 失败" + describe(fileName)
                        + "：文件可能已损坏或不是有效的 PDF（" + brief(e) + "）", e);
            }
            throw new DocumentExtractionException("无法从该文件提取文字" + describe(fileName)
                    + "：可能是不支持的文件类型或文件已损坏（" + brief(e) + "）", e);
        }

        List<String> paragraphs = ParagraphSplitter.split(raw);
        if (paragraphs.isEmpty()) {
            if (format == Format.PDF) {
                // 这句话直接展示给用户：扫描件 PDF 只有图像没有文本层，需要先 OCR 或换文件
                throw new DocumentExtractionException("PDF 里没有可提取的文字（可能是扫描件）");
            }
            throw new DocumentExtractionException("没有从该文件提取到文字" + describe(fileName)
                    + "（类型：" + typeLabel(fileName, contentType) + "），可能是不支持的文件类型或内容为空");
        }
        List<TextSection> sections = new ArrayList<>(paragraphs.size());
        for (String paragraph : paragraphs) {
            sections.add(new TextSection(null, paragraph));
        }
        return sections;
    }

    private String parseWithTika(byte[] bytes, String fileName, String contentType) throws Exception {
        // 为什么用 ToTextContentHandler 而不是 new BodyContentHandler()：
        // BodyContentHandler 的默认写上限是 10 万字符，超限会抛 SAXException（或截断）——
        // 一份 20 MB 的 PDF 轻松超过；ToTextContentHandler 无上限，只收集字符事件，
        // 且会忽略 <script>/<style> 内容。XHTMLContentHandler 会在 </p>、</tr> 等块级
        // 元素后插入换行，PDF 的段落间因此出现空行，正好交给 ParagraphSplitter 分段。
        StringWriter writer = new StringWriter();
        ContentHandler handler = new ToTextContentHandler(writer);

        Metadata metadata = new Metadata();
        if (fileName != null && !fileName.isBlank()) {
            // 资源名用于 Tika 的格式探测兜底（例如扩展名提示）
            metadata.set(TikaCoreProperties.RESOURCE_NAME_KEY, fileName);
        }
        if (contentType != null && !contentType.isBlank()) {
            metadata.set(HttpHeaders.CONTENT_TYPE, contentType);
        }
        ParseContext context = new ParseContext();
        // TikaInputStream 让探测器能读魔数（ByteArrayInputStream 虽可 mark/reset，但
        // Tika 的 DefaultDetector 只对 TikaInputStream 做内容嗅探）；用完即关。
        try (InputStream input = TikaInputStream.get(bytes)) {
            parser().parse(input, handler, metadata, context);
        }
        return writer.toString();
    }

    /** 双重检查懒加载：首个需要 Tika 的请求才付 ServiceLoader 扫描成本。 */
    private AutoDetectParser parser() {
        AutoDetectParser parser = tikaParser;
        if (parser == null) {
            synchronized (this) {
                parser = tikaParser;
                if (parser == null) {
                    parser = new AutoDetectParser();
                    tikaParser = parser;
                }
            }
        }
        return parser;
    }

    // ───────────────────────── 错误消息辅助 ─────────────────────────

    /** 给用户看的文件名后缀；没有文件名时为空串。 */
    private static String describe(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return "";
        }
        return "（文件名：" + fileName.strip() + "）";
    }

    private static String typeLabel(String fileName, String contentType) {
        if (contentType != null && !contentType.isBlank()) {
            return contentType.strip();
        }
        String extension = extensionOf(fileName);
        return extension.isEmpty() ? "未知" : "." + extension;
    }

    /** 底层异常的一句话摘要：只取 message 的首行并截断，避免把整段堆栈/多行英文塞进用户提示。 */
    private static String brief(Throwable e) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            return e.getClass().getSimpleName();
        }
        String oneLine = message.replaceAll("\\s+", " ").strip();
        return oneLine.length() <= 160 ? oneLine : oneLine.substring(0, 160) + "…";
    }
}
