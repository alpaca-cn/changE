package com.change.kb.parse;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFStyle;
import org.apache.poi.xwpf.usermodel.XWPFStyles;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.junit.jupiter.api.Test;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPPr;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTStyle;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STStyleType;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link TikaDocumentExtractor} 的行为测试。
 *
 * <p>测试素材全部现场生成（POI 造 docx、PDFBox 造 pdf、字符串造 txt），
 * 不往仓库里塞二进制 fixture：fixture 无法 review，哪天 Word/PDFBox 换版本输出变了
 * 也看不出是解析器坏了还是素材本来就这样。本机 mvn-repo 里已有 POI 5.2.3 与
 * PDFBox 2.0.29（由 Tika 模块传递引入），生成成本可忽略。
 *
 * <p>被测类直接 new：它没有 Spring 依赖（Tika 懒初始化，构造器很轻），
 * 起 {@code @SpringBootTest} 只会把 SQLite/Flyway 一起拖进来，慢且脆。
 */
class TikaDocumentExtractorTest {

    private static final String DOCX_MIME =
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    private static final String PDF_MIME = "application/pdf";

    private final TikaDocumentExtractor extractor = new TikaDocumentExtractor();

    // ───────────────────────── docx：标题层级 ─────────────────────────

    @Test
    void docx_heading_styles_start_sections_with_hierarchy_path() {
        byte[] bytes = docx(doc -> {
            para(doc, "前言：本文说明饮食与训练。");
            para(doc, "一、饮食", "Heading1");
            para(doc, "蛋白质很重要。");
            para(doc, "每天要吃够。");
            para(doc, "蛋白质", "Heading2");
            para(doc, "鸡胸肉含量高。");
            para(doc, "来源", "Heading3");
            para(doc, "鸡胸肉、鸡蛋、豆制品。");
            para(doc, "二、训练", "Heading1");
            para(doc, "渐进超负荷。");
        });

        List<TextSection> sections = extractor.extract(bytes, "健身笔记.docx", DOCX_MIME);

        assertThat(sections).containsExactly(
                new TextSection(null, "前言：本文说明饮食与训练。"),
                new TextSection("一、饮食", "蛋白质很重要。\n\n每天要吃够。"),
                new TextSection("一、饮食 > 蛋白质", "鸡胸肉含量高。"),
                new TextSection("一、饮食 > 蛋白质 > 来源", "鸡胸肉、鸡蛋、豆制品。"),
                new TextSection("二、训练", "渐进超负荷。"));
    }

    @Test
    void docx_chinese_heading_styles_are_recognized() {
        byte[] bytes = docx(doc -> {
            para(doc, "第一章 饮食", "标题 1");
            para(doc, "总述。");
            para(doc, "第一节 蛋白质", "标题2");
            para(doc, "细节。");
        });

        assertThat(extractor.extract(bytes, "中文标题.docx", DOCX_MIME)).containsExactly(
                new TextSection("第一章 饮食", "总述。"),
                new TextSection("第一章 饮食 > 第一节 蛋白质", "细节。"));
    }

    @Test
    void docx_custom_heading_styles_and_outline_levels_start_new_sections() {
        byte[] bytes = docx(doc -> {
            // 样式 ID 不是 HeadingN，但样式名是 "heading 2" → 2 级标题
            addStyle(doc, "MyHeadingTwo", "heading 2", null, null);
            // 样式名与 heading 无关，但样式带 outlineLvl=0 → 1 级标题
            addStyle(doc, "MyOutlineOne", "自定义大纲样式", 0, null);
            // 基于 heading 样式派生的自定义样式：自己没写 outlineLvl，要靠 basedOn 链继承级别
            addStyle(doc, "MyDerived", "派生样式", null, "MyHeadingTwo");

            para(doc, "样式名二级", "MyHeadingTwo");
            para(doc, "正文一");
            para(doc, "样式大纲一级", "MyOutlineOne");
            para(doc, "正文二");
            para(doc, "派生样式二级", "MyDerived");
            para(doc, "正文三");
            // 段落上直接写 outlineLvl=1（0 基，即 2 级）：有些生成器不写样式表，只写大纲级别
            XWPFParagraph direct = para(doc, "段落大纲二级");
            setOutlineLevel(direct, 1);
            para(doc, "正文四");
            // outlineLvl=9 表示正文级：即使段落挂着 Heading1 样式也应按正文处理（Word 的降级写法）
            XWPFParagraph demoted = para(doc, "被降级的标题", "Heading1");
            setOutlineLevel(demoted, 9);
        });

        assertThat(extractor.extract(bytes, "样式.docx", DOCX_MIME)).containsExactly(
                new TextSection("样式名二级", "正文一"),
                new TextSection("样式大纲一级", "正文二"),
                new TextSection("样式大纲一级 > 派生样式二级", "正文三"),
                new TextSection("样式大纲一级 > 段落大纲二级", "正文四\n\n被降级的标题"));
    }

    @Test
    void docx_style_ids_may_be_numeric_as_chinese_word_writes_them() {
        byte[] bytes = docx(doc -> {
            // 中文版 Word 的 styles.xml：styleId 就是 "1"/"2"，真正的标题语义在样式名
            // "heading 1"/"heading 2" 与 outlineLvl 上——只按 styleId 匹配 HeadingN 会漏掉这类文档
            addStyle(doc, "1", "heading 1", 0, null);
            addStyle(doc, "2", "heading 2", 1, null);
            para(doc, "饮食", "1");
            para(doc, "正文一。");
            para(doc, "蛋白质", "2");
            para(doc, "正文二。");
        });

        assertThat(extractor.extract(bytes, "中文Word.docx", DOCX_MIME)).containsExactly(
                new TextSection("饮食", "正文一。"),
                new TextSection("饮食 > 蛋白质", "正文二。"));
    }

    @Test
    void docx_heading_without_body_does_not_emit_an_empty_section() {
        byte[] bytes = docx(doc -> {
            para(doc, "空章节", "Heading1");
            para(doc, "有内容的小节", "Heading2");
            para(doc, "正文。");
        });

        // 父标题没有直接正文时，不能凭空产出一个空 section；它仍应出现在子标题的路径里
        assertThat(extractor.extract(bytes, "空标题.docx", DOCX_MIME))
                .containsExactly(new TextSection("空章节 > 有内容的小节", "正文。"));
    }

    // ───────────────────────── docx：表格与无标题文档 ─────────────────────────

    @Test
    void docx_table_cells_are_extracted_row_by_row() {
        byte[] bytes = docx(doc -> {
            para(doc, "食物表", "Heading1");
            para(doc, "常见食物蛋白质含量：");
            XWPFTable table = doc.createTable(3, 2);
            table.getRow(0).getCell(0).setText("食物");
            table.getRow(0).getCell(1).setText("蛋白质");
            table.getRow(1).getCell(0).setText("鸡胸肉");
            table.getRow(1).getCell(1).setText("31g");
            table.getRow(2).getCell(0).setText("鸡蛋");
            table.getRow(2).getCell(1).setText("13g");
            para(doc, "以上数据仅供参考。");
        });

        // 一行拼成 "单元格 | 单元格"：保留「哪个数值属于哪一行」的上下文，
        // 否则一列数字被拆成互不相干的段落，检索到"31g"时看不出是鸡胸肉
        assertThat(extractor.extract(bytes, "食物表.docx", DOCX_MIME)).containsExactly(
                new TextSection("食物表",
                        "常见食物蛋白质含量：\n\n食物 | 蛋白质\n\n鸡胸肉 | 31g\n\n鸡蛋 | 13g\n\n以上数据仅供参考。"));
    }

    @Test
    void docx_without_headings_yields_a_single_null_heading_section() {
        byte[] bytes = docx(doc -> {
            para(doc, "第一段。");
            para(doc, "第二段。");
            XWPFTable table = doc.createTable(1, 2);
            table.getRow(0).getCell(0).setText("甲");
            table.getRow(0).getCell(1).setText("乙");
        });

        assertThat(extractor.extract(bytes, "无标题.docx", DOCX_MIME))
                .containsExactly(new TextSection(null, "第一段。\n\n第二段。\n\n甲 | 乙"));
    }

    // ───────────────────────── txt ─────────────────────────

    @Test
    void txt_utf8_is_decoded_bom_stripped_and_split_by_blank_lines() {
        String raw = "\uFEFF第一段：蛋白质很重要。\n第一段续行。\n\n第二段：训练要渐进。\n  \n\n第三段。\n";
        List<TextSection> sections = extractor.extract(
                raw.getBytes(StandardCharsets.UTF_8), "笔记.txt", "text/plain");

        // 单换行是段内换行；空行（含只有空格的空行）才是段边界；BOM 不能留在正文里
        assertThat(sections).containsExactly(
                new TextSection(null, "第一段：蛋白质很重要。\n第一段续行。"),
                new TextSection(null, "第二段：训练要渐进。"),
                new TextSection(null, "第三段。"));
    }

    @Test
    void txt_treats_a_line_with_only_full_width_spaces_as_a_blank_line() {
        // 中文输入法下"空行"里可能残留全角空格（U+3000）。Java 正则的 \s 默认只认 ASCII 空白，
        // 不显式开 UNICODE_CHARACTER_CLASS 的话这里会被当成"两段之间的普通内容"而并成一段。
        byte[] bytes = "第一段\n\u3000\n第二段".getBytes(StandardCharsets.UTF_8);

        assertThat(extractor.extract(bytes, "全角空行.txt", "text/plain")).containsExactly(
                new TextSection(null, "第一段"),
                new TextSection(null, "第二段"));
    }

    @Test
    void txt_handles_windows_line_endings() {
        byte[] bytes = "第一段\r\n\r\n第二段\r\n续行\r\n".getBytes(StandardCharsets.UTF_8);

        assertThat(extractor.extract(bytes, "win.txt", null)).containsExactly(
                new TextSection(null, "第一段"),
                new TextSection(null, "第二段\n续行"));
    }

    // ───────────────────────── pdf ─────────────────────────

    @Test
    void pdf_text_is_extracted_and_split_into_paragraphs_by_blank_lines() {
        byte[] pdf = pdfWithTwoParagraphs();

        List<TextSection> sections = extractor.extract(pdf, "训练笔记.pdf", PDF_MIME);

        // 第一段是同一段里的两行（行距 10pt < 2.5 倍行高阈值）→ 应留在一个 section 内；
        // 第二段与第一段间距很大（100pt）→ 新段落
        assertThat(sections).hasSize(2);
        assertThat(sections).allSatisfy(s -> {
            assertThat(s.heading()).isNull();
            assertThat(s.text()).isNotBlank();
            // 不能把 Tika 的 XHTML 标记带出来
            assertThat(s.text()).doesNotContain("<", ">");
        });
        assertThat(sections.get(0).text())
                .contains("Protein intake should be spread across the day")
                .contains("around thirty grams per meal");
        assertThat(sections.get(1).text())
                .contains("Progressive overload means adding weight or reps over time");
    }

    // ───────────────────────── 其他类型兜底 ─────────────────────────

    @Test
    void other_supported_types_fall_back_to_tika() {
        byte[] csv = "食物,蛋白质\n鸡胸肉,31g\n".getBytes(StandardCharsets.UTF_8);

        List<TextSection> sections = extractor.extract(csv, "foods.csv", "text/csv");

        assertThat(sections).isNotEmpty();
        String all = sections.stream().map(TextSection::text).reduce("", (a, b) -> a + "\n" + b);
        assertThat(all).contains("食物", "蛋白质", "鸡胸肉", "31g");
        assertThat(sections).allSatisfy(s -> {
            assertThat(s.heading()).isNull();
            assertThat(s.text()).isNotBlank();
        });
    }

    // ───────────────────────── 格式判定 ─────────────────────────

    @Test
    void format_is_detected_from_mime_first_and_extension_as_fallback() {
        byte[] docx = docx(doc -> {
            para(doc, "标题", "Heading1");
            para(doc, "正文");
        });

        // MIME 缺失/泛化时靠扩展名认出 docx
        assertThat(extractor.extract(docx, "笔记.docx", null))
                .containsExactly(new TextSection("标题", "正文"));
        assertThat(extractor.extract(docx, "笔记.docx", "application/octet-stream"))
                .containsExactly(new TextSection("标题", "正文"));
        // 扩展名不可信（前端乱传 .bin）时，认得出的 MIME 优先
        assertThat(extractor.extract(docx, "笔记.bin", DOCX_MIME))
                .containsExactly(new TextSection("标题", "正文"));
        // txt 同理：扩展名兜底
        assertThat(extractor.extract("正文".getBytes(StandardCharsets.UTF_8), "笔记.txt", "application/octet-stream"))
                .containsExactly(new TextSection(null, "正文"));
    }

    // ───────────────────────── 损坏 / 空内容 ─────────────────────────

    @Test
    void empty_or_null_bytes_are_rejected_at_the_door() {
        assertThatThrownBy(() -> extractor.extract(null, "空.txt", "text/plain"))
                .isInstanceOf(DocumentExtractionException.class).hasMessageContaining("空");
        assertThatThrownBy(() -> extractor.extract(new byte[0], "空.docx", DOCX_MIME))
                .isInstanceOf(DocumentExtractionException.class).hasMessageContaining("空");
        assertThatThrownBy(() -> extractor.extract(new byte[0], "空.pdf", PDF_MIME))
                .isInstanceOf(DocumentExtractionException.class).hasMessageContaining("空");
    }

    @Test
    void corrupt_files_raise_document_extraction_exception_with_chinese_reason() {
        // 拿文本冒充 docx：POI 会抛 NotOfficeXmlFileException / POIXMLException 等，必须包成我们的异常
        assertThatThrownBy(() -> extractor.extract(
                "这不是一个合法的 docx 文件".getBytes(StandardCharsets.UTF_8), "坏.docx", DOCX_MIME))
                .isInstanceOf(DocumentExtractionException.class)
                .hasMessageContaining("Word");

        // 拿文本冒充 pdf：Tika/PDFBox 解析失败，必须包成我们的异常
        assertThatThrownBy(() -> extractor.extract(
                "%PDF-1.4 这不是合法的 PDF".getBytes(StandardCharsets.UTF_8), "坏.pdf", PDF_MIME))
                .isInstanceOf(DocumentExtractionException.class)
                .hasMessageContaining("PDF");

        // 未知二进制：Tika 兜底也解析不出文字 → 明确失败，而不是返回空列表让上层把文档标成 READY(0 块)
        byte[] junk = new byte[]{0x00, 0x01, 0x02, 0x03, (byte) 0xFF, 0x7F, 0x10, 0x00, 0x00, 0x00, 0x01};
        assertThatThrownBy(() -> extractor.extract(junk, "blob.bin", "application/octet-stream"))
                .isInstanceOf(DocumentExtractionException.class)
                .hasMessageContaining("文字");
    }

    @Test
    void empty_documents_raise_a_clear_reason() {
        // 全是空白的 txt → 没有可提取的文字（提示「没有可提取的文字」，而不是让上层收到空列表）
        assertThatThrownBy(() -> extractor.extract(
                "  \n\n \t ".getBytes(StandardCharsets.UTF_8), "空.txt", "text/plain"))
                .isInstanceOf(DocumentExtractionException.class)
                .hasMessageContaining("文字");

        // 只有空白段落的 docx
        byte[] emptyDocx = docx(doc -> {
            para(doc, "   ");
            para(doc, "");
        });
        assertThatThrownBy(() -> extractor.extract(emptyDocx, "空.docx", DOCX_MIME))
                .isInstanceOf(DocumentExtractionException.class)
                .hasMessageContaining("Word");

        // 无文字的 PDF（扫描件/空白页）→ 明确提示可能是扫描件，前端好给出「请上传可复制文字的 PDF」的提示
        assertThatThrownBy(() -> extractor.extract(blankPdf(), "扫描件.pdf", PDF_MIME))
                .isInstanceOf(DocumentExtractionException.class)
                .hasMessageContaining("PDF 里没有可提取的文字")
                .hasMessageContaining("扫描件");
    }

    // ───────────────────────── 测试素材构造 ─────────────────────────

    private static byte[] docx(Consumer<XWPFDocument> body) {
        try (XWPFDocument doc = new XWPFDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            body.accept(doc);
            doc.write(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new AssertionError("测试用 docx 生成失败", e);
        }
    }

    private static XWPFParagraph para(XWPFDocument doc, String text) {
        return para(doc, text, null);
    }

    private static XWPFParagraph para(XWPFDocument doc, String text, String styleId) {
        XWPFParagraph p = doc.createParagraph();
        if (styleId != null) {
            p.setStyle(styleId);
        }
        if (text != null && !text.isEmpty()) {
            p.createRun().setText(text);
        }
        return p;
    }

    /**
     * 往文档的 styles.xml 里加一个段落样式。
     *
     * @param outlineLevel0Based Word 的 outlineLvl 是 0 基（0 = 1 级标题，9 = 正文），null 表示不写
     * @param basedOn             父样式 ID，null 表示无
     */
    private static void addStyle(XWPFDocument doc, String styleId, String name,
                                 Integer outlineLevel0Based, String basedOn) {
        XWPFStyles styles = doc.getStyles();
        if (styles == null) {
            styles = doc.createStyles();
        }
        CTStyle ct = CTStyle.Factory.newInstance();
        ct.setStyleId(styleId);
        ct.setType(STStyleType.PARAGRAPH);
        ct.addNewName().setVal(name);
        if (outlineLevel0Based != null) {
            ct.addNewPPr().addNewOutlineLvl().setVal(BigInteger.valueOf(outlineLevel0Based));
        }
        if (basedOn != null) {
            ct.addNewBasedOn().setVal(basedOn);
        }
        styles.addStyle(new XWPFStyle(ct));
    }

    private static void setOutlineLevel(XWPFParagraph p, int zeroBasedLevel) {
        CTPPr pPr = p.getCTP().isSetPPr() ? p.getCTP().getPPr() : p.getCTP().addNewPPr();
        pPr.addNewOutlineLvl().setVal(BigInteger.valueOf(zeroBasedLevel));
    }

    /**
     * 造一个两段 PDF：第一段两行（行距 10pt），第二段与第一段间距 100pt。
     *
     * <p>为什么要按这个间距摆字：PDFBox 的 PDFTextStripper 用「行间距 > 2.5 倍行高」或缩进
     * 判定段落边界。间距太小时两段会被并成一段（Tika 输出没有空行）；间距够大时 Tika 才会
     * 在段落间输出空行——这正是「按空行分段」的前提。用标准 14 字体 Helvetica 写 ASCII，
     * 免去内嵌字体的麻烦（中文 PDF 需要内嵌 TTF，测试里不值得）。
     */
    private static byte[] pdfWithTwoParagraphs() {
        try (PDDocument doc = new PDDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(PDType1Font.HELVETICA, 12);
                cs.newLineAtOffset(72, 700);
                cs.showText("Protein intake should be spread across the day");
                cs.newLineAtOffset(0, -10);   // 行距 10pt：同段换行
                cs.showText("around thirty grams per meal.");
                cs.newLineAtOffset(0, -100);  // 再下移 100pt：远大于判定阈值 → 新段落
                cs.showText("Progressive overload means adding weight or reps over time.");
                cs.endText();
            }
            doc.save(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new AssertionError("测试用 PDF 生成失败", e);
        }
    }

    /** 一页没有任何文字的空白 PDF：模拟扫描件（只有图像、没有文本层）。 */
    private static byte[] blankPdf() {
        try (PDDocument doc = new PDDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            doc.addPage(new PDPage(PDRectangle.A4));
            doc.save(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new AssertionError("测试用空白 PDF 生成失败", e);
        }
    }
}
