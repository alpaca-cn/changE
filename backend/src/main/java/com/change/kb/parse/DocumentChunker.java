package com.change.kb.parse;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 混合分块器：先按语义边界（标题/段落）切，再把同标题的小段合并，超长段再用定长滑窗切。
 *
 * <h2>为什么是混合策略</h2>
 * <ul>
 *   <li>纯定长切：会切断标题与正文的归属，检索回来的一块可能横跨「饮食」和「训练」；
 *       或者把一段完整的小要点切成两块，每块都只有半句话。</li>
 *   <li>纯按段落切：短段落（例如表格行、一句要点）各占一块，向量里信息量太少，
 *       检索时挤占 topK；长段落又可能远超 embedding 模型的输入上限（DashScope
 *       text-embedding-v3 单条上限 8192 token，而我们的预算默认 512）。</li>
 * </ul>
 * <p>所以：<b>标题是硬边界</b>（不同 heading 的段落绝不合并），同标题内的段落按
 * token 预算贪心合并；单个段落超过预算时切成窗口为 {@code maxTokens}、相邻重叠
 * {@code overlapTokens} 的定长滑窗（重叠是为了不让一句话被切在边界上、两边都读不通）。
 *
 * <h2>token 估算是启发式，不是真 tokenizer</h2>
 * <p>{@link #estimateTokens(String)} 不引入 tokenizer：分块只需要「大致不超预算」，
 * 而真实 tokenizer 的调用成本/模型绑定不值得为了切块付出。经验规则：
 * 中文（CJK）字符约 1 token/字，非 CJK 可见字符约 4 字符/token，空白不计。
 * 代价：不同模型/语言的真实 token 数会有 ±20% 左右的偏差（英文标点密集或代码片段会偏多），
 * 所以默认预算 512 留了余量，且这是 <b>估算值</b>，不要拿它当计费依据。
 *
 * <h2>合并与切分的边界约定</h2>
 * <ul>
 *   <li>段落以空行为界（见 {@link ParagraphSplitter}）；合并后的块内段落用 {@code "\n\n"} 连接。</li>
 *   <li>小段合并是贪心的：当前缓冲加上下一段若超过 {@code maxTokens}，先把缓冲落成一块再开新缓冲；
 *       不回头重排（顺序即原文顺序，检索结果可回溯）。</li>
 *   <li>超长段切出的窗口 <b>不</b>与前后小段拼接：窗口必须严格等于原文的连续切片，
 *       这样「相邻窗口重叠 ≈ overlapTokens」才可预期。代价是尾窗可能偏小（例如只剩 20 token）。</li>
 *   <li>同一 heading 的相邻 {@link TextSection} 共享缓冲：PDF/TXT 是「一段一个 section」，
 *       靠这条合并；不同 heading（含 {@code null} 与非 {@code null}）一律先落块。</li>
 *   <li>不产生空白块；{@code index} 按产出顺序从 0 连续递增；heading 原样透传。</li>
 * </ul>
 *
 * <p>线程安全：构造后不可变，{@link #chunk(List)} 只用局部状态，可被单例并发调用。
 */
@Component
public class DocumentChunker {

    /** 单块 token 预算（估算值）。 */
    private final int maxTokens;

    /** 超长段滑窗时相邻窗口的重叠 token 数（估算值）。 */
    private final int overlapTokens;

    /**
     * @param maxTokens     单块 token 预算（估算值），必须 &gt; 0
     * @param overlapTokens 滑窗重叠 token 数（估算值），必须满足 0 ≤ overlapTokens &lt; maxTokens
     */
    public DocumentChunker(
            @Value("${change.kb.chunk.max-tokens:512}") int maxTokens,
            @Value("${change.kb.chunk.overlap-tokens:64}") int overlapTokens) {
        if (maxTokens <= 0) {
            throw new IllegalArgumentException("maxTokens 必须大于 0，实际为 " + maxTokens);
        }
        if (overlapTokens < 0) {
            throw new IllegalArgumentException("overlapTokens 不能为负，实际为 " + overlapTokens);
        }
        // 为什么必须 overlap < max：滑窗的下一窗口起点 = 当前窗口末尾往回退 overlap；
        // 若 overlap ≥ max，退回去的起点会落在当前起点上甚至更前，窗口不再前进 → 死循环。
        // 这类配置错误要在构造时就炸掉（Spring 启动即失败），而不是等某个文档解析把线程挂死。
        if (overlapTokens >= maxTokens) {
            throw new IllegalArgumentException(
                    "overlapTokens 必须小于 maxTokens（否则滑窗无法前进），实际 maxTokens="
                            + maxTokens + ", overlapTokens=" + overlapTokens);
        }
        this.maxTokens = maxTokens;
        this.overlapTokens = overlapTokens;
    }

    /**
     * 把抽取器产出的文本段切成检索块。
     *
     * @param sections 文档顺序的文本段；不得为 {@code null}，不得含 {@code null} 元素
     * @return 按文档顺序排列的块；输入为空/全空白时返回空列表
     * @throws NullPointerException sections 或元素为 null
     */
    public List<TextChunk> chunk(List<TextSection> sections) {
        Objects.requireNonNull(sections, "sections 不能为 null");

        List<TextChunk> chunks = new ArrayList<>();
        // 当前正在累积的缓冲：同一 heading 下的小段；按原始文本顺序合并
        List<String> buffer = new ArrayList<>();
        int bufferTokens = 0;
        String groupHeading = null;
        boolean groupStarted = false;

        for (TextSection section : sections) {
            Objects.requireNonNull(section, "sections 不能含 null 元素");
            String heading = section.heading();

            // 标题是硬边界：即使 section 是空的，也先把上一个标题的缓冲落块，
            // 避免「A 正文 → 空标题 B → A 正文」被合并成一块、看起来像跨过了 B。
            if (!groupStarted || !Objects.equals(heading, groupHeading)) {
                flush(chunks, buffer, groupHeading);
                bufferTokens = 0;
                groupHeading = heading;
                groupStarted = true;
            }

            for (String paragraph : ParagraphSplitter.split(section.text())) {
                int tokens = estimateTokens(paragraph);
                if (tokens <= maxTokens) {
                    // 放不下就先落块；单段本身 ≤ 预算，所以新缓冲一定能容纳它
                    if (bufferTokens + tokens > maxTokens) {
                        flush(chunks, buffer, groupHeading);
                        bufferTokens = 0;
                    }
                    buffer.add(paragraph);
                    bufferTokens += tokens;
                } else {
                    // 超长单段：先结清前面的小段，再按定长窗口切
                    flush(chunks, buffer, groupHeading);
                    bufferTokens = 0;
                    for (String window : slidingWindows(paragraph)) {
                        chunks.add(new TextChunk(chunks.size(), groupHeading, window));
                    }
                }
            }
        }
        flush(chunks, buffer, groupHeading);
        return chunks;
    }

    /**
     * 估算文本的 token 数（<b>启发式估算，不是精确 tokenizer</b>）。
     *
     * <p>规则：
     * <ul>
     *   <li>CJK 字符（汉字、假名、韩文、中文标点、全角标点）≈ 1 token/字；</li>
     *   <li>其余可见字符（英文字母、数字、ASCII 标点、emoji 等）≈ 4 字符/token，向上取整；</li>
     *   <li>空白（空格、换行、制表符、全角空格）不计 token。</li>
     * </ul>
     * <p>按 Unicode 码点计数而非 UTF-16 {@code char}：CJK 扩展 B 区与 emoji 是代理对，
     * 用 char 数会把 1 个汉字算成 2 个字符。
     *
     * <p>这个定义有一个对合并很有用的性质：用空白连接两段文本时估算值可加，
     * 所以「缓冲 + 下一段 ≤ maxTokens」可以直接用整数加法判断。
     *
     * @param text 待估算文本；{@code null} 或空串返回 0
     * @return 估算 token 数（非负）
     */
    public static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int cjk = 0;
        int other = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp)) {
                continue;
            }
            if (isCjk(cp)) {
                cjk++;
            } else {
                other++;
            }
        }
        return cjk + ceilDiv4(other);
    }

    // ───────────────────────── 内部实现 ─────────────────────────

    /** 把缓冲落成一块（缓冲为空则什么都不做）；块内段落用空行连接。 */
    private static void flush(List<TextChunk> chunks, List<String> buffer, String heading) {
        if (buffer.isEmpty()) {
            return;
        }
        chunks.add(new TextChunk(chunks.size(), heading, String.join("\n\n", buffer)));
        buffer.clear();
    }

    /**
     * 定长滑窗：窗口尽量装满到 {@code maxTokens}（估算 token），下一窗口起点从当前窗口末尾
     * 往回退到「估算 token ≤ overlapTokens 的最长后缀」，因此相邻窗口的重叠量 ≤ overlapTokens，
     * 满载时恰好等于 overlapTokens（非 CJK 文本会按 4 字符/token 取整）。
     *
     * <p>实现是纯字符扫描，不构造中间 token 数组：20 MB 的文本被按预算切分时也只走一两遍字符。
     * 窗口按码点切，不会把代理对劈成两半。
     */
    private List<String> slidingWindows(String text) {
        List<String> windows = new ArrayList<>();
        int length = text.length();
        int start = 0;
        while (start < length) {
            // 1) 从 start 向后贪心装到预算上限
            int end = start;
            int cjk = 0;
            int other = 0;
            while (end < length) {
                int cp = text.codePointAt(end);
                int nextCjk = cjk;
                int nextOther = other;
                if (!Character.isWhitespace(cp)) {
                    if (isCjk(cp)) {
                        nextCjk++;
                    } else {
                        nextOther++;
                    }
                }
                if (nextCjk + ceilDiv4(nextOther) > maxTokens) {
                    break;
                }
                cjk = nextCjk;
                other = nextOther;
                end += Character.charCount(cp);
            }
            // maxTokens ≥ 1 时，单个码点最重 1 token，至少能装下一个；兜底防止死循环
            if (end == start) {
                end = start + Character.charCount(text.codePointAt(start));
            }
            windows.add(text.substring(start, end));
            if (end >= length) {
                break;
            }
            // 2) 从 end 往回找重叠后缀（估算 ≤ overlapTokens 的最长后缀）
            int next = end;
            int suffixCjk = 0;
            int suffixOther = 0;
            while (next > start) {
                int cp = text.codePointBefore(next);
                int prevCjk = suffixCjk;
                int prevOther = suffixOther;
                if (!Character.isWhitespace(cp)) {
                    if (isCjk(cp)) {
                        prevCjk++;
                    } else {
                        prevOther++;
                    }
                }
                if (prevCjk + ceilDiv4(prevOther) > overlapTokens) {
                    break;
                }
                suffixCjk = prevCjk;
                suffixOther = prevOther;
                next -= Character.charCount(cp);
            }
            // overlapTokens < maxTokens 保证满载窗口（估算 = maxTokens）不会被整体当成重叠，
            // 因此 next > start 恒成立；再兜底一次，宁可重叠变小也不能原地打转。
            if (next <= start) {
                next = start + Character.charCount(text.codePointAt(start));
            }
            start = next;
        }
        return windows;
    }

    /** ceil(n / 4)，写成不溢出的形式（n + 3 在 n 接近 Integer.MAX_VALUE 时会溢出成负数）。 */
    private static int ceilDiv4(int n) {
        return n / 4 + (n % 4 == 0 ? 0 : 1);
    }

    /**
     * 是否算作 CJK 字符（约 1 token/字）。
     *
     * <p>覆盖：CJK 基本区与扩展 A–F、兼容表意文字、部首、CJK 标点（。、「」等）、
     * 平假名/片假名、韩文音节、全角标点与字母（，！？：等）。
     * 韩文 Jamo（U+1100–U+11FF）与半角片假名等冷门区段没有收——它们是极少数情况，
     * 宁可漏算成 4 字符/token 也不愿把无关区段误判成 CJK。
     */
    private static boolean isCjk(int cp) {
        return (cp >= 0x3400 && cp <= 0x4DBF)     // CJK 扩展 A
                || (cp >= 0x4E00 && cp <= 0x9FFF) // CJK 基本区
                || (cp >= 0xF900 && cp <= 0xFAFF) // CJK 兼容表意文字
                || (cp >= 0x20000 && cp <= 0x2FA1F) // CJK 扩展 B–F / 兼容补充
                || (cp >= 0x2E80 && cp <= 0x2EFF) // CJK 部首补充
                || (cp >= 0x2F00 && cp <= 0x2FDF) // 康熙部首
                || (cp >= 0x3000 && cp <= 0x303F) // CJK 标点（。、「」等）
                || (cp >= 0x3040 && cp <= 0x30FF) // 平假名、片假名
                || (cp >= 0x31F0 && cp <= 0x31FF) // 片假名扩展
                || (cp >= 0xAC00 && cp <= 0xD7AF) // 韩文音节
                || (cp >= 0xFF00 && cp <= 0xFFEF); // 全角标点/字母（，！？：等）
    }
}
