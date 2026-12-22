import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createMemoryHistory, createRouter } from 'vue-router'
import { installFetchMock } from '../api/__testing__/fetch-mock'
import { setToken } from '../api/token'
import { escapeHtml, renderMarkdown } from '../lib/markdown'
import { currentUser, resetAuthState } from '../stores/session'
import AgentView from './AgentView.vue'
import agentViewSource from './AgentView.vue?raw'
import {
  formatElapsed,
  formatReferenceScore,
  formatSessionTime,
  isReferenceLong,
  summarizeText,
  titleFromMessage,
  toolDisplayName,
  toolStatusText,
  toolsFromHistory,
} from './agent-chat-store'
import type { AgentSession } from '../api/agent'

/**
 * 智能体对话页测试。
 *
 * 两层替身：
 * - HTTP：项目统一的 `installFetchMock`（按「方法 + 路径」分派）；
 * - WebSocket：在 `globalThis.WebSocket` 上塞一个可控假类，记录 URL 与发出的帧，
 *   并手动触发 open / message / error / close。
 *
 * 覆盖：首屏会话加载、WS 建连与流式事件（start/tool/tool_result/delta/done/error）、
 * 停止、断线未完成与重连、连接/发送失败降级非流式、会话切换/新建/删除确认、
 * 生成中禁止切换、撤销、图片、Enter/Shift+Enter、未配置空态与角色差异。
 */

vi.mock('../lib/image', () => ({
  toImageDataUrl: vi.fn(async () => 'data:image/jpeg;base64,AAAA'),
}))
import { toImageDataUrl } from '../lib/image'
vi.mock('../lib/file', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../lib/file')>()
  return { ...actual, fileToAttachment: vi.fn() }
})
import { fileToAttachment } from '../lib/file'

const invokeMock = installFetchMock()

interface Req {
  method: string
  path: string
  body?: string
}

type Payload = { status: number; body: unknown }
type Reply = Payload | 'reject' | ((r: Req) => Payload | Promise<Payload>)
type Matcher = string | ((r: Req) => boolean)
type Rule = [Matcher, Reply]

/** 「方法 + 路径」精确匹配；path 后允许带查询串。 */
const on = (method: string, path: string) => (r: Req) =>
  r.method === method && (r.path === path || r.path.startsWith(`${path}?`))

const isMessages = (r: Req) =>
  r.method === 'GET' && /^\/api\/agent\/sessions\/\d+\/messages$/.test(r.path.split('?')[0])

function sessionIdOf(r: Req): number {
  return Number(r.path.split('?')[0].split('/')[4])
}

function dispatch(rules: Rule[]) {
  invokeMock.mockReset()
  invokeMock.mockImplementation(async (_cmd: unknown, args: unknown) => {
    const req = args as Req
    for (const [matcher, reply] of rules) {
      const hit =
        typeof matcher === 'function'
          ? matcher(req)
          : req.path === matcher || req.path.startsWith(`${matcher}?`)
      if (!hit) continue
      if (reply === 'reject') throw new Error('连不上后端 127.0.0.1:1：拒绝连接')
      const resolved = typeof reply === 'function' ? await reply(req) : reply
      return {
        status: resolved.status,
        body: typeof resolved.body === 'string' ? resolved.body : JSON.stringify(resolved.body),
      }
    }
    throw new Error(`测试没有为 ${req.method} ${req.path} 准备应答`)
  })
}

function reqs(): Req[] {
  return invokeMock.mock.calls.map((c) => c[1] as unknown as Req)
}

function paths(): string[] {
  return reqs().map((r) => r.path)
}

function jsonBody(r: Req): Record<string, unknown> {
  return JSON.parse(r.body ?? '{}') as Record<string, unknown>
}

/** 可控 WebSocket 假类。 */
class FakeWebSocket {
  static instances: FakeWebSocket[] = []
  static throwOnConstruct = false
  static readonly CONNECTING = 0
  static readonly OPEN = 1
  static readonly CLOSING = 2
  static readonly CLOSED = 3

  readonly CONNECTING = 0
  readonly OPEN = 1
  readonly CLOSING = 2
  readonly CLOSED = 3
  readonly url: string
  readyState = 0
  onopen: ((ev: Event) => void) | null = null
  onmessage: ((ev: MessageEvent) => void) | null = null
  onerror: ((ev: Event) => void) | null = null
  onclose: ((ev: CloseEvent) => void) | null = null
  sent: string[] = []
  closeCalls = 0
  throwOnSend = false

  constructor(url: string) {
    if (FakeWebSocket.throwOnConstruct) throw new Error('WebSocket 不可用')
    this.url = url
    FakeWebSocket.instances.push(this)
  }

  send(data: string): void {
    if (this.throwOnSend) throw new Error('send 失败')
    if (this.readyState !== 1) throw new Error('WebSocket is not open')
    this.sent.push(data)
  }

  close(): void {
    this.closeCalls += 1
    this.readyState = 3
  }

  open(): void {
    this.readyState = 1
    this.onopen?.(new Event('open'))
  }

  emit(frame: unknown): void {
    this.onmessage?.({ data: JSON.stringify(frame) } as MessageEvent)
  }

  /** 连接阶段/传输层错误（随后浏览器通常还会给 onclose；这里只触发 onerror）。 */
  fail(): void {
    this.onerror?.(new Event('error'))
  }

  /** 服务端/网络侧关闭：非主动 close。 */
  serverClose(code = 1006, reason = ''): void {
    this.readyState = 3
    this.onclose?.({ code, reason, wasClean: false } as CloseEvent)
  }

  frames(): Array<Record<string, unknown>> {
    return this.sent.map((s) => JSON.parse(s) as Record<string, unknown>)
  }
}

const CONFIGURED = { configured: true, model: 'deepseek-chat', baseUrl: 'https://api.deepseek.com/v1' }
const NOT_CONFIGURED = { configured: false, model: '', baseUrl: '' }

function makeSession(overrides: Partial<AgentSession> = {}): AgentSession {
  return {
    id: 11,
    title: '这周练得怎么样',
    createdAt: '2026-12-16T10:00:00',
    updatedAt: new Date().toISOString(),
    messageCount: 2,
    ...overrides,
  }
}

function pageOf(items: unknown[], total = items.length) {
  return { items, total, page: 1, size: 50 }
}

interface MountOpts {
  config?: unknown
  sessions?: AgentSession[]
  messages?: Record<number, unknown>
  rules?: Rule[]
  role?: string
  token?: string | null
}

let active: { unmount(): void } | null = null
let realWebSocket: typeof WebSocket

async function mountAgent(opts: MountOpts = {}) {
  const state = {
    config: opts.config ?? CONFIGURED,
    sessions: opts.sessions ?? [],
    messages: opts.messages ?? {},
  }
  currentUser.value = {
    id: 1,
    email: 'tester@example.com',
    nickname: '测试用户',
    role: opts.role ?? 'USER',
  }
  setToken(opts.token === undefined ? 'test-access-token' : opts.token)
  const rules: Rule[] = [
    ...(opts.rules ?? []),
    [on('GET', '/api/agent/config'), () => ({ status: 200, body: state.config })],
    [on('GET', '/api/agent/sessions'), () => ({ status: 200, body: state.sessions })],
    [
      isMessages,
      (req: Req) => {
        const page = state.messages[sessionIdOf(req)]
        if (page === undefined) return { status: 200, body: { items: [], total: 0, page: 1, size: 50 } }
        return { status: 200, body: page }
      },
    ],
  ]
  dispatch(rules)
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/agent', component: { template: '<div/>' } },
      { path: '/settings', component: { template: '<div/>' } },
    ],
  })
  router.push('/agent')
  await router.isReady()
  const w = mount(AgentView, { global: { plugins: [router] } })
  active = w
  await flushPromises()
  return {
    w,
    router,
    state,
    socket: (index = 0) => FakeWebSocket.instances[index],
    lastSocket: () => FakeWebSocket.instances[FakeWebSocket.instances.length - 1],
  }
}

beforeEach(() => {
  invokeMock.reset()
  invokeMock.mockReset()
  resetAuthState()
  FakeWebSocket.instances = []
  FakeWebSocket.throwOnConstruct = false
  realWebSocket = globalThis.WebSocket
  globalThis.WebSocket = FakeWebSocket as unknown as typeof WebSocket
  vi.mocked(toImageDataUrl).mockReset()
  vi.mocked(toImageDataUrl).mockResolvedValue('data:image/jpeg;base64,AAAA')
  vi.mocked(fileToAttachment).mockReset()
})

afterEach(() => {
  active?.unmount()
  active = null
  globalThis.WebSocket = realWebSocket
  resetAuthState()
  vi.useRealTimers()
  vi.restoreAllMocks()
  invokeMock.reset()
  invokeMock.mockReset()
})

// ── 首屏与连接 ─────────────────────────────────────────────────────

describe('智能体对话页 · 首屏与连接', () => {
  it('挂载即连接 WS（URL 带 token），加载会话并默认选中最近一条与消息', async () => {
    const s1 = makeSession({ id: 11, title: '这周练得怎么样', messageCount: 2 })
    const s2 = makeSession({
      id: 12,
      title: '深蹲膝盖疼',
      updatedAt: '2026-12-16T09:10:00',
      messageCount: 4,
    })
    const { w, socket } = await mountAgent({
      sessions: [s1, s2],
      messages: {
        11: pageOf([
          {
            id: 1,
            role: 'user',
            content: '这周练得怎么样',
            toolCalls: null,
            references: [],
            elapsedMs: null,
            createdAt: '2026-12-17T10:00:00',
          },
          {
            id: 2,
            role: 'assistant',
            content: '本周练了 3 次。',
            toolCalls: ['search_exercises'],
            references: [
              {
                documentId: 3,
                fileName: '训练笔记.txt',
                content: '每周三练，胸背腿分化。',
                score: 0.0328,
              },
            ],
            elapsedMs: 4200,
            createdAt: '2026-12-17T10:00:04',
          },
        ]),
      },
    })

    const ws = socket()
    expect(ws).toBeDefined()
    expect(ws.url).toContain('/ws/agent?token=test-access-token')
    // 首次连接用页面 host 拼 ws(s) 地址
    expect(ws.url).toMatch(/^ws:\/\/[^/]+\/ws\/agent\?token=test-access-token$/)
    expect(w.find('.composer-input').attributes('disabled')).toBeUndefined()
    expect(paths()).toEqual(
      expect.arrayContaining([
        '/api/agent/config',
        '/api/agent/sessions',
        '/api/agent/sessions/11/messages?page=1&size=50',
      ]),
    )

    // 侧栏：两条会话、最近一条高亮、标题 / 相对时间 / 条数
    const items = w.findAll('.session-item')
    expect(items).toHaveLength(2)
    expect(items[0].classes()).toContain('active')
    expect(items[0].attributes('aria-current')).toBe('true')
    expect(items[0].find('.session-title').text()).toBe('这周练得怎么样')
    expect(items[0].find('.session-time').text()).toBe('刚刚')
    expect(items[0].text()).toContain('2 条')
    expect(items[1].classes()).not.toContain('active')
    expect(items[1].text()).toContain('深蹲膝盖疼')
    expect(w.find('.chat-title').text()).toBe('这周练得怎么样')

    // 消息：用户 + 助手 + 历史工具 + 参考来源 + 用时
    expect(w.find('.msg.user').text()).toContain('这周练得怎么样')
    const ai = w.find('.msg.assistant')
    expect(ai.find('.text').text()).toContain('本周练了 3 次。')
    expect(ai.find('.tool-chip').text()).toContain('找动作')
    expect(ai.find('.tool-chip').text()).toContain('已调用')
    expect(ai.find('.refs').text()).toContain('参考来源')
    expect(ai.find('.ref-file').text()).toBe('训练笔记.txt')
    expect(ai.find('.ref-snippet').text()).toContain('每周三练')
    expect(ai.find('.ref-score').text()).toContain('0.0328')
    expect(ai.find('.msg-elapsed').text()).toContain('用时 4.2 秒')
  })

  it('无会话时显示欢迎空态（开始新对话），输入框直接可用', async () => {
    const { w } = await mountAgent({ sessions: [] })
    const empty = w.find('.empty-state')
    expect(empty.text()).toContain('开始新对话')
    expect(empty.text()).toContain('今天想聊点什么')
    // 建议词可点，点了填进输入框
    await w.findAll('.suggestion')[0].trigger('click')
    expect((w.find('.composer-input').element as HTMLTextAreaElement).value).toBe(
      '今天卧推 60 公斤做了 3 组，每组 8 个',
    )
    expect(w.find('.composer-input').attributes('disabled')).toBeUndefined()
    // 空输入不能发：发出去之前按钮是禁用的
    await w.find('.composer-input').setValue('')
    expect(w.find('.send-btn').attributes('disabled')).toBeDefined()
  })

  it('组件卸载时主动关闭 WebSocket', async () => {
    const { w, socket } = await mountAgent({ sessions: [] })
    const ws = socket()
    w.unmount()
    active = null
    expect(ws.closeCalls).toBe(1)
  })

  it('侧栏可收起/展开；窄屏（<900px）默认收起', async () => {
    const { w } = await mountAgent({ sessions: [] })
    expect(w.find('.layout').classes()).not.toContain('sidebar-hidden')
    expect(w.find('.sidebar-toggle').attributes('aria-expanded')).toBe('true')
    await w.find('.sidebar-toggle').trigger('click')
    expect(w.find('.layout').classes()).toContain('sidebar-hidden')
    expect(w.find('.sidebar-toggle').attributes('aria-expanded')).toBe('false')
    await w.find('.sidebar-toggle').trigger('click')
    expect(w.find('.layout').classes()).not.toContain('sidebar-hidden')

    // 窄屏：matchMedia 报 matches → 初次挂载即收起，点一下展开
    active?.unmount()
    active = null
    const original = window.matchMedia
    const stub = vi.fn((query: string) => ({
      matches: query.includes('900'),
      media: query,
      onchange: null,
      addListener: vi.fn(),
      removeListener: vi.fn(),
      addEventListener: vi.fn(),
      removeEventListener: vi.fn(),
      dispatchEvent: vi.fn(),
    })) as unknown as typeof window.matchMedia
    Object.defineProperty(window, 'matchMedia', { value: stub, configurable: true, writable: true })
    try {
      const { w: narrow } = await mountAgent({ sessions: [] })
      expect(narrow.find('.layout').classes()).toContain('sidebar-hidden')
      await narrow.find('.sidebar-toggle').trigger('click')
      expect(narrow.find('.layout').classes()).not.toContain('sidebar-hidden')
      expect(narrow.find('.session-sidebar').exists()).toBe(true)
    } finally {
      if (original === undefined) {
        // @ts-expect-error jsdom 原本没有 matchMedia，删回原样
        delete window.matchMedia
      } else {
        Object.defineProperty(window, 'matchMedia', {
          value: original,
          configurable: true,
          writable: true,
        })
      }
    }
  })
})

// ── 流式对话 ───────────────────────────────────────────────────────

describe('智能体对话页 · 流式对话', () => {
  it('新对话发送：chat 帧省略 sessionId；start 后侧栏出现并选中；tool/delta/done 全程渲染', async () => {
    const { w, socket, state } = await mountAgent({ sessions: [] })
    const ws = socket()
    ws.open()

    await w.find('.composer-input').setValue('深蹲膝盖疼怎么办')
    await w.find('.send-btn').trigger('click')
    await flushPromises()

    // 帧：新会话不带 sessionId（后端在 start 里回 sessionId）
    expect(ws.frames()).toEqual([{ type: 'chat', message: '深蹲膝盖疼怎么办' }])
    // 发送后：输入清空、用户消息上屏、助手占位、发送→停止
    expect((w.find('.composer-input').element as HTMLTextAreaElement).value).toBe('')
    expect(w.findAll('.msg.user')).toHaveLength(1)
    expect(w.find('.msg.user').text()).toContain('深蹲膝盖疼怎么办')
    const pending = w.find('.msg.assistant')
    expect(pending.classes()).toContain('pending')
    expect(pending.text()).toContain('正在思考')
    expect(w.find('.send-btn').exists()).toBe(false)
    expect(w.find('.stop-btn').exists()).toBe(true)
    expect(w.find('.stop-btn').attributes('disabled')).toBeUndefined()
    // 生成中禁止再发：再点回车不会多出 chat 帧
    await w.find('.composer-input').trigger('keydown', { key: 'Enter' })
    await flushPromises()
    expect(ws.frames()).toHaveLength(1)

    // start：新会话出现在侧栏并选中（不预建空会话，start 回来才认）
    ws.emit({ type: 'start', generationId: 'g-1', sessionId: 77, userMessageId: 900 })
    await flushPromises()
    const items = w.findAll('.session-item')
    expect(items).toHaveLength(1)
    expect(items[0].text()).toContain('深蹲膝盖疼怎么办')
    expect(items[0].classes()).toContain('active')
    expect(w.find('.chat-title').text()).toBe('深蹲膝盖疼怎么办')
    expect(reqs().some((r) => r.method === 'POST' && r.path === '/api/agent/sessions')).toBe(false)

    // tool：执行中…
    ws.emit({ type: 'tool', name: 'search_knowledge', args: { query: '深蹲 膝盖' } })
    await flushPromises()
    expect(w.find('.tool-chip').text()).toBe('检索知识库 · 执行中…')
    expect(w.find('.tool-chip').classes()).toContain('tool-running')

    // tool_result：命中条数
    ws.emit({ type: 'tool_result', name: 'search_knowledge', hits: 3 })
    await flushPromises()
    expect(w.find('.tool-chip').text()).toBe('检索知识库 · 命中 3 条')
    expect(w.find('.tool-chip').classes()).toContain('tool-done')

    // delta：逐段追加，换行保留
    ws.emit({ type: 'delta', content: '根据你的体检报告，' })
    ws.emit({ type: 'delta', content: '建议减少深蹲负荷。\n先休息一周。' })
    await flushPromises()
    const aiText = w.find('.msg.assistant .text').text()
    expect(aiText).toContain('根据你的体检报告，建议减少深蹲负荷。')
    expect(aiText).toContain('先休息一周。')
    // 助手正文走 Markdown：单换行渲染成 <br>，而不是依赖 white-space: pre-wrap
    expect(w.find('.msg.assistant .text').html()).toContain('<br>')
    expect(w.find('.msg.assistant').classes()).toContain('pending')

    // 后端刷新后的会话列表（done 后会再拉一次）
    state.sessions = [
      {
        id: 77,
        title: '深蹲膝盖疼怎么办',
        createdAt: '2026-12-17T12:00:00',
        updatedAt: '2026-12-17T12:00:00',
        messageCount: 2,
      },
    ]
    const longContent =
      '膝关节半月板轻度磨损，建议减少深蹲负荷并加强股四头肌训练。'.repeat(4)
    ws.emit({
      type: 'done',
      generationId: 'g-1',
      sessionId: 77,
      messageId: 901,
      elapsedMs: 4200,
      tools: ['search_knowledge'],
      references: [
        { documentId: 5, fileName: '体检报告.pdf', content: longContent, score: 0.0328 },
      ],
      stopped: false,
    })
    await flushPromises()

    // 结束发送态
    expect(w.find('.send-btn').exists()).toBe(true)
    expect(w.find('.stop-btn').exists()).toBe(false)
    const ai = w.find('.msg.assistant')
    expect(ai.classes()).not.toContain('pending')
    // 参考来源：标题 + 文件名 + 分数 + 摘要 + 展开全文
    const refs = w.find('.refs')
    expect(refs.text()).toContain('参考来源')
    expect(refs.find('.ref-file').text()).toBe('体检报告.pdf')
    expect(refs.find('.ref-score').text()).toContain('0.0328')
    const snippet = refs.find('.ref-snippet').text()
    expect(snippet).toContain('…')
    expect(snippet.length).toBeLessThan(longContent.length)
    expect(refs.find('.ref-toggle').text()).toBe('展开全文')
    await refs.find('.ref-toggle').trigger('click')
    expect(w.find('.ref-snippet').text()).toContain(longContent)
    expect(w.find('.ref-toggle').text()).toBe('收起全文')
    // 用时 / 停止标记
    expect(ai.find('.msg-elapsed').text()).toContain('用时 4.2 秒')
    expect(ai.find('.msg-stopped').exists()).toBe(false)
    expect(ai.find('.msg-incomplete').exists()).toBe(false)
    // done 后刷新会话列表：标题与条数来自服务端
    expect(w.findAll('.session-item')[0].text()).toContain('2 条')
    expect(paths().filter((p) => p === '/api/agent/sessions').length).toBeGreaterThanOrEqual(2)
  })

  it('已选会话发送：chat 帧带 sessionId；停止发 stop 帧并等 done；stopped 保留内容并标已停止', async () => {
    const { w, socket } = await mountAgent({ sessions: [makeSession({ id: 11 })] })
    const ws = socket()
    ws.open()

    await w.find('.composer-input').setValue('继续')
    await w.find('.send-btn').trigger('click')
    await flushPromises()
    expect(ws.frames()).toEqual([{ type: 'chat', message: '继续', sessionId: 11 }])

    ws.emit({ type: 'start', generationId: 'g-2', sessionId: 11, userMessageId: 910 })
    ws.emit({ type: 'delta', content: '正在回答的部分' })
    await flushPromises()
    expect(w.find('.msg.assistant').text()).toContain('正在回答的部分')

    // 点停止：发 stop 帧（带当前 generationId），发送态不立刻结束
    await w.find('.stop-btn').trigger('click')
    await flushPromises()
    expect(ws.frames()).toContainEqual({ type: 'stop', generationId: 'g-2' })
    expect(w.find('.stop-btn').exists()).toBe(true)
    expect(w.find('.stop-btn').text()).toContain('正在停止')
    expect(w.find('.stop-btn').attributes('disabled')).toBeDefined()

    // 等 done(stopped=true) 才恢复可发送；已生成内容保留
    ws.emit({
      type: 'done',
      generationId: 'g-2',
      sessionId: 11,
      messageId: 911,
      elapsedMs: 800,
      tools: [],
      references: [],
      stopped: true,
    })
    await flushPromises()
    const ai = w.find('.msg.assistant')
    expect(ai.text()).toContain('正在回答的部分')
    expect(ai.find('.msg-stopped').text()).toBe('已停止')
    expect(ai.find('.msg-elapsed').text()).toContain('用时 0.8 秒')
    expect(w.find('.stop-btn').exists()).toBe(false)
    expect(w.find('.send-btn').exists()).toBe(true)
  })

  it('start 还没到就点停止：先记下，start 回来补发 stop 帧', async () => {
    const { w, socket } = await mountAgent({ sessions: [makeSession({ id: 11 })] })
    const ws = socket()
    ws.open()
    await w.find('.composer-input').setValue('你好')
    await w.find('.send-btn').trigger('click')
    await flushPromises()

    await w.find('.stop-btn').trigger('click')
    await flushPromises()
    // 还没有 generationId：不能发空 stop
    expect(ws.frames().some((f) => f.type === 'stop')).toBe(false)
    expect(w.find('.stop-btn').text()).toContain('正在停止')

    ws.emit({ type: 'start', generationId: 'g-3', sessionId: 11, userMessageId: 1 })
    await flushPromises()
    expect(ws.frames()).toContainEqual({ type: 'stop', generationId: 'g-3' })

    ws.emit({
      type: 'done',
      generationId: 'g-3',
      sessionId: 11,
      messageId: 0,
      elapsedMs: 100,
      tools: [],
      references: [],
      stopped: true,
    })
    await flushPromises()
    expect(w.find('.msg.assistant').find('.msg-stopped').exists()).toBe(true)
  })

  it('工具失败与其它工具名：chip 显示失败原因 / 原样名 / 完成', async () => {
    const { w, socket } = await mountAgent({ sessions: [makeSession({ id: 11 })] })
    const ws = socket()
    ws.open()
    await w.find('.composer-input').setValue('查一下')
    await w.find('.send-btn').trigger('click')
    await flushPromises()

    ws.emit({ type: 'start', generationId: 'g-4', sessionId: 11, userMessageId: 1 })
    ws.emit({ type: 'tool', name: 'search_knowledge', args: {} })
    await flushPromises()
    expect(w.find('.tool-chip').text()).toBe('检索知识库 · 执行中…')

    ws.emit({ type: 'tool_result', name: 'search_knowledge', error: '知识库暂时不可用' })
    await flushPromises()
    const chip = w.find('.tool-chip')
    expect(chip.text()).toBe('检索知识库 · 失败：知识库暂时不可用')
    expect(chip.classes()).toContain('tool-error')

    // 已收录的工具名显示中文（P7 起全部工具都有中文名）
    ws.emit({ type: 'tool', name: 'record_workout', args: {} })
    await flushPromises()
    expect(w.findAll('.tool-chip')[1].text()).toBe('记训练 · 执行中…')
    ws.emit({ type: 'tool_result', name: 'record_workout' })
    await flushPromises()
    expect(w.findAll('.tool-chip')[1].text()).toBe('记训练 · 完成')

    // 没有 tool_result 就 done（例如被停止/服务端简化）：运行中的 chip 收尾为完成，不卡在「执行中…」
    ws.emit({ type: 'tool', name: 'search_knowledge', args: {} })
    await flushPromises()
    expect(w.findAll('.tool-chip')[2].text()).toBe('检索知识库 · 执行中…')
    ws.emit({
      type: 'done',
      generationId: 'g-4',
      sessionId: 11,
      messageId: 0,
      elapsedMs: 300,
      tools: ['search_knowledge'],
      references: [],
      stopped: false,
    })
    await flushPromises()
    expect(w.findAll('.tool-chip')[2].text()).toBe('检索知识库 · 完成')
    expect(w.findAll('.tool-chip')[2].classes()).toContain('tool-done')
  })

  it('WS error 时挂起的工具事件收尾为失败，不卡在「执行中…」', async () => {
    const { w, socket } = await mountAgent({ sessions: [makeSession({ id: 11 })] })
    const ws = socket()
    ws.open()
    await w.find('.composer-input').setValue('查一下')
    await w.find('.send-btn').trigger('click')
    await flushPromises()

    ws.emit({ type: 'start', generationId: 'g-t', sessionId: 11, userMessageId: 1 })
    ws.emit({ type: 'tool', name: 'search_knowledge', args: {} })
    await flushPromises()
    expect(w.find('.tool-chip').text()).toBe('检索知识库 · 执行中…')

    ws.emit({ type: 'error', message: '模型服务超时' })
    await flushPromises()
    expect(w.find('.tool-chip').text()).toBe('检索知识库 · 失败：未返回结果')
    expect(w.find('.tool-chip').classes()).toContain('tool-error')
    // 有工具事件（正文还为空）时保留气泡，让工具状态有处可显示
    expect(w.find('.msg.assistant').exists()).toBe(true)
    expect(w.find('.msg.error').text()).toContain('模型服务超时')
  })

  it('WS error：错误显示在对话流里，保留用户消息与已生成部分，并结束发送态', async () => {
    const { w, socket } = await mountAgent({ sessions: [makeSession({ id: 11 })] })
    const ws = socket()
    ws.open()
    await w.find('.composer-input').setValue('帮我记一下')
    await w.find('.send-btn').trigger('click')
    await flushPromises()

    ws.emit({ type: 'start', generationId: 'g-5', sessionId: 11, userMessageId: 1 })
    ws.emit({ type: 'delta', content: '好的，我先' })
    await flushPromises()
    ws.emit({ type: 'error', message: '模型服务超时' })
    await flushPromises()

    expect(w.find('.msg.error').text()).toContain('模型服务超时')
    expect(w.find('.msg.assistant').text()).toContain('好的，我先')
    expect(w.find('.msg.user').text()).toContain('帮我记一下')
    expect(w.find('.send-btn').exists()).toBe(true)
    expect(w.find('.stop-btn').exists()).toBe(false)
  })

  it('WS error 且还没有任何内容：不留空气泡，只显示错误与用户消息', async () => {
    const { w, socket } = await mountAgent({ sessions: [] })
    const ws = socket()
    ws.open()
    await w.find('.composer-input').setValue('你好')
    await w.find('.send-btn').trigger('click')
    await flushPromises()

    ws.emit({ type: 'error', message: '管理员还没有配置模型，请联系管理员在「设置」里配置' })
    await flushPromises()

    expect(w.findAll('.msg.assistant')).toHaveLength(0)
    expect(w.find('.msg.error').text()).toContain('管理员还没有配置模型')
    expect(w.find('.msg.user').text()).toContain('你好')
    expect(w.find('.send-btn').exists()).toBe(true)
  })

  it('生成中断线：保留已生成部分、标未完成并提示；下次发送新建连接', async () => {
    const { w, socket } = await mountAgent({ sessions: [makeSession({ id: 11 })] })
    const ws = socket()
    ws.open()
    await w.find('.composer-input').setValue('第一问')
    await w.find('.send-btn').trigger('click')
    await flushPromises()
    ws.emit({ type: 'start', generationId: 'g-6', sessionId: 11, userMessageId: 1 })
    ws.emit({ type: 'delta', content: '已经生成的部分' })
    await flushPromises()

    // 服务端/网络侧断开（非主动 close）
    ws.serverClose(1006, 'network lost')
    await flushPromises()

    const ai = w.find('.msg.assistant')
    expect(ai.text()).toContain('已经生成的部分')
    expect(ai.classes()).toContain('incomplete')
    expect(ai.find('.msg-incomplete').text()).toBe('未完成')
    expect(w.find('.msg.notice').text()).toContain('连接断开，回答可能不完整，已保存部分')
    expect(w.find('.send-btn').exists()).toBe(true)
    expect(w.find('.stop-btn').exists()).toBe(false)
    // 断线不降级（否则会重复生成）
    expect(reqs().some((r) => r.method === 'POST' && r.path === '/api/agent/chat')).toBe(false)

    // 下一次发送：socket 已断开 → 新建连接，等 open 后再发 chat 帧
    await w.find('.composer-input').setValue('第二问')
    await w.find('.send-btn').trigger('click')
    await flushPromises()
    expect(FakeWebSocket.instances).toHaveLength(2)
    const ws2 = FakeWebSocket.instances[1]
    expect(ws2.url).toContain('/ws/agent?token=test-access-token')
    expect(ws2.frames()).toEqual([]) // 还在 connecting，不能硬发
    ws2.open()
    await flushPromises()
    expect(ws2.frames()).toEqual([{ type: 'chat', message: '第二问', sessionId: 11 }])

    // 收尾
    ws2.emit({ type: 'start', generationId: 'g-7', sessionId: 11, userMessageId: 2 })
    ws2.emit({ type: 'delta', content: '第二次回答' })
    ws2.emit({
      type: 'done',
      generationId: 'g-7',
      sessionId: 11,
      messageId: 3,
      elapsedMs: 500,
      tools: [],
      references: [],
      stopped: false,
    })
    await flushPromises()
    expect(w.findAll('.msg.assistant')).toHaveLength(2)
    expect(w.findAll('.msg.assistant')[1].text()).toContain('第二次回答')
  })

  it('chat 帧已发出但 start 前断线：不降级重发，提示连接断开并恢复可发送', async () => {
    const { w, socket } = await mountAgent({ sessions: [makeSession({ id: 11 })] })
    const ws = socket()
    ws.open()
    await w.find('.composer-input').setValue('你好')
    await w.find('.send-btn').trigger('click')
    await flushPromises()
    // 帧已经发出去了：服务端可能已落库/开始生成，不能再走非流式重发一遍
    expect(ws.frames()).toEqual([{ type: 'chat', message: '你好', sessionId: 11 }])

    ws.serverClose(1006, 'gone')
    await flushPromises()

    expect(w.findAll('.msg.user')).toHaveLength(1)
    expect(w.findAll('.msg.assistant')).toHaveLength(0) // 还没生成内容：不留空气泡
    expect(w.find('.msg.notice').text()).toContain('连接断开，回答可能不完整，已保存部分')
    expect(w.find('.send-btn').exists()).toBe(true)
    expect(reqs().some((r) => r.method === 'POST' && r.path === '/api/agent/chat')).toBe(false)
  })
})

// ── 降级 ───────────────────────────────────────────────────────────

describe('智能体对话页 · WebSocket 失败降级非流式', () => {
  it('新对话降级：先 POST /api/agent/sessions 建会话，再带新 sessionId 调 chat；列表更新并选中', async () => {
    FakeWebSocket.throwOnConstruct = true
    let liveSessions: AgentSession[] = []
    const created: AgentSession = {
      id: 88,
      title: '你好',
      createdAt: '2026-12-17T12:00:00',
      updatedAt: '2026-12-17T12:00:00',
      messageCount: 0,
    }
    const { w } = await mountAgent({
      sessions: [],
      rules: [
        [on('GET', '/api/agent/sessions'), () => ({ status: 200, body: liveSessions })],
        [
          on('POST', '/api/agent/sessions'),
          (req) => {
            liveSessions = [created]
            const title = (JSON.parse(req.body ?? '{}') as { title?: string }).title
            return { status: 201, body: { ...created, title: title ?? created.title } }
          },
        ],
        [
          on('POST', '/api/agent/chat'),
          () => {
            // 后端落库后的会话：用户 + 助手共 2 条
            liveSessions = [{ ...created, messageCount: 2, updatedAt: '2026-12-17T12:00:05' }]
            return {
              status: 200,
              body: { reply: '降级回答', tools: ['search_knowledge'], sessionId: 88 },
            }
          },
        ],
      ],
    })
    expect(FakeWebSocket.instances).toHaveLength(0)

    await w.find('.composer-input').setValue('你好')
    await w.find('.send-btn').trigger('click')
    await flushPromises()

    // 1) 先建会话：title 取首条消息（与后端 titleFrom 同口径）
    const createCall = reqs().find((r) => r.method === 'POST' && r.path === '/api/agent/sessions')
    expect(createCall).toBeDefined()
    expect(jsonBody(createCall!)).toEqual({ title: '你好' })
    // 2) 再带新会话 id 调非流式 chat，而不是不带 sessionId 落进最近会话
    const chatCall = reqs().find((r) => r.method === 'POST' && r.path === '/api/agent/chat')
    expect(chatCall).toBeDefined()
    expect(jsonBody(chatCall!)).toEqual({ message: '你好', sessionId: 88 })
    // 顺序必须是：建会话 → chat
    const createIdx = reqs().findIndex(
      (r) => r.method === 'POST' && r.path === '/api/agent/sessions',
    )
    const chatIdx = reqs().findIndex((r) => r.method === 'POST' && r.path === '/api/agent/chat')
    expect(chatIdx).toBeGreaterThan(createIdx)

    // 用户消息只出现一次；助手占位被降级结果填上（不重复内容）
    expect(w.findAll('.msg.user')).toHaveLength(1)
    expect(w.findAll('.msg.assistant')).toHaveLength(1)
    const ai = w.find('.msg.assistant')
    expect(ai.find('.text').text()).toBe('降级回答')
    expect(ai.find('.tool-chip').text()).toBe('检索知识库 · 已调用')
    expect(w.find('.msg.error').exists()).toBe(false)
    expect(w.find('.msg.notice').exists()).toBe(false)
    expect(w.find('.send-btn').exists()).toBe(true)

    // 新建会话出现在侧栏、被选中，标题来自服务端，条数刷新为 2
    const items = w.findAll('.session-item')
    expect(items).toHaveLength(1)
    expect(items[0].classes()).toContain('active')
    expect(items[0].text()).toContain('你好')
    expect(items[0].text()).toContain('2 条')
    expect(w.find('.chat-title').text()).toBe('你好')
    // 初始加载 1 次 + 完成后刷新 1 次
    expect(paths().filter((p) => p === '/api/agent/sessions').length).toBeGreaterThanOrEqual(2)
  })

  it('新对话降级时建会话失败：退回不带 sessionId 的 chat 并提示，不因多一步整条失败', async () => {
    FakeWebSocket.throwOnConstruct = true
    const existing = makeSession({ id: 11, title: '旧会话', messageCount: 2 })
    let liveSessions: AgentSession[] = [existing]
    const { w } = await mountAgent({
      sessions: liveSessions,
      messages: {
        11: pageOf([
          { id: 1, role: 'user', content: '旧消息', toolCalls: null, references: [], elapsedMs: null, createdAt: '' },
        ]),
      },
      rules: [
        [on('GET', '/api/agent/sessions'), () => ({ status: 200, body: liveSessions })],
        [on('POST', '/api/agent/sessions'), { status: 500, body: { error: '会话创建失败' } }],
        [
          on('POST', '/api/agent/chat'),
          () => {
            // 没传 sessionId → 后端按旧语义走最近会话（11）
            liveSessions = [{ ...existing, messageCount: 4 }]
            return { status: 200, body: { reply: '降级回答', tools: [], sessionId: 11 } }
          },
        ],
      ],
    })
    // 先点「新对话」：activeSessionId=null，旧会话仍在侧栏
    await w.find('.new-chat-btn').trigger('click')
    await flushPromises()
    expect(w.find('.msg').exists()).toBe(false)

    await w.find('.composer-input').setValue('全新话题')
    await w.find('.send-btn').trigger('click')
    await flushPromises()

    // 仍然会先尝试建会话（带首条消息标题）
    const createCall = reqs().find((r) => r.method === 'POST' && r.path === '/api/agent/sessions')
    expect(createCall).toBeDefined()
    expect(jsonBody(createCall!)).toEqual({ title: '全新话题' })
    // 建会话失败 → 退回不带 sessionId 的 chat
    const chatCall = reqs().find((r) => r.method === 'POST' && r.path === '/api/agent/chat')
    expect(chatCall).toBeDefined()
    expect(jsonBody(chatCall!)).toEqual({ message: '全新话题' })
    expect(jsonBody(chatCall!)).not.toHaveProperty('sessionId')

    // 流里明确说明改走最近会话；用户消息只出现一次，回答正常上屏
    const notice = w.find('.msg.notice')
    expect(notice.text()).toContain('新建独立会话失败')
    expect(notice.text()).toContain('会话创建失败')
    expect(notice.text()).toContain('最近会话')
    expect(w.findAll('.msg.user')).toHaveLength(1)
    expect(w.find('.msg.assistant .text').text()).toBe('降级回答')
    expect(w.find('.msg.error').exists()).toBe(false)
    expect(w.find('.send-btn').exists()).toBe(true)
    // 阅读顺序：用户 → 提示 → 回答
    expect(w.findAll('.msg').map((el) => el.classes().join(' '))).toEqual([
      'msg user',
      'msg notice',
      'msg assistant',
    ])

    // 后端把消息落进最近会话 11：选中它、条数 +2（2 → 4）
    const activeItems = w.findAll('.session-item').filter((el) => el.classes().includes('active'))
    expect(activeItems).toHaveLength(1)
    expect(activeItems[0].text()).toContain('旧会话')
    expect(activeItems[0].text()).toContain('4 条')
    expect(w.find('.chat-title').text()).toBe('旧会话')
  })

  it('新对话降级建会话成功但 chat 失败：错误显示在流里，新建会话保留并选中，用户可重试', async () => {
    FakeWebSocket.throwOnConstruct = true
    const created: AgentSession = {
      id: 90,
      title: '全新话题',
      createdAt: '2026-12-17T12:00:00',
      updatedAt: '2026-12-17T12:00:00',
      messageCount: 0,
    }
    let liveSessions: AgentSession[] = []
    const { w } = await mountAgent({
      sessions: [],
      rules: [
        [on('GET', '/api/agent/sessions'), () => ({ status: 200, body: liveSessions })],
        [
          on('POST', '/api/agent/sessions'),
          () => {
            liveSessions = [created]
            return { status: 201, body: created }
          },
        ],
        [on('POST', '/api/agent/chat'), { status: 500, body: { error: '模型服务暂时不可用' } }],
      ],
    })
    await w.find('.composer-input').setValue('全新话题')
    await w.find('.send-btn').trigger('click')
    await flushPromises()

    const chatCall = reqs().find((r) => r.method === 'POST' && r.path === '/api/agent/chat')!
    expect(jsonBody(chatCall)).toEqual({ message: '全新话题', sessionId: 90 })
    // 用户消息保留、不留空气泡、错误在流里，发送态结束
    expect(w.findAll('.msg.user')).toHaveLength(1)
    expect(w.findAll('.msg.assistant')).toHaveLength(0)
    expect(w.find('.msg.error').text()).toContain('模型服务暂时不可用')
    expect(w.find('.send-btn').exists()).toBe(true)
    // 建好的会话没有丢：仍在侧栏并被选中，用户可在这个会话里继续
    const items = w.findAll('.session-item')
    expect(items).toHaveLength(1)
    expect(items[0].classes()).toContain('active')
    expect(items[0].text()).toContain('全新话题')
    expect(w.find('.chat-title').text()).toBe('全新话题')
  })

  it('WS 连接在 open 前出错：回退非流式并带上当前 sessionId，不重复用户消息', async () => {
    const { w, socket } = await mountAgent({
      sessions: [makeSession({ id: 11, title: '这周练得怎么样' })],
      rules: [
        [
          on('POST', '/api/agent/chat'),
          { status: 200, body: { reply: '降级回答', tools: [], sessionId: 11 } },
        ],
      ],
    })
    const ws = socket()
    // 故意不 open：模拟握手被拒/连不上
    await w.find('.composer-input').setValue('继续')
    await w.find('.send-btn').trigger('click')
    await flushPromises()
    expect(ws.frames()).toEqual([]) // 连接没打开，chat 帧没发出去

    ws.fail()
    await flushPromises()

    const chatCall = reqs().find((r) => r.method === 'POST' && r.path === '/api/agent/chat')
    expect(chatCall).toBeDefined()
    expect(jsonBody(chatCall!)).toEqual({ message: '继续', sessionId: 11 })
    expect(w.findAll('.msg.user')).toHaveLength(1)
    expect(w.findAll('.msg.assistant')).toHaveLength(1)
    expect(w.find('.msg.assistant .text').text()).toBe('降级回答')
    expect(w.find('.msg.error').exists()).toBe(false)
    expect(w.find('.send-btn').exists()).toBe(true)
  })

  it('WS send 抛错：回退非流式；HTTP 失败时把后端 {error} 显示在对话流里', async () => {
    const { w, socket } = await mountAgent({
      sessions: [makeSession({ id: 11 })],
      rules: [
        [on('POST', '/api/agent/chat'), { status: 500, body: { error: '模型服务暂时不可用' } }],
      ],
    })
    const ws = socket()
    ws.open()
    ws.throwOnSend = true

    await w.find('.composer-input').setValue('你好')
    await w.find('.send-btn').trigger('click')
    await flushPromises()

    expect(ws.frames()).toEqual([])
    const chatCall = reqs().find((r) => r.method === 'POST' && r.path === '/api/agent/chat')
    expect(chatCall).toBeDefined()
    expect(jsonBody(chatCall!)).toEqual({ message: '你好', sessionId: 11 })
    // 错误在对话流里，用户消息保留，不留空气泡
    expect(w.find('.msg.error').text()).toContain('模型服务暂时不可用')
    expect(w.findAll('.msg.user')).toHaveLength(1)
    expect(w.findAll('.msg.assistant')).toHaveLength(0)
    expect(w.find('.send-btn').exists()).toBe(true)
    expect(w.find('.composer-input').attributes('disabled')).toBeUndefined()
    // 可以继续输入重试
    expect(w.find('.composer-input').attributes('disabled')).toBeUndefined()
  })
})

// ── 会话侧栏 ───────────────────────────────────────────────────────

describe('智能体对话页 · 会话侧栏', () => {
  it('切换会话：加载另一个会话的消息并切换高亮与标题', async () => {
    const s1 = makeSession({ id: 11, title: '会话一', messageCount: 1 })
    const s2 = makeSession({
      id: 12,
      title: '会话二',
      updatedAt: '2026-12-16T09:10:00',
      messageCount: 1,
    })
    const { w } = await mountAgent({
      sessions: [s1, s2],
      messages: {
        11: pageOf([
          { id: 1, role: 'user', content: '会话一的问题', toolCalls: null, references: [], elapsedMs: null, createdAt: '' },
        ]),
        12: pageOf([
          { id: 2, role: 'assistant', content: '会话二的回答', toolCalls: null, references: [], elapsedMs: null, createdAt: '' },
        ]),
      },
    })
    expect(w.find('.msg.user').text()).toContain('会话一的问题')

    await w.findAll('.session-item')[1].trigger('click')
    await flushPromises()

    expect(w.find('.msg.assistant').text()).toContain('会话二的回答')
    expect(w.find('.msg.user').exists()).toBe(false)
    expect(w.findAll('.session-item')[1].classes()).toContain('active')
    expect(w.findAll('.session-item')[0].classes()).not.toContain('active')
    expect(w.find('.chat-title').text()).toBe('会话二')
    expect(paths()).toContain('/api/agent/sessions/12/messages?page=1&size=50')
  })

  it('新对话：清空消息与选中态、不预建会话；首条消息省略 sessionId', async () => {
    const { w, socket } = await mountAgent({
      sessions: [makeSession({ id: 11, title: '旧会话' })],
      messages: {
        11: pageOf([
          { id: 1, role: 'user', content: '旧消息', toolCalls: null, references: [], elapsedMs: null, createdAt: '' },
        ]),
      },
    })
    expect(w.find('.msg.user').text()).toContain('旧消息')

    await w.find('.new-chat-btn').trigger('click')
    await flushPromises()
    expect(w.find('.msg').exists()).toBe(false)
    expect(w.find('.empty-state').text()).toContain('开始新对话')
    expect(w.findAll('.session-item').some((el) => el.classes().includes('active'))).toBe(false)
    expect(reqs().some((r) => r.method === 'POST' && r.path === '/api/agent/sessions')).toBe(false)

    const ws = socket()
    ws.open()
    await w.find('.composer-input').setValue('新话题')
    await w.find('.send-btn').trigger('click')
    await flushPromises()
    expect(ws.frames()).toEqual([{ type: 'chat', message: '新话题' }])
  })

  it('生成中禁止切换 / 新建 / 删除会话', async () => {
    const s1 = makeSession({ id: 11, title: '会话一' })
    const s2 = makeSession({ id: 12, title: '会话二', updatedAt: '2026-12-16T09:10:00' })
    const { w, socket } = await mountAgent({
      sessions: [s1, s2],
      messages: {
        11: pageOf([
          { id: 1, role: 'assistant', content: '会话一回答', toolCalls: null, references: [], elapsedMs: null, createdAt: '' },
        ]),
        12: pageOf([
          { id: 2, role: 'assistant', content: '会话二回答', toolCalls: null, references: [], elapsedMs: null, createdAt: '' },
        ]),
      },
    })
    const ws = socket()
    ws.open()
    await w.find('.composer-input').setValue('新一轮')
    await w.find('.send-btn').trigger('click')
    await flushPromises()
    ws.emit({ type: 'start', generationId: 'g-8', sessionId: 11, userMessageId: 1 })
    ws.emit({ type: 'delta', content: '生成中' })
    await flushPromises()

    expect(w.find('.new-chat-btn').attributes('disabled')).toBeDefined()
    expect(w.findAll('.session-item')[0].attributes('disabled')).toBeDefined()
    expect(w.findAll('.session-item')[1].attributes('disabled')).toBeDefined()
    expect(w.find('.session-delete').attributes('disabled')).toBeDefined()

    // 点另一会话：不发请求、不切换
    await w.findAll('.session-item')[1].trigger('click')
    await flushPromises()
    expect(paths().filter((p) => p.includes('/api/agent/sessions/12/messages'))).toHaveLength(0)
    expect(w.findAll('.session-item')[0].classes()).toContain('active')
    // 点新对话：不生效
    await w.find('.new-chat-btn').trigger('click')
    await flushPromises()
    // 仍在当前会话里：历史回答还在，且新生成的气泡没有被清掉
    expect(w.findAll('.msg.assistant')).toHaveLength(2)
    expect(w.findAll('.msg.assistant')[1].text()).toContain('生成中')
    // 点删除：不进入确认态、不发请求
    await w.findAll('.session-delete')[0].trigger('click')
    await flushPromises()
    expect(w.find('.session-confirm').exists()).toBe(false)
    expect(reqs().some((r) => r.method === 'POST' && r.path.includes('/delete'))).toBe(false)

    // done 之后恢复
    ws.emit({
      type: 'done',
      generationId: 'g-8',
      sessionId: 11,
      messageId: 2,
      elapsedMs: 500,
      tools: [],
      references: [],
      stopped: false,
    })
    await flushPromises()
    expect(w.find('.new-chat-btn').attributes('disabled')).toBeUndefined()
    expect(w.findAll('.session-item')[0].attributes('disabled')).toBeUndefined()
    expect(w.find('.session-delete').attributes('disabled')).toBeUndefined()
  })

  it('删除当前会话：行内确认、POST 无 body、刷新后选中下一条并加载消息', async () => {
    let live: AgentSession[] = [
      makeSession({ id: 11, title: '会话一' }),
      makeSession({ id: 12, title: '会话二', updatedAt: '2026-12-16T09:10:00' }),
    ]
    const { w } = await mountAgent({
      sessions: live,
      messages: {
        11: pageOf([
          { id: 1, role: 'user', content: '会话一消息', toolCalls: null, references: [], elapsedMs: null, createdAt: '' },
        ]),
        12: pageOf([
          { id: 2, role: 'assistant', content: '会话二回答', toolCalls: null, references: [], elapsedMs: null, createdAt: '' },
        ]),
      },
      rules: [
        [on('GET', '/api/agent/sessions'), () => ({ status: 200, body: live })],
        [
          (r) => r.method === 'POST' && r.path === '/api/agent/sessions/11/delete',
          () => {
            live = live.filter((s) => s.id !== 11)
            return { status: 204, body: '' }
          },
        ],
      ],
    })

    expect(w.findAll('.session-item')[0].classes()).toContain('active')
    // 第一次点删除：只进入行内确认，不发请求
    await w.findAll('.session-delete')[0].trigger('click')
    await flushPromises()
    expect(w.find('.session-confirm').text()).toContain('确认删除')
    expect(reqs().some((r) => r.method === 'POST' && r.path.includes('/delete'))).toBe(false)

    // 取消：回到初始态
    await w.find('.session-cancel-delete').trigger('click')
    await flushPromises()
    expect(w.find('.session-confirm').exists()).toBe(false)
    expect(reqs().some((r) => r.method === 'POST' && r.path.includes('/delete'))).toBe(false)

    // 再点并确认
    await w.findAll('.session-delete')[0].trigger('click')
    await flushPromises()
    await w.find('.session-confirm-delete').trigger('click')
    await flushPromises()

    const del = reqs().find((r) => r.method === 'POST' && r.path.includes('/delete'))!
    expect(del.path).toBe('/api/agent/sessions/11/delete')
    expect(del.body).toBeUndefined() // 契约：无 body → 204
    expect(w.findAll('.session-item')).toHaveLength(1)
    expect(w.findAll('.session-item')[0].text()).toContain('会话二')
    expect(w.findAll('.session-item')[0].classes()).toContain('active')
    expect(w.find('.msg.assistant').text()).toContain('会话二回答')
    expect(w.find('.chat-title').text()).toBe('会话二')
    expect(w.find('.session-confirm').exists()).toBe(false)
    expect(paths()).toContain('/api/agent/sessions/12/messages?page=1&size=50')
  })

  it('删除最后一个会话后回到空态', async () => {
    let live: AgentSession[] = [makeSession({ id: 11, title: '唯一会话' })]
    const { w } = await mountAgent({
      sessions: live,
      messages: {
        11: pageOf([
          { id: 1, role: 'user', content: '唯一消息', toolCalls: null, references: [], elapsedMs: null, createdAt: '' },
        ]),
      },
      rules: [
        [on('GET', '/api/agent/sessions'), () => ({ status: 200, body: live })],
        [
          (r) => r.method === 'POST' && r.path.endsWith('/delete'),
          () => {
            live = []
            return { status: 204, body: '' }
          },
        ],
      ],
    })
    await w.find('.session-delete').trigger('click')
    await flushPromises()
    await w.find('.session-confirm-delete').trigger('click')
    await flushPromises()

    expect(w.findAll('.session-item')).toHaveLength(0)
    expect(w.find('.msg').exists()).toBe(false)
    expect(w.find('.empty-state').text()).toContain('开始新对话')
    expect(w.find('.chat-title').text()).toBe('新对话')
  })

  it('删除非当前会话：保留当前消息与选中态，只刷新列表', async () => {
    let live: AgentSession[] = [
      makeSession({ id: 11, title: '会话一' }),
      makeSession({ id: 12, title: '会话二', updatedAt: '2026-12-16T09:10:00' }),
    ]
    const { w } = await mountAgent({
      sessions: live,
      messages: {
        11: pageOf([
          { id: 1, role: 'user', content: '会话一消息', toolCalls: null, references: [], elapsedMs: null, createdAt: '' },
        ]),
      },
      rules: [
        [on('GET', '/api/agent/sessions'), () => ({ status: 200, body: live })],
        [
          (r) => r.method === 'POST' && r.path.endsWith('/delete'),
          () => {
            live = live.filter((s) => s.id !== 12)
            return { status: 204, body: '' }
          },
        ],
      ],
    })
    await w.findAll('.session-delete')[1].trigger('click')
    await flushPromises()
    await w.find('.session-confirm-delete').trigger('click')
    await flushPromises()

    expect(w.findAll('.session-item')).toHaveLength(1)
    expect(w.findAll('.session-item')[0].classes()).toContain('active')
    expect(w.find('.msg.user').text()).toContain('会话一消息')
    expect(w.find('.msg.assistant').exists()).toBe(false)
    expect(paths().filter((p) => p === '/api/agent/sessions/11/messages?page=1&size=50')).toHaveLength(1)
  })

  it('删除被后端拒绝：显示后端 {error}，会话保留、确认态保留', async () => {
    const { w } = await mountAgent({
      sessions: [makeSession({ id: 11, title: '会话一' })],
      rules: [
        [
          (r) => r.method === 'POST' && r.path.endsWith('/delete'),
          { status: 403, body: { error: '会话不存在或无权访问' } },
        ],
      ],
    })
    await w.find('.session-delete').trigger('click')
    await flushPromises()
    await w.find('.session-confirm-delete').trigger('click')
    await flushPromises()

    expect(w.find('.session-error').text()).toContain('会话不存在或无权访问')
    expect(w.findAll('.session-item')).toHaveLength(1)
    expect(w.find('.session-confirm').exists()).toBe(true)
  })

  it('会话列表加载失败显示错误，点重试恢复并选中最近会话', async () => {
    let attempt = 0
    const s1 = makeSession({ id: 11, title: '恢复的会话', messageCount: 1 })
    const { w } = await mountAgent({
      sessions: [s1],
      messages: {
        11: pageOf([
          { id: 1, role: 'assistant', content: '恢复的消息', toolCalls: null, references: [], elapsedMs: null, createdAt: '' },
        ]),
      },
      rules: [
        [
          on('GET', '/api/agent/sessions'),
          () => {
            attempt += 1
            if (attempt === 1) return { status: 500, body: { error: '会话表读取失败' } }
            return { status: 200, body: [s1] }
          },
        ],
      ],
    })
    expect(w.find('.session-error').text()).toContain('会话表读取失败')
    expect(w.findAll('.session-item')).toHaveLength(0)

    await w.find('.sessions-retry').trigger('click')
    await flushPromises()

    expect(w.find('.session-error').exists()).toBe(false)
    expect(w.findAll('.session-item')).toHaveLength(1)
    expect(w.find('.msg.assistant').text()).toContain('恢复的消息')
    expect(w.find('.chat-title').text()).toBe('恢复的会话')
  })

  it('消息加载失败显示错误并可重试', async () => {
    let attempt = 0
    const { w } = await mountAgent({
      sessions: [makeSession({ id: 11, title: '会话一' })],
      rules: [
        [
          isMessages,
          () => {
            attempt += 1
            if (attempt === 1) return { status: 500, body: { error: '消息读取失败' } }
            return {
              status: 200,
              body: pageOf([
                { id: 1, role: 'assistant', content: '重试后的消息', toolCalls: null, references: [], elapsedMs: null, createdAt: '' },
              ]),
            }
          },
        ],
      ],
    })
    expect(w.find('.chat-error').text()).toContain('消息读取失败')
    await w.find('.messages-retry').trigger('click')
    await flushPromises()
    expect(w.find('.chat-error').exists()).toBe(false)
    expect(w.find('.msg.assistant').text()).toContain('重试后的消息')
  })
})

// ── 输入区 / 图片 / 撤销 / 未配置 ──────────────────────────────────

describe('智能体对话页 · 输入与撤销', () => {
  it('Enter 发送，Shift+Enter 只换行；空输入不发送', async () => {
    const { w, socket } = await mountAgent({ sessions: [] })
    const ws = socket()
    ws.open()
    const input = w.find('.composer-input')

    // 空输入：回车不发
    await input.trigger('keydown', { key: 'Enter' })
    await flushPromises()
    expect(ws.frames()).toHaveLength(0)
    expect(w.find('.send-btn').attributes('disabled')).toBeDefined()

    await input.setValue('第一行')
    // Shift+Enter：不发送（让 textarea 走默认换行）
    await input.trigger('keydown', { key: 'Enter', shiftKey: true })
    await flushPromises()
    expect(ws.frames()).toHaveLength(0)
    expect((input.element as HTMLTextAreaElement).value).toBe('第一行')

    // 普通 Enter：发送
    await input.trigger('keydown', { key: 'Enter' })
    await flushPromises()
    expect(ws.frames()).toEqual([{ type: 'chat', message: '第一行' }])
  })

  it('只发图片：图片与其它文件走同一条附件通道（后端视觉模型转文字），带缩略图 chip；发送后清空', async () => {
    const { w, socket } = await mountAgent({ sessions: [] })
    const ws = socket()
    ws.open()
    // P8：前端不再把图片压成 imageDataUrl 直传（纯文本主模型会报错），而是与 pdf/docx 一样走 attachments
    vi.mocked(fileToAttachment).mockResolvedValueOnce({
      key: 'att-img', name: 'meal.png', mime: 'image/png', dataUrl: 'data:image/png;base64,IMG',
    })

    const fileInput = w.find('.file-input')
    Object.defineProperty(fileInput.element, 'files', {
      value: [new File(['x'], 'meal.png', { type: 'image/png' })],
      configurable: true,
    })
    await fileInput.trigger('change')
    await flushPromises()

    expect(fileToAttachment).toHaveBeenCalledTimes(1)
    expect(w.find('.file-chip').text()).toContain('meal.png')
    expect(w.find('.file-chip-thumb').attributes('src')).toBe('data:image/png;base64,IMG')
    // 只有图片也能发
    expect(w.find('.send-btn').attributes('disabled')).toBeUndefined()

    await w.find('.send-btn').trigger('click')
    await flushPromises()

    expect(ws.frames()).toEqual([
      {
        type: 'chat',
        message: '',
        attachments: [{ name: 'meal.png', mime: 'image/png', dataUrl: 'data:image/png;base64,IMG' }],
      },
    ])
    const user = w.find('.msg.user')
    expect(user.text()).toContain('（文件：meal.png）')
    expect(user.find('.msg-file').text()).toBe('meal.png')
    expect(user.find('.msg-image').exists()).toBe(false)
    expect(w.find('.file-chip').exists()).toBe(false)
    expect((w.find('.composer-input').element as HTMLTextAreaElement).value).toBe('')
  })

  it('文件处理失败时在输入区提示原因', async () => {
    const { w } = await mountAgent({ sessions: [] })
    vi.mocked(fileToAttachment).mockRejectedValueOnce(new Error('「a.txt」是空文件'))
    const fileInput = w.find('.file-input')
    Object.defineProperty(fileInput.element, 'files', {
      value: [new File(['x'], 'a.txt', { type: 'text/plain' })],
      configurable: true,
    })
    await fileInput.trigger('change')
    await flushPromises()
    expect(w.find('.composer-error').text()).toContain('「a.txt」是空文件')
    expect(w.find('.preview').exists()).toBe(false)
    expect(w.find('.file-chip').exists()).toBe(false)
  })

  it('撤销上一步入口已删除：页面上没有撤销按钮，文案也不再提回退', async () => {
    const { w } = await mountAgent({ sessions: [makeSession({ id: 11 })] })
    expect(w.find('.undo-btn').exists()).toBe(false)
    expect(w.find('.undo-note').exists()).toBe(false)
    expect(w.find('.undo-error').exists()).toBe(false)
    expect(w.text()).not.toContain('撤销上一步')
    expect(w.find('.page-lead').text()).not.toContain('回退')
    // 源码层面也保证不会再调用 /api/agent/undo
    expect(agentViewSource).not.toContain('/api/agent/undo')
    expect(agentViewSource).not.toContain('doUndo')
    for (const r of reqs()) expect(r.path).not.toContain('/api/agent/undo')
  })

  it('联网开关：默认关闭 → chat 帧不带 webSearch；点一下打开 → 带 webSearch:true，且同样在降级 REST 里传', async () => {
    const { w, socket } = await mountAgent({ sessions: [] })
    const ws = socket()
    ws.open()
    const toggle = w.find('.web-btn')
    expect(toggle.exists()).toBe(true)
    expect(toggle.attributes('aria-checked')).toBe('false')
    expect(toggle.text()).toContain('联网')

    await w.find('.composer-input').setValue('今天有什么新闻')
    await w.find('.send-btn').trigger('click')
    await flushPromises()
    expect(ws.frames()).toEqual([{ type: 'chat', message: '今天有什么新闻' }])
    ws.emit({ type: 'start', generationId: 'g-1', sessionId: 11, userMessageId: 1 })
    ws.emit({ type: 'delta', content: '好的' })
    ws.emit({ type: 'done', generationId: 'g-1', sessionId: 11, messageId: 2, elapsedMs: 100, tools: [], references: [], stopped: false })
    await flushPromises()

    // 打开开关
    await w.find('.web-btn').trigger('click')
    expect(w.find('.web-btn').attributes('aria-checked')).toBe('true')
    expect(w.find('.web-btn').classes()).toContain('on')
    expect(w.find('.web-btn').text()).toContain('已开')
    await w.find('.composer-input').setValue('今天有什么新闻')
    await w.find('.send-btn').trigger('click')
    await flushPromises()
    // 第一轮 start 后已认到会话 11：第二轮帧里带 sessionId
    expect(ws.frames().at(-1)).toEqual({ type: 'chat', message: '今天有什么新闻', sessionId: 11, webSearch: true })
    ws.emit({ type: 'start', generationId: 'g-2', sessionId: 11, userMessageId: 3 })
    ws.emit({ type: 'delta', content: '查到' })
    ws.emit({ type: 'done', generationId: 'g-2', sessionId: 11, messageId: 4, elapsedMs: 100, tools: ['web_search'], references: [], stopped: false })
    await flushPromises()
    expect(w.findAll('.tool-chip').at(-1)!.text()).toContain('联网搜索')
    expect(w.findAll('.tool-chip').at(-1)!.text()).toContain('已调用')
  })

  it('文件按钮：可以选 pdf/docx/txt 等文件（不再只收图片）；选完显示文件名 chip，可移除；发送后出现在用户气泡并进入 chat 帧 attachments', async () => {
    const { w, socket } = await mountAgent({ sessions: [] })
    const ws = socket()
    ws.open()
    const input = w.find('.file-input')
    // accept 包含 pdf / docx / txt / 图片
    const accept = input.attributes('accept') ?? ''
    expect(accept).toContain('.pdf')
    expect(accept).toContain('.docx')
    expect(accept).toContain('.txt')
    expect(accept).toContain('.png')
    expect(accept).toContain('.jpg')
    expect(w.find('.attach-btn').text()).toBe('文件')

    vi.mocked(fileToAttachment).mockResolvedValueOnce({
      key: 'att-1', name: '训练计划.pdf', mime: 'application/pdf', dataUrl: 'data:application/pdf;base64,JVBERg==',
    })
    Object.defineProperty(input.element, 'files', {
      value: [new File(['x'], '训练计划.pdf', { type: 'application/pdf' })],
      configurable: true,
    })
    await input.trigger('change')
    await flushPromises()
    expect(fileToAttachment).toHaveBeenCalledTimes(1)
    expect(w.find('.file-chip').text()).toContain('训练计划.pdf')
    // 只有文件、没有文字也能发
    expect(w.find('.send-btn').attributes('disabled')).toBeUndefined()

    // 再选一个并移除
    vi.mocked(fileToAttachment).mockResolvedValueOnce({
      key: 'att-2', name: 'notes.txt', mime: 'text/plain', dataUrl: 'data:text/plain;base64,aGk=',
    })
    Object.defineProperty(input.element, 'files', {
      value: [new File(['hi'], 'notes.txt', { type: 'text/plain' })],
      configurable: true,
    })
    await input.trigger('change')
    await flushPromises()
    expect(w.findAll('.file-chip')).toHaveLength(2)
    await w.find('.file-chip-remove').trigger('click')
    expect(w.findAll('.file-chip')).toHaveLength(1)
    expect(w.find('.file-chip').text()).toContain('notes.txt')

    await w.find('.send-btn').trigger('click')
    await flushPromises()
    expect(ws.frames()).toEqual([
      {
        type: 'chat',
        message: '',
        attachments: [{ name: 'notes.txt', mime: 'text/plain', dataUrl: 'data:text/plain;base64,aGk=' }],
      },
    ])
    // 用户气泡：纯文件消息显示（文件：…）并列出文件名 chip；输入区清空
    const user = w.find('.msg.user')
    expect(user.text()).toContain('（文件：notes.txt）')
    expect(user.find('.msg-file').text()).toBe('notes.txt')
    expect(w.findAll('.file-chip')).toHaveLength(0)
  })

  it('文件选择失败（类型不支持/太大）在输入区显示原因；一次最多 3 个', async () => {
    const { w } = await mountAgent({ sessions: [] })
    const input = w.find('.file-input')
    vi.mocked(fileToAttachment).mockRejectedValueOnce(new Error('不支持「.exe」文件。可以选：.png / .jpg / .pdf / .docx / .txt'))
    Object.defineProperty(input.element, 'files', {
      value: [new File(['x'], 'setup.exe', { type: 'application/octet-stream' })],
      configurable: true,
    })
    await input.trigger('change')
    await flushPromises()
    expect(w.find('.composer-error').text()).toContain('不支持「.exe」文件')
    expect(w.find('.file-chip').exists()).toBe(false)

    // 3 个后第 4 个被拒（即使 mock 成功也不该再加）
    for (let i = 1; i <= 4; i++) {
      vi.mocked(fileToAttachment).mockResolvedValueOnce({
        key: `att-${i}`, name: `f${i}.txt`, mime: 'text/plain', dataUrl: 'data:text/plain;base64,aGk=',
      })
      Object.defineProperty(input.element, 'files', {
        value: [new File(['hi'], `f${i}.txt`, { type: 'text/plain' })],
        configurable: true,
      })
      await input.trigger('change')
      await flushPromises()
    }
    expect(w.findAll('.file-chip')).toHaveLength(3)
    expect(w.find('.composer-error').text()).toContain('一次最多带 3 个文件')
  })
})

describe('智能体对话页 · 模型未配置', () => {
  it('管理员：空态提示 + 去设置按钮可跳转，输入框禁用', async () => {
    const { w, router } = await mountAgent({
      role: 'ADMIN',
      config: NOT_CONFIGURED,
      sessions: [],
    })
    const state = w.find('.empty-state')
    expect(state.text()).toContain('还没有配置模型')
    expect(state.find('.go-settings').text()).toBe('去设置')
    expect(w.find('.composer-input').attributes('disabled')).toBeDefined()
    expect(w.find('.attach-btn').attributes('disabled')).toBeDefined()
    expect(w.find('.send-btn').attributes('disabled')).toBeDefined()
    expect(w.find('.suggestion').exists()).toBe(false)

    await state.find('.go-settings').trigger('click')
    await flushPromises()
    expect(router.currentRoute.value.path).toBe('/settings')
  })

  it('普通用户：提示联系管理员在设置中配置模型，不显示去设置按钮，输入框禁用', async () => {
    const { w } = await mountAgent({
      role: 'USER',
      config: { configured: false, model: '' },
      sessions: [],
    })
    expect(w.find('.empty-state').text()).toContain('请联系管理员在设置中配置模型')
    expect(w.find('.go-settings').exists()).toBe(false)
    expect(w.find('.composer-input').attributes('disabled')).toBeDefined()
    expect(w.find('.composer-hint').text()).toContain('模型未配置')
  })

  it('已有历史时仍可查看历史：顶部提示未配置，输入禁用', async () => {
    const { w } = await mountAgent({
      config: { configured: false, model: '' },
      sessions: [makeSession({ id: 11, title: '历史会话' })],
      messages: {
        11: pageOf([
          { id: 1, role: 'assistant', content: '旧回答', toolCalls: null, references: [], elapsedMs: 1000, createdAt: '' },
        ]),
      },
    })
    expect(w.find('.msg.assistant').text()).toContain('旧回答')
    expect(w.find('.config-warning').text()).toContain('还没有配置模型')
    expect(w.find('.config-warning').text()).toContain('请联系管理员在设置中配置模型')
    expect(w.find('.composer-input').attributes('disabled')).toBeDefined()
    expect(w.find('.empty-state').exists()).toBe(false)
  })

  it('配置读取失败：空态显示原因并可重试', async () => {
    let attempt = 0
    const { w } = await mountAgent({
      sessions: [],
      rules: [
        [
          on('GET', '/api/agent/config'),
          () => {
            attempt += 1
            if (attempt === 1) return { status: 500, body: { error: '配置表读取失败' } }
            return { status: 200, body: CONFIGURED }
          },
        ],
      ],
    })
    expect(w.find('.empty-state').text()).toContain('配置表读取失败')
    expect(w.find('.composer-input').attributes('disabled')).toBeDefined()

    await w.find('.config-retry').trigger('click')
    await flushPromises()
    expect(w.find('.empty-state').text()).toContain('开始新对话')
    expect(w.find('.composer-input').attributes('disabled')).toBeUndefined()
  })
})

// ── 纯函数 ─────────────────────────────────────────────────────────

describe('对话辅助函数', () => {
  it('工具名映射与状态文案', () => {
    expect(toolDisplayName('search_knowledge')).toBe('检索知识库')
    expect(toolDisplayName('record_workout')).toBe('记训练')
  // 2026-12-22：P7 的修改类工具也都有中文名；未收录的才原样显示
  expect(toolDisplayName('update_workout_set')).toBe('改某一组')
  expect(toolDisplayName('update_meal_item')).toBe('改饮食条目')
  expect(toolDisplayName('update_body_metric')).toBe('改身体数据')
  expect(toolDisplayName('list_meals')).toBe('看某天饮食')
  expect(toolDisplayName('some_future_tool')).toBe('some_future_tool')
    expect(toolStatusText({ id: '1', name: 'search_knowledge', status: 'running' })).toBe(
      '检索知识库 · 执行中…',
    )
    expect(
      toolStatusText({ id: '1', name: 'search_knowledge', status: 'done', hits: 3 }),
    ).toBe('检索知识库 · 命中 3 条')
    expect(toolStatusText({ id: '1', name: 'search_knowledge', status: 'done' })).toBe(
      '检索知识库 · 完成',
    )
    expect(
      toolStatusText({ id: '1', name: 'search_knowledge', status: 'error', error: '超时' }),
    ).toBe('检索知识库 · 失败：超时')
    expect(toolStatusText({ id: '1', name: 'search_knowledge', status: 'error' })).toBe(
      '检索知识库 · 失败',
    )
    expect(toolStatusText({ id: '1', name: 'search_knowledge', status: 'called' })).toBe(
      '检索知识库 · 已调用',
    )
    expect(toolsFromHistory(null)).toEqual([])
    expect(toolsFromHistory(['search_knowledge', 'record_workout'])).toEqual([
      'search_knowledge',
      'record_workout',
    ])
  })

  it('用时 / 分数 / 摘要 / 标题', () => {
    expect(formatElapsed(4200)).toBe('4.2 秒')
    expect(formatElapsed(0)).toBe('0.0 秒')
    expect(formatElapsed(null)).toBe('')
    expect(formatElapsed(Number.NaN)).toBe('')
    expect(formatReferenceScore(0.0328)).toBe('0.0328')
    expect(formatReferenceScore(Number.NaN)).toBe('—')

    const long = '第一段。'.repeat(30)
    expect(summarizeText(long)).toHaveLength(81)
    expect(summarizeText(long).endsWith('…')).toBe(true)
    expect(summarizeText('  a\n\nb  ')).toBe('a b')
    expect(isReferenceLong('短文本')).toBe(false)
    expect(isReferenceLong(long)).toBe(true)

    expect(titleFromMessage('  今天卧推 60 公斤  ')).toBe('今天卧推 60 公斤')
    expect(titleFromMessage('', true)).toBe('图片对话')
    expect(titleFromMessage('')).toBe('新对话')
    expect(titleFromMessage('一'.repeat(40))).toBe(`${'一'.repeat(30)}…`)
  })

  it('会话时间：刚刚 / 分钟前 / 今天 / 昨天 / 月日 / 往年 / 非法', () => {
    const now = new Date(2026, 11, 17, 15, 30, 0)
    const iso = (y: number, m: number, d: number, h: number, min: number, s = 0) =>
      new Date(y, m, d, h, min, s).toISOString()
    expect(formatSessionTime(iso(2026, 11, 17, 15, 29, 30), now)).toBe('刚刚')
    expect(formatSessionTime(iso(2026, 11, 17, 15, 5, 0), now)).toBe('25 分钟前')
    expect(formatSessionTime(iso(2026, 11, 17, 9, 5, 0), now)).toBe('09:05')
    expect(formatSessionTime(iso(2026, 11, 16, 20, 0, 0), now)).toBe('昨天')
    expect(formatSessionTime(iso(2026, 10, 2, 9, 0, 0), now)).toBe('11月2日')
    expect(formatSessionTime(iso(2025, 10, 2, 9, 0, 0), now)).toBe('2025/11/2')
    expect(formatSessionTime('', now)).toBe('')
    expect(formatSessionTime('not-a-date', now)).toBe('')
  })
})

// ── Markdown 渲染（纯函数） ────────────────────────────────────────

describe('markdown 渲染（纯函数）', () => {
  it('空输入 / 转义', () => {
    expect(renderMarkdown('')).toBe('')
    expect(renderMarkdown('   \n\n  ')).toBe('')
    expect(escapeHtml('&<>"\'')).toBe('&amp;&lt;&gt;&quot;&#39;')
  })

  it('段落 / 换行：单换行转 <br>，空行分段', () => {
    expect(renderMarkdown('第一行\n第二行')).toBe('<p>第一行<br>第二行</p>')
    expect(renderMarkdown('第一段\n\n第二段')).toBe('<p>第一段</p><p>第二段</p>')
    expect(renderMarkdown('只有一段')).toBe('<p>只有一段</p>')
  })

  it('行内：**粗体**、*斜体*、_斜体_、***粗斜***、`code`', () => {
    expect(renderMarkdown('**每公斤体重 1.6 克** 的蛋白质')).toBe(
      '<p><strong>每公斤体重 1.6 克</strong> 的蛋白质</p>',
    )
    expect(renderMarkdown('这是 *斜体* 与 _下划线斜体_ 文本')).toBe(
      '<p>这是 <em>斜体</em> 与 <em>下划线斜体</em> 文本</p>',
    )
    expect(renderMarkdown('**a** 和 **b**')).toBe(
      '<p><strong>a</strong> 和 <strong>b</strong></p>',
    )
    expect(renderMarkdown('***粗斜体***')).toBe(
      '<p><strong><em>粗斜体</em></strong></p>',
    )
    // snake_case 与算式里的 * 不误伤
    expect(renderMarkdown('workout_session 与 a_b_c')).toBe('<p>workout_session 与 a_b_c</p>')
    expect(renderMarkdown('2 * 3 * 4 = 24')).toBe('<p>2 * 3 * 4 = 24</p>')
    // 行内代码：内容只转义，不参与粗斜体
    expect(renderMarkdown('约 `120 g`，公式 `a < b && c > d`')).toBe(
      '<p>约 <code>120 g</code>，公式 <code>a &lt; b &amp;&amp; c &gt; d</code></p>',
    )
    expect(renderMarkdown('`**不是粗体**`')).toBe('<p><code>**不是粗体**</code></p>')
  })

  it('标题 # ~ ###；#### 与无空格 # 不当标题；可带粗体与收尾 #', () => {
    expect(renderMarkdown('# 一级\n## 二级\n### 三级')).toBe(
      '<h1>一级</h1><h2>二级</h2><h3>三级</h3>',
    )
    expect(renderMarkdown('## **重点**标题')).toBe('<h2><strong>重点</strong>标题</h2>')
    expect(renderMarkdown('# 标题 #')).toBe('<h1>标题</h1>')
    expect(renderMarkdown('# C#')).toBe('<h1>C#</h1>')
    expect(renderMarkdown('#### 四级')).toBe('<p>#### 四级</p>')
    expect(renderMarkdown('#没空格')).toBe('<p>#没空格</p>')
  })

  it('无序 / 有序列表、起始编号、缩进续行', () => {
    expect(renderMarkdown('- 多喝水\n- 早点睡')).toBe('<ul><li>多喝水</li><li>早点睡</li></ul>')
    expect(renderMarkdown('1. 第一\n2. 第二')).toBe('<ol><li>第一</li><li>第二</li></ol>')
    expect(renderMarkdown('3. 第三\n4. 第四')).toBe(
      '<ol start="3"><li>第三</li><li>第四</li></ol>',
    )
    expect(renderMarkdown('- **重点** 内容\n- 普通项')).toBe(
      '<ul><li><strong>重点</strong> 内容</li><li>普通项</li></ul>',
    )
    expect(renderMarkdown('- 第一行\n  续行')).toBe('<ul><li>第一行<br>续行</li></ul>')
    // 列表后空行接段落
    expect(renderMarkdown('- 项\n\n后续段落')).toBe('<ul><li>项</li></ul><p>后续段落</p>')
    // 有序 / 无序相邻：各自成表
    expect(renderMarkdown('- 一\n\n1. 甲')).toBe('<ul><li>一</li></ul><ol><li>甲</li></ol>')
  })

  it('引用与分隔线', () => {
    expect(renderMarkdown('> 引用 **重点**\n> 第二行')).toBe(
      '<blockquote><p>引用 <strong>重点</strong><br>第二行</p></blockquote>',
    )
    expect(renderMarkdown('---')).toBe('<hr />')
    expect(renderMarkdown('前文\n\n---\n\n后文')).toBe('<p>前文</p><hr /><p>后文</p>')
  })

  it('围栏代码块：语言标识忽略、内容只转义、不套用行内语法', () => {
    expect(renderMarkdown('```js\nconst a = 1 < 2 && **x**\n```')).toBe(
      '<pre><code>const a = 1 &lt; 2 &amp;&amp; **x**</code></pre>',
    )
    expect(renderMarkdown('```\n第一行\n第二行\n```')).toBe(
      '<pre><code>第一行\n第二行</code></pre>',
    )
    expect(renderMarkdown('```\n```')).toBe('<pre><code></code></pre>')
    // 未闭合围栏（流式中）一直渲染到结尾
    expect(renderMarkdown('```python\nprint("<x>")')).toBe(
      '<pre><code>print(&quot;&lt;x&gt;&quot;)</code></pre>',
    )
  })

  it('链接：只允许 http/https，带 target 与 rel；粗体标签可用', () => {
    expect(renderMarkdown('[文档](https://example.com/a?b=1&c=2)')).toBe(
      '<p><a href="https://example.com/a?b=1&amp;c=2" target="_blank" rel="noopener noreferrer">文档</a></p>',
    )
    expect(renderMarkdown('[HTTP](http://example.com)')).toBe(
      '<p><a href="http://example.com" target="_blank" rel="noopener noreferrer">HTTP</a></p>',
    )
    expect(renderMarkdown('[**粗体**](https://example.com)')).toBe(
      '<p><a href="https://example.com" target="_blank" rel="noopener noreferrer"><strong>粗体</strong></a></p>',
    )
    // 大写协议也允许
    expect(renderMarkdown('[x](HTTPS://example.com)')).toContain('<a href="HTTPS://example.com"')
  })

  it('XSS：<script> / <img onerror> 被转义为文本；javascript:/data:/相对地址不生成链接', () => {
    const script = renderMarkdown('<script>alert(1)</script>')
    expect(script).toBe('<p>&lt;script&gt;alert(1)&lt;/script&gt;</p>')
    expect(script).not.toMatch(/<script/i)

    const img = renderMarkdown('<img src=x onerror="alert(1)">')
    expect(img).toBe('<p>&lt;img src=x onerror=&quot;alert(1)&quot;&gt;</p>')
    expect(img).not.toMatch(/<img/i)
    expect(img).not.toMatch(/<[^>]*\sonerror=/i)

    // 粗体/引用/代码块里也一样
    expect(renderMarkdown('**<script>alert(1)</script>**')).toBe(
      '<p><strong>&lt;script&gt;alert(1)&lt;/script&gt;</strong></p>',
    )
    expect(renderMarkdown('> <img src=x onerror=alert(1)>')).not.toMatch(/<img/i)
    expect(renderMarkdown('```\n<svg onload="alert(1)"></svg>\n```')).not.toMatch(/<svg/i)

    // 链接标签里的 HTML 也只当文本
    const label = renderMarkdown('[<img src=x onerror=alert(1)>](https://example.com)')
    expect(label).toContain('<a href="https://example.com" target="_blank" rel="noopener noreferrer">')
    expect(label).toContain('&lt;img src=x onerror=alert(1)&gt;')
    expect(label).not.toMatch(/<img/i)

    // 被拒绝的协议：保持字面量，不生成 <a>
    for (const bad of [
      '[x](javascript:alert(1))',
      '[x](JavaScript:alert(1))',
      '[x](data:text/html,<script>alert(1)</script>)',
      '[x](vbscript:msgbox(1))',
      '[x](//evil.example)',
      '[x](/relative/path)',
    ]) {
      const html = renderMarkdown(bad)
      expect(html, bad).not.toContain('<a ')
      expect(html, bad).not.toContain('href=')
    }
    expect(renderMarkdown('[x](javascript:alert(1))')).toBe('<p>[x](javascript:alert(1))</p>')
  })

  it('流式增量：累计正文反复渲染，未闭合语法先按字面量、闭合后成型', () => {
    let acc = ''
    const push = (delta: string) => {
      acc += delta
      return renderMarkdown(acc)
    }
    // 未闭合粗体：先显示星号，闭合后变 <strong>
    let html = push('**每公斤')
    expect(html).toBe('<p>**每公斤</p>')
    expect(html).not.toContain('<strong>')
    html = push('体重 1.6 克**')
    expect(html).toBe('<p><strong>每公斤体重 1.6 克</strong></p>')

    // 未闭合围栏：先按代码块渲染；闭合后追加的正文正常解析
    acc = ''
    html = push('```js\nconst a = 1 < 2')
    expect(html).toBe('<pre><code>const a = 1 &lt; 2</code></pre>')
    html = push('\n```\n**结论**')
    expect(html).toBe('<pre><code>const a = 1 &lt; 2</code></pre><p><strong>结论</strong></p>')

    // 未闭合链接：先字面量，补全后变 <a>
    acc = ''
    html = push('[文档](https://exa')
    expect(html).not.toContain('<a ')
    html = push('mple.com)')
    expect(html).toBe(
      '<p><a href="https://example.com" target="_blank" rel="noopener noreferrer">文档</a></p>',
    )
  })
})

// ── 页面里的 Markdown 渲染 / 安全 ──────────────────────────────────

describe('智能体对话页 · Markdown 渲染与安全', () => {
  it('历史消息：助手正文走 Markdown，用户消息保持纯文本', async () => {
    const { w } = await mountAgent({
      sessions: [makeSession({ id: 11, title: '饮食建议' })],
      messages: {
        11: pageOf([
          {
            id: 1,
            role: 'user',
            content: '**用户不加粗** 和 `用户不代码`',
            toolCalls: null,
            references: [],
            elapsedMs: null,
            createdAt: '',
          },
          {
            id: 2,
            role: 'assistant',
            content: [
              '## 饮食建议',
              '',
              '**每公斤体重 1.6 克** 蛋白质，约 `120 g`。',
              '',
              '- 多喝水',
              '- 早点睡',
              '',
              '> 引用里的 **重点**',
              '',
              '```js',
              'const a = 1 < 2',
              '```',
              '',
              '[资料](https://example.com/doc)',
            ].join('\n'),
            toolCalls: null,
            references: [],
            elapsedMs: 4200,
            createdAt: '',
          },
        ]),
      },
    })

    // 用户消息纯文本：星号/反引号原样保留，不生成任何标签，也不走 .md
    const user = w.find('.msg.user')
    expect(user.find('.text').text()).toBe('**用户不加粗** 和 `用户不代码`')
    expect(user.find('strong').exists()).toBe(false)
    expect(user.find('code').exists()).toBe(false)
    expect(user.find('.md').exists()).toBe(false)

    // 助手正文：标题 / 粗体 / 行内代码 / 列表 / 引用 / 围栏代码 / 链接
    const md = w.find('.msg.assistant .md')
    expect(md.exists()).toBe(true)
    expect(md.classes()).toContain('text')
    expect(md.find('h2').text()).toBe('饮食建议')
    expect(md.find('strong').text()).toBe('每公斤体重 1.6 克')
    expect(md.find('code').text()).toBe('120 g')
    expect(md.findAll('ul li').map((li) => li.text())).toEqual(['多喝水', '早点睡'])
    expect(md.find('blockquote').text()).toContain('引用里的 重点')
    expect(md.find('blockquote strong').text()).toBe('重点')
    expect(md.find('pre code').text()).toBe('const a = 1 < 2')
    const link = md.find('a')
    expect(link.text()).toBe('资料')
    expect(link.attributes('href')).toBe('https://example.com/doc')
    expect(link.attributes('target')).toBe('_blank')
    expect(link.attributes('rel')).toBe('noopener noreferrer')
    // 用时仍正常显示
    expect(w.find('.msg-elapsed').text()).toContain('用时 4.2 秒')
  })

  it('流式增量：每个 delta 重渲染；未闭合语法先字面量、闭合后成型；历史和流式同一套渲染', async () => {
    const { w, socket } = await mountAgent({ sessions: [makeSession({ id: 11 })] })
    const ws = socket()
    ws.open()
    await w.find('.composer-input').setValue('怎么吃')
    await w.find('.send-btn').trigger('click')
    await flushPromises()
    ws.emit({ type: 'start', generationId: 'g-md', sessionId: 11, userMessageId: 1 })

    ws.emit({ type: 'delta', content: '## 建议\n\n**每公斤' })
    await flushPromises()
    expect(w.find('.msg.assistant .md h2').text()).toBe('建议')
    // 未闭合的 ** 保持字面量，不出现半截 <strong>
    expect(w.find('.msg.assistant .md strong').exists()).toBe(false)
    expect(w.find('.msg.assistant .md').text()).toContain('**每公斤')

    ws.emit({ type: 'delta', content: '体重 1.6 克**\n\n- 多喝水' })
    await flushPromises()
    expect(w.find('.msg.assistant .md strong').text()).toBe('每公斤体重 1.6 克')
    expect(w.findAll('.msg.assistant .md ul li')).toHaveLength(1)

    ws.emit({ type: 'delta', content: '\n- 早点睡\n\n```js\nconst a = 1 < 2' })
    await flushPromises()
    expect(w.findAll('.msg.assistant .md ul li')).toHaveLength(2)
    // 未闭合围栏（流式中）也按代码块渲染，内容被转义
    expect(w.find('.msg.assistant .md pre code').text()).toBe('const a = 1 < 2')

    ws.emit({ type: 'delta', content: '\n```' })
    await flushPromises()
    expect(w.find('.msg.assistant .md pre code').text()).toBe('const a = 1 < 2')
    expect(w.find('.msg.assistant .md').text()).not.toContain('```')

    ws.emit({
      type: 'done',
      generationId: 'g-md',
      sessionId: 11,
      messageId: 2,
      elapsedMs: 600,
      tools: [],
      references: [],
      stopped: false,
    })
    await flushPromises()
    expect(w.find('.msg.assistant .md strong').text()).toBe('每公斤体重 1.6 克')
    expect(w.find('.msg.assistant .md h2').text()).toBe('建议')
  })

  it('XSS：助手正文里的 <script> / <img onerror> / javascript: 链接不变成可执行 HTML；用户消息也只当文本', async () => {
    const userText = '<img src=x onerror="alert(1)">'
    const assistantText = [
      '<script>alert(1)</script>',
      '',
      '<img src=x onerror="alert(1)">',
      '',
      '**<script>alert(2)</script>**',
      '',
      '[点我](javascript:alert(1))',
      '',
      '> <iframe src="javascript:alert(1)"></iframe>',
      '',
      '```',
      '<svg onload="alert(1)"></svg>',
      '```',
    ].join('\n')
    const { w } = await mountAgent({
      sessions: [makeSession({ id: 11, title: '安全' })],
      messages: {
        11: pageOf([
          {
            id: 1,
            role: 'user',
            content: userText,
            toolCalls: null,
            references: [],
            elapsedMs: null,
            createdAt: '',
          },
          {
            id: 2,
            role: 'assistant',
            content: assistantText,
            toolCalls: null,
            references: [],
            elapsedMs: 1000,
            createdAt: '',
          },
        ]),
      },
    })

    // 消息内容不能生成任何可执行元素
    expect(w.find('.msg script').exists()).toBe(false)
    expect(w.find('.msg img').exists()).toBe(false)
    expect(w.find('.msg iframe').exists()).toBe(false)
    expect(w.find('.msg svg').exists()).toBe(false)
    expect(w.find('.msg [onerror]').exists()).toBe(false)
    expect(w.find('.msg [onload]').exists()).toBe(false)
    // javascript: 链接不生成 <a>
    expect(w.find('.msg a').exists()).toBe(false)
    // 用户消息仍是纯文本
    expect(w.find('.msg.user .text').text()).toBe(userText)
    // 原文以转义后的文本形式可见
    const mdText = w.find('.msg.assistant .md').text()
    expect(mdText).toContain('<script>alert(1)</script>')
    expect(mdText).toContain('[点我](javascript:alert(1))')
    expect(w.find('.msg.assistant .md strong').text()).toBe('<script>alert(2)</script>')
    // 最终组件 HTML 里没有可执行标签
    const html = w.html()
    expect(html).not.toMatch(/<script/i)
    expect(html).not.toMatch(/<img/i)
    expect(html).not.toMatch(/<iframe/i)
    expect(html).not.toMatch(/<svg/i)
  })
})

// ── 侧栏删除按钮与输入提示 ─────────────────────────────────────────

describe('智能体对话页 · 侧栏删除按钮与输入提示', () => {
  it('当前会话默认态不常驻显示删除按钮：仅 hover / focus-within 出现', () => {
    // CSS 在 jsdom 里不生效，这里直接钉源码：去掉 active 常驻规则，保留 hover / focus-within
    expect(agentViewSource).not.toMatch(/\.session-row\.active\s+\.session-delete/)
    expect(agentViewSource).toMatch(/\.session-row:hover\s+\.session-delete/)
    expect(agentViewSource).toMatch(/\.session-row:focus-within\s+\.session-delete/)
    // 默认隐藏（opacity: 0），触屏点选聚焦后由 :focus-within 显示
    expect(agentViewSource).toMatch(/\.session-delete\s*\{[^}]*opacity:\s*0;/)
  })

  it('placeholder 精简为短句；Enter / Shift+Enter 提示只在 footer 出现一次', async () => {
    const { w } = await mountAgent({ sessions: [] })
    const placeholder = w.find('.composer-input').attributes('placeholder')
    expect(placeholder).toBe('说点什么…')
    expect(placeholder).not.toContain('Shift+Enter')
    const footer = w.find('.composer-hint').text()
    expect(footer).toContain('Enter 发送 · Shift+Enter 换行 · 图片 / 文件仅本轮有效')
    expect(footer).not.toContain('历史里不保留图片')

    // 有当前会话时用「继续对话…」（同样不带键盘提示）
    active?.unmount()
    active = null
    const { w: withSession } = await mountAgent({ sessions: [makeSession({ id: 11 })] })
    expect(withSession.find('.composer-input').attributes('placeholder')).toBe('继续对话…')
    expect(withSession.find('.composer-hint').text()).toContain(
      'Enter 发送 · Shift+Enter 换行 · 图片 / 文件仅本轮有效',
    )
  })
})

// ── 历史消息的停止标记（V17 stopped） ──────────────────────────────

describe('智能体对话页 · 历史消息的停止标记', () => {
  it('历史里 stopped=true 的助手消息刷新后仍显示「已停止」；stopped=false 的不显示', async () => {
    const { w } = await mountAgent({
      sessions: [makeSession({ id: 11, title: '停止的对话', messageCount: 3 })],
      messages: {
        11: pageOf([
          {
            id: 1,
            role: 'user',
            content: '帮我写个计划',
            toolCalls: null,
            references: [],
            elapsedMs: null,
            stopped: false,
            createdAt: '',
          },
          {
            id: 2,
            role: 'assistant',
            content: '第一步先热身，第二步',
            toolCalls: null,
            references: [],
            elapsedMs: 800,
            stopped: true,
            createdAt: '',
          },
          {
            id: 3,
            role: 'assistant',
            content: '完整回答',
            toolCalls: null,
            references: [],
            elapsedMs: 4200,
            stopped: false,
            createdAt: '',
          },
        ]),
      },
    })

    const assistants = w.findAll('.msg.assistant')
    expect(assistants).toHaveLength(2)
    // 被停止的半截回答：内容保留、标「已停止」、用时照常
    expect(assistants[0].find('.text').text()).toBe('第一步先热身，第二步')
    expect(assistants[0].find('.msg-stopped').text()).toBe('已停止')
    expect(assistants[0].find('.msg-elapsed').text()).toContain('用时 0.8 秒')
    // 正常完成的不显示「已停止」
    expect(assistants[1].find('.text').text()).toBe('完整回答')
    expect(assistants[1].find('.msg-stopped').exists()).toBe(false)
    expect(assistants[1].find('.msg-elapsed').text()).toContain('用时 4.2 秒')
    // user 消息不受影响
    expect(w.find('.msg.user').text()).toContain('帮我写个计划')
    expect(w.find('.msg.user .msg-stopped').exists()).toBe(false)
  })

  it('旧数据（消息里没有 stopped 字段）不误显示「已停止」', async () => {
    const { w } = await mountAgent({
      sessions: [makeSession({ id: 11 })],
      messages: {
        11: pageOf([
          {
            id: 1,
            role: 'assistant',
            content: '旧回答',
            toolCalls: null,
            references: [],
            elapsedMs: 1000,
            createdAt: '',
          },
        ]),
      },
    })
    expect(w.find('.msg.assistant .text').text()).toBe('旧回答')
    expect(w.find('.msg-stopped').exists()).toBe(false)
  })
})
