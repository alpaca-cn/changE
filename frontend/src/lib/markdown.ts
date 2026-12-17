/**
 * 轻量 Markdown 渲染器：**无依赖、先转义、再转换**。
 *
 * 为什么自己写：项目不引 markdown 库；模型输出里 `**加粗**`、`# 标题`、列表、代码块
 * 必须正常显示，但**绝不能**把模型输出的 HTML 直接交给 `v-html`（提示注入/模型胡说
 * 都可能带 `<script>`、`<img onerror>`）。
 *
 * 安全模型（按顺序）：
 * 1. 原始文本先 `escapeHtml`（`& < > " '` 全部转义），此时不存在任何可执行标签；
 * 2. 只识别白名单语法（标题/列表/引用/围栏代码/行内代码/粗斜体/链接/分隔线），
 *    生成固定白名单标签；
 * 3. 链接只允许 `http://` / `https://`，`javascript:` / `data:` / 相对地址等一律
 *    保留为纯文本；
 * 4. 代码块与行内代码的内容只转义，不再套用其它语法（先抽成占位符，最后还原）；
 * 5. 链接文本先转义、再按粗/斜体处理；href 用双引号包裹且值已转义。
 *
 * 流式渲染：每次 delta 把累计正文整体重新丢进来即可；未闭合的围栏代码块会一直
 * 渲染到文本末尾，未闭合的 `**` / `[链接](` 保持字面量，不会出现半截 HTML 标签。
 *
 * 覆盖范围（够聊天回答用，不追求 CommonMark 全量）：段落与换行、`**bold**` /
 * `*italic*` / `_italic_`、行内 `code`、围栏代码块（语言标识忽略）、无序/有序列表、
 * `#`~`###` 标题、`>` 引用、`[text](http(s)://...)`、`---` 分隔线。
 */

/** HTML 转义：`& < > " '` 全部处理。**任何**进入渲染器的文本都先过这一步。 */
export function escapeHtml(text: string): string {
  return text
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')
}

/** 去掉 NUL：它被内部用作占位符定界符，不能让原始输入伪造占位符。 */
function stripNul(text: string): string {
  return text.replace(/\u0000/g, '')
}

function normalizeSource(raw: string): string {
  return stripNul(typeof raw === 'string' ? raw : '').replace(/\r\n?/g, '\n')
}

/** 只允许 http/https 绝对地址。传入的是**已转义**的 URL，返回值可直接放 href。 */
function safeHref(escapedUrl: string): string | null {
  const url = escapedUrl.trim()
  if (!/^https?:\/\//i.test(url)) return null
  // 已转义的 URL 里不应再有控制字符；有就拒绝（也避免浏览器把控制字符吃掉后改变协议）
  if (/[\u0000-\u001f\u007f]/.test(url)) return null
  return url
}

/** 把 `**bold**` / `*italic*` / `_italic_` 转成标签。输入必须已 HTML 转义。 */
function applyEmphasis(text: string): string {
  let s = text
  // ***粗斜体*** / **粗体** / __粗体__
  s = s.replace(/\*\*\*([^\n]+?)\*\*\*/g, '<strong><em>$1</em></strong>')
  s = s.replace(/\*\*([^\n]+?)\*\*/g, '<strong>$1</strong>')
  s = s.replace(/__([^_\n]+?)__/g, '<strong>$1</strong>')
  // *斜体*：开闭星号内侧不能是空白，避免把 `2 * 3 * 4` 这种算式误当斜体
  s = s.replace(/\*([^*\s](?:[^*\n]*?[^*\s])?)\*/g, '<em>$1</em>')
  // _斜体_：要求两侧不是字母/数字/下划线，避免把 snake_case / workout_session 误伤
  s = s.replace(/(^|[^\w])_([^_\s](?:[^_\n]*?[^_\s])?)_(?=[^\w]|$)/g, '$1<em>$2</em>')
  return s
}

/** 还原占位符（可能嵌套：链接文本里带行内代码），多跑几轮直到不再变化。 */
function restoreTokens(text: string, tokens: string[]): string {
  let out = text
  for (let pass = 0; pass <= tokens.length; pass++) {
    const next = out.replace(/\u0000(\d+)\u0000/g, (match, index: string) => {
      return tokens[Number(index)] ?? match
    })
    if (next === out) return next
    out = next
  }
  return out
}

/**
 * 行内渲染：先整体转义，再依次抽取行内代码、抽取链接（仅 http/https）、
 * 套用粗/斜体，最后还原占位符。返回的是一段安全的 HTML。
 */
export function renderInline(raw: string): string {
  const escaped = escapeHtml(stripNul(raw))
  const tokens: string[] = []
  const stash = (html: string): string => `\u0000${tokens.push(html) - 1}\u0000`

  // 1) 行内代码：内容只转义，不再参与粗斜体/链接
  let s = escaped.replace(/`([^`\n]+)`/g, (_match, code: string) => stash(`<code>${code}</code>`))

  // 2) 链接：只有 http(s) 才生成 <a>；其它协议（javascript:/data:/相对路径）原样保留为文本
  s = s.replace(
    /\[([^\]\n]+)\]\(([^)\s]+)\)/g,
    (match, label: string, url: string) => {
      const href = safeHref(url)
      if (href === null) return match
      const text = applyEmphasis(label)
      return stash(
        `<a href="${href}" target="_blank" rel="noopener noreferrer">${text}</a>`,
      )
    },
  )

  // 3) 粗/斜体（占位符里没有 * 和 _，不会被误伤）
  s = applyEmphasis(s)

  // 4) 还原行内代码与链接
  return restoreTokens(s, tokens)
}

const FENCE_OPEN = /^\s{0,3}(`{3,})[^`]*$/
const FENCE_CLOSE = /^\s{0,3}(`{3,})\s*$/
const HEADING = /^\s{0,3}(#{1,3})\s+(.+?)\s*$/
const HR = /^\s{0,3}(?:-{3,}|\*{3,}|_{3,})\s*$/
const QUOTE = /^\s{0,3}>\s?/
const UL = /^\s{0,3}[-*+]\s+(.*)$/
const OL = /^\s{0,3}(\d+)\.\s+(.*)$/
const INDENTED = /^\s{2,}\S/

function isBlockStart(line: string): boolean {
  return (
    FENCE_OPEN.test(line) ||
    HEADING.test(line) ||
    HR.test(line) ||
    QUOTE.test(line) ||
    UL.test(line) ||
    OL.test(line)
  )
}

/**
 * 把一段 Markdown 渲染成安全 HTML（纯函数）。
 *
 * 输出只包含 `<p> <br> <strong> <em> <code> <pre> <ul> <ol> <li> <h1>~<h3>
 * <blockquote> <a> <hr>` 这些固定标签；文字内容全部来自转义后的源文本。
 */
export function renderMarkdown(raw: string): string {
  const source = normalizeSource(raw)
  if (source.trim() === '') return ''
  const lines = source.split('\n')
  const out: string[] = []
  let i = 0

  while (i < lines.length) {
    const line = lines[i]

    // 空行：跳过分组
    if (line.trim() === '') {
      i += 1
      continue
    }

    // 围栏代码块：``` 开头；语言标识忽略；未闭合（流式中）一直吃到结尾
    const fence = line.match(FENCE_OPEN)
    if (fence !== null) {
      const fenceLen = fence[1].length
      const codeLines: string[] = []
      i += 1
      while (i < lines.length) {
        const close = lines[i].match(FENCE_CLOSE)
        if (close !== null && close[1].length >= fenceLen) {
          i += 1
          break
        }
        codeLines.push(lines[i])
        i += 1
      }
      out.push(`<pre><code>${escapeHtml(codeLines.join('\n'))}</code></pre>`)
      continue
    }

    // 标题 # ~ ###
    const heading = line.match(HEADING)
    if (heading !== null) {
      const level = heading[1].length
      // 允许 `# 标题 #` 这种收尾 #，但 `# C#` 里的 # 要保留
      const content = heading[2].replace(/\s+#+\s*$/, '')
      out.push(`<h${level}>${renderInline(content)}</h${level}>`)
      i += 1
      continue
    }

    // 分隔线 --- / *** / ___
    if (HR.test(line)) {
      out.push('<hr />')
      i += 1
      continue
    }

    // 引用：连续 > 行合并成一个 blockquote
    if (QUOTE.test(line)) {
      const quoteLines: string[] = []
      while (i < lines.length && QUOTE.test(lines[i])) {
        quoteLines.push(lines[i].replace(QUOTE, ''))
        i += 1
      }
      const inner = quoteLines.map((l) => renderInline(l)).join('<br>')
      out.push(`<blockquote><p>${inner}</p></blockquote>`)
      continue
    }

    // 列表：无序 - / * / +，有序 1. ；连续的同类项合成一个列表
    const unorderedStart = line.match(UL)
    const orderedStart = line.match(OL)
    if (unorderedStart !== null || orderedStart !== null) {
      const ordered = orderedStart !== null
      const startNum = orderedStart !== null ? Number(orderedStart[1]) : 1
      const items: string[] = []
      while (i < lines.length) {
        const item = ordered ? lines[i].match(OL) : lines[i].match(UL)
        if (item === null) break
        // 无序项 content 在 [1]；有序项编号在 [1]、content 在 [2]
        let content = item[2] ?? item[1] ?? ''
        i += 1
        // 缩进续行并进当前项（不把嵌套列表/新列表项吞掉）
        while (
          i < lines.length &&
          INDENTED.test(lines[i]) &&
          !UL.test(lines[i]) &&
          !OL.test(lines[i])
        ) {
          content += `\n${lines[i].trim()}`
          i += 1
        }
        items.push(
          `<li>${content
            .split('\n')
            .map((part) => renderInline(part))
            .join('<br>')}</li>`,
        )
      }
      const tag = ordered ? 'ol' : 'ul'
      const startAttr = ordered && startNum !== 1 ? ` start="${startNum}"` : ''
      out.push(`<${tag}${startAttr}>${items.join('')}</${tag}>`)
      continue
    }

    // 段落：连续非空、非块起始行；行内单换行转 <br>
    const para: string[] = []
    while (i < lines.length) {
      const l = lines[i]
      if (l.trim() === '') break
      if (para.length > 0 && isBlockStart(l)) break
      para.push(l)
      i += 1
    }
    out.push(`<p>${para.map((l) => renderInline(l)).join('<br>')}</p>`)
  }

  return out.join('')
}
