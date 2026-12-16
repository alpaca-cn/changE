package com.change.kb.parse;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link DocumentChunker} 的行为测试。
 *
 * <p>输入刻意只用「可手算」的文本：中文单字（每个字 1 token）和等长英文串。
 * token 估算本身是启发式（见 {@link DocumentChunker#estimateTokens}），
 * 如果拿真实文章去断言精确的块数/字符偏移，测试会跟着实现一起错——
 * 换一个 tokenizer 或改一下启发式就全红，却说明不了分块逻辑对不对。
 */
class DocumentChunkerTest {

    // ───────────────────────── token 估算 ─────────────────────────

    @Test
    void estimateTokens_counts_each_cjk_character_as_one_token() {
        assertThat(DocumentChunker.estimateTokens("你好")).isEqualTo(2);
        assertThat(DocumentChunker.estimateTokens("蛋白质")).isEqualTo(3);
        // 中文标点（。，、：！？）按 1 token 估：在真实 tokenizer 里它们也各占一个整 token
        assertThat(DocumentChunker.estimateTokens("你好，世界。")).isEqualTo(6);
    }

    @Test
    void estimateTokens_counts_non_cjk_visible_chars_at_four_per_token() {
        assertThat(DocumentChunker.estimateTokens("a")).isEqualTo(1);
        assertThat(DocumentChunker.estimateTokens("abcd")).isEqualTo(1);
        assertThat(DocumentChunker.estimateTokens("abcde")).isEqualTo(2);
        assertThat(DocumentChunker.estimateTokens("1234")).isEqualTo(1);
        // 空格/换行/制表符不可见、不计 token："hello world" 只有 10 个可见字符 → ceil(10/4)=3
        assertThat(DocumentChunker.estimateTokens("hello world")).isEqualTo(3);
        assertThat(DocumentChunker.estimateTokens("   \n\t ")).isZero();
        assertThat(DocumentChunker.estimateTokens("")).isZero();
        assertThat(DocumentChunker.estimateTokens(null)).isZero();
    }

    @Test
    void estimateTokens_combines_cjk_and_latin_runs_and_handles_non_bmp() {
        assertThat(DocumentChunker.estimateTokens("abc 你好")).isEqualTo(3);   // 3/4→1 + 2
        assertThat(DocumentChunker.estimateTokens("abcd你好")).isEqualTo(3);  // 4/4→1 + 2
        assertThat(DocumentChunker.estimateTokens("abcde你好")).isEqualTo(4); // 5/4→2 + 2
        // emoji 不属于 CJK：4 个 emoji 是 4 个可见字符 → 1 token
        assertThat(DocumentChunker.estimateTokens("😀😀😀😀")).isEqualTo(1);
        // CJK 扩展 B 区（代理对，U+20000 起）每个字仍只算 1 token；
        // 按 UTF-16 的 char 数数会把它当成 8 个"非 CJK 可见字符"→ 2 token，这是错的
        assertThat(DocumentChunker.estimateTokens("𠀀𠀁𠀂𠀃")).isEqualTo(4);
    }

    // ───────────────────────── 小段合并 ─────────────────────────

    @Test
    void small_paragraphs_under_the_same_heading_are_merged_within_the_budget() {
        DocumentChunker chunker = new DocumentChunker(10, 2);
        // 同一 section 内三段：前两段相加正好 10 token；第三段再加就 12 > 10 → 第二块
        List<TextChunk> chunks = chunker.chunk(List.of(
                new TextSection("饮食", "一二三四五\n\n六七八九十\n\n十一")));

        assertThat(chunks).containsExactly(
                new TextChunk(0, "饮食", "一二三四五\n\n六七八九十"),
                new TextChunk(1, "饮食", "十一"));
    }

    @Test
    void consecutive_sections_with_the_same_heading_share_one_buffer() {
        DocumentChunker chunker = new DocumentChunker(10, 2);
        // PDF/TXT 抽取器是「一段一个 section、heading=null」；chunker 必须把同 heading 的小段合并
        List<TextChunk> chunks = chunker.chunk(List.of(
                new TextSection(null, "第一段"),
                new TextSection(null, "第二段")));

        assertThat(chunks).containsExactly(new TextChunk(0, null, "第一段\n\n第二段"));
    }

    @Test
    void different_headings_are_never_merged() {
        DocumentChunker chunker = new DocumentChunker(100, 10);
        // 总 token 远小于预算，但标题不同就必须断开——否则检索时会把「训练」的内容算到「饮食」名下
        List<TextChunk> chunks = chunker.chunk(List.of(
                new TextSection("饮食", "一二三"),
                new TextSection("训练", "四五六"),
                new TextSection("饮食", "七八九")));

        assertThat(chunks).containsExactly(
                new TextChunk(0, "饮食", "一二三"),
                new TextChunk(1, "训练", "四五六"),
                new TextChunk(2, "饮食", "七八九"));
    }

    @Test
    void null_heading_is_a_boundary_of_its_own() {
        DocumentChunker chunker = new DocumentChunker(100, 10);
        List<TextChunk> chunks = chunker.chunk(List.of(
                new TextSection(null, "前言"),
                new TextSection("正文", "内容"),
                new TextSection(null, "附录")));

        assertThat(chunks).containsExactly(
                new TextChunk(0, null, "前言"),
                new TextChunk(1, "正文", "内容"),
                new TextChunk(2, null, "附录"));
    }

    // ───────────────────────── 超长段滑窗 ─────────────────────────

    @Test
    void oversized_paragraph_is_split_by_sliding_window_with_overlap() {
        DocumentChunker chunker = new DocumentChunker(10, 3);
        // 25 个汉字 = 25 token；窗口 10、重叠 3 → 起点依次是 0、7、14、21
        String paragraph = "甲乙丙丁戊己庚辛壬癸子丑寅卯辰巳午未申酉戌亥天地人";

        List<TextChunk> chunks = chunker.chunk(List.of(new TextSection("长文", paragraph)));

        assertThat(chunks).containsExactly(
                new TextChunk(0, "长文", "甲乙丙丁戊己庚辛壬癸"),
                new TextChunk(1, "长文", "辛壬癸子丑寅卯辰巳午"),
                new TextChunk(2, "长文", "辰巳午未申酉戌亥天地"),
                new TextChunk(3, "长文", "亥天地人"));

        // 不变量：每块不超过预算、非空白；相邻块重叠正好 overlapTokens（末块是剩余量，可能更短）
        for (TextChunk c : chunks) {
            assertThat(DocumentChunker.estimateTokens(c.content())).isLessThanOrEqualTo(10);
            assertThat(c.content()).isNotBlank();
            assertThat(c.heading()).isEqualTo("长文");
        }
        assertThat(chunks.get(1).content()).startsWith(tail(chunks.get(0).content(), 3));
        assertThat(chunks.get(2).content()).startsWith(tail(chunks.get(1).content(), 3));
        assertThat(chunks.get(3).content()).startsWith(tail(chunks.get(2).content(), 3));
    }

    @Test
    void a_paragraph_equal_to_the_budget_is_not_split_but_one_token_over_is() {
        DocumentChunker chunker = new DocumentChunker(10, 3);
        String ten = "甲乙丙丁戊己庚辛壬癸";

        // 边界：正好 10 token 不切
        assertThat(chunker.chunk(List.of(new TextSection("h", ten))))
                .containsExactly(new TextChunk(0, "h", ten));

        // 11 token → 第二块从第 7 个字开始（重叠 3）
        assertThat(chunker.chunk(List.of(new TextSection("h", ten + "子"))))
                .containsExactly(
                        new TextChunk(0, "h", ten),
                        new TextChunk(1, "h", "辛壬癸子"));
    }

    @Test
    void zero_overlap_produces_adjacent_windows_without_repeating_text() {
        DocumentChunker chunker = new DocumentChunker(5, 0);
        List<TextChunk> chunks = chunker.chunk(List.of(
                new TextSection(null, "一二三四五六七八九十甲乙")));

        assertThat(chunks).containsExactly(
                new TextChunk(0, null, "一二三四五"),
                new TextChunk(1, null, "六七八九十"),
                new TextChunk(2, null, "甲乙"));
    }

    @Test
    void sliding_window_budget_is_measured_in_estimated_tokens_not_characters() {
        DocumentChunker chunker = new DocumentChunker(5, 1);
        // 40 个字母 = ceil(40/4) = 10 token：窗口 5 token = 20 个字母，重叠 1 token = 4 个字母
        String paragraph = "abcdefghijklmnopqrstuvwxyzabcdefghijklmn";

        List<TextChunk> chunks = chunker.chunk(List.of(new TextSection("en", paragraph)));

        assertThat(chunks).containsExactly(
                new TextChunk(0, "en", "abcdefghijklmnopqrst"),
                new TextChunk(1, "en", "qrstuvwxyzabcdefghij"),
                new TextChunk(2, "en", "ghijklmn"));
        for (TextChunk c : chunks) {
            assertThat(DocumentChunker.estimateTokens(c.content())).isLessThanOrEqualTo(5);
        }
    }

    @Test
    void oversized_paragraph_windows_are_not_glued_to_neighbouring_small_paragraphs() {
        DocumentChunker chunker = new DocumentChunker(10, 3);
        // 中间一段 15 token 超预算；切出的尾窗只有 8 token，理论上还能塞下"丙丁"（2 token）。
        // 故意不塞：窗口内容必须严格等于原文的连续切片，重叠量才可预期。
        // 代价是尾块可能偏小；收益是「窗口 = 原文定长切片」这个不变量成立，跨段拼接不会伪装成窗口。
        List<TextChunk> chunks = chunker.chunk(List.of(new TextSection("h",
                "一二\n\n甲乙丙丁戊己庚辛壬癸子丑寅卯辰\n\n丙丁")));

        assertThat(chunks).containsExactly(
                new TextChunk(0, "h", "一二"),
                new TextChunk(1, "h", "甲乙丙丁戊己庚辛壬癸"),
                new TextChunk(2, "h", "辛壬癸子丑寅卯辰"),
                new TextChunk(3, "h", "丙丁"));
    }

    // ───────────────────────── 空白与边界条件 ─────────────────────────

    @Test
    void blank_sections_and_whitespace_paragraphs_never_produce_chunks() {
        DocumentChunker chunker = new DocumentChunker(10, 2);
        List<TextChunk> chunks = chunker.chunk(List.of(
                new TextSection("空章节", ""),
                new TextSection("空章节", "   \n\n \t \n"),
                new TextSection("空章节", null),
                new TextSection(null, "\n\n"),
                new TextSection("有内容", "  正文  ")));

        assertThat(chunks).containsExactly(new TextChunk(0, "有内容", "正文"));
    }

    @Test
    void paragraphs_are_split_by_blank_lines_even_when_the_blank_line_has_full_width_spaces() {
        DocumentChunker chunker = new DocumentChunker(10, 2);
        // 与抽取器共用 ParagraphSplitter：全角空格（U+3000）组成的"空行"同样是段边界。
        // 若拆不开，整段会被当成一个 6 token 的段落，块内容里会残留 "\n\u3000\n"。
        List<TextChunk> chunks = chunker.chunk(List.of(new TextSection("h", "一二三\n\u3000\n四五六")));

        assertThat(chunks).containsExactly(new TextChunk(0, "h", "一二三\n\n四五六"));
    }

    @Test
    void no_sections_yields_no_chunks() {
        DocumentChunker chunker = new DocumentChunker(10, 2);
        assertThat(chunker.chunk(List.of())).isEmpty();
    }

    @Test
    void chunk_indexes_are_continuous_from_zero_across_headings_and_windows() {
        DocumentChunker chunker = new DocumentChunker(8, 2);
        List<TextChunk> chunks = chunker.chunk(List.of(
                new TextSection("A", "一二"),
                new TextSection("A", "三四"),
                new TextSection("B", "甲乙丙丁戊己庚辛壬癸"),
                new TextSection("C", "子丑")));

        assertThat(chunks).extracting(TextChunk::index).containsExactly(0, 1, 2, 3);
        assertThat(chunks).extracting(TextChunk::heading).containsExactly("A", "B", "B", "C");
        assertThat(chunks).extracting(TextChunk::content)
                .containsExactly("一二\n\n三四", "甲乙丙丁戊己庚辛", "庚辛壬癸", "子丑");
    }

    @Test
    void null_sections_or_null_elements_are_rejected_with_a_clear_message() {
        DocumentChunker chunker = new DocumentChunker(10, 2);
        // 断言用「不能」而不是 "null"：JDK 裸 NPE 的消息里本来就含 "null"，用 "null" 做断言会恒真
        assertThatThrownBy(() -> chunker.chunk(null))
                .isInstanceOf(NullPointerException.class).hasMessageContaining("不能");
        assertThatThrownBy(() -> chunker.chunk(Arrays.asList(new TextSection("h", "正文"), null)))
                .isInstanceOf(NullPointerException.class).hasMessageContaining("不能");
    }

    @Test
    void constructor_rejects_impossible_token_budgets() {
        assertThatThrownBy(() -> new DocumentChunker(0, 0))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("maxTokens");
        assertThatThrownBy(() -> new DocumentChunker(-5, 0))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("maxTokens");
        assertThatThrownBy(() -> new DocumentChunker(10, -1))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("overlapTokens");
        // overlap >= max 时下一窗口的起点会退回当前窗口起点（甚至更前），窗口不再前进 = 死循环。
        // 配置写错要在启动/构造时立刻炸掉，而不是让一次文档解析把线程挂死。
        assertThatThrownBy(() -> new DocumentChunker(10, 10))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("overlapTokens");
        assertThatThrownBy(() -> new DocumentChunker(10, 11))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("overlapTokens");

        // 合法边界：maxTokens=1 / overlap=0；overlap = maxTokens-1 也必须能推进
        assertThat(new DocumentChunker(1, 0).chunk(List.of(new TextSection(null, "甲乙"))))
                .containsExactly(new TextChunk(0, null, "甲"), new TextChunk(1, null, "乙"));
        assertThat(new DocumentChunker(10, 9)
                .chunk(List.of(new TextSection(null, "一二三四五六七八九十甲乙"))))
                .hasSize(3);
    }

    private static String tail(String s, int chars) {
        return s.substring(s.length() - chars);
    }
}
