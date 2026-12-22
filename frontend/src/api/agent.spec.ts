import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { installFetchMock } from './__testing__/fetch-mock'
import {
  AgentSocket,
  agentSocketUrl,
  chat,
  createSession,
  deleteSession,
  getAgentConfig,
  history,
  listMessages,
  listModels,
  listSessions,
  parseAgentEvent,
  putAgentConfig,
  type AgentServerEvent,
} from './agent'

/**
 * 智能体 API 客户端测试：REST 用项目统一的 fetch 替身，WebSocket 用可控假类。
 *
 * 这里钉的是「发出去的帧/请求体长什么样」与「收进来的脏数据怎么归一化」，
 * 页面交互在 views/agent.spec.ts。
 */
const invokeMock = installFetchMock()

interface Req {
  method: string
  path: string
  body?: string
}

function reqs(): Req[] {
  return invokeMock.mock.calls.map((c) => c[1] as unknown as Req)
}

function jsonBody(req: Req): Record<string, unknown> {
  return JSON.parse(req.body ?? '{}') as Record<string, unknown>
}

function reply(status: number, body: unknown) {
  invokeMock.mockResolvedValue({
    status,
    body: typeof body === 'string' ? body : JSON.stringify(body),
  })
}

/** 可完全操控的 WebSocket 假类：记录 URL / 帧，手动触发 open/message/error/close。 */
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

  // ── 测试辅助 ───────────────────────────────────────────────
  open(): void {
    this.readyState = 1
    this.onopen?.(new Event('open'))
  }

  emit(data: unknown): void {
    const payload = typeof data === 'string' ? data : JSON.stringify(data)
    this.onmessage?.({ data: payload } as MessageEvent)
  }

  emitRaw(data: unknown): void {
    this.onmessage?.({ data } as MessageEvent)
  }

  fail(): void {
    this.onerror?.(new Event('error'))
  }

  serverClose(code = 1006, reason = ''): void {
    this.readyState = 3
    this.onclose?.({ code, reason, wasClean: false } as CloseEvent)
  }

  frames(): unknown[] {
    return this.sent.map((s) => JSON.parse(s) as unknown)
  }
}

let realWebSocket: typeof WebSocket

beforeEach(() => {
  invokeMock.reset()
  invokeMock.mockReset()
  FakeWebSocket.instances = []
  FakeWebSocket.throwOnConstruct = false
  realWebSocket = globalThis.WebSocket
  globalThis.WebSocket = FakeWebSocket as unknown as typeof WebSocket
})

afterEach(() => {
  globalThis.WebSocket = realWebSocket
  vi.restoreAllMocks()
  vi.useRealTimers()
  invokeMock.reset()
  invokeMock.mockReset()
})

// ── 模型配置 / 旧导出 ──────────────────────────────────────────────

describe('模型配置与旧导出', () => {
  it('普通用户的 config 没有 baseUrl 也能读；保存用 POST', async () => {
    reply(200, { configured: true, model: 'deepseek-chat' })
    const normal = await getAgentConfig()
    expect(normal.configured).toBe(true)
    expect(normal.model).toBe('deepseek-chat')
    expect(normal.baseUrl).toBeUndefined()

    reply(200, { configured: true, baseUrl: 'https://api.deepseek.com/v1', model: 'deepseek-reasoner' })
    const admin = await putAgentConfig({ model: 'deepseek-reasoner', apiKey: 'sk-x' })
    expect(admin.baseUrl).toBe('https://api.deepseek.com/v1')

    expect(reqs().map((r) => r.method)).toEqual(['GET', 'POST'])
    expect(reqs()[0].path).toBe('/api/agent/config')
    expect(reqs()[1].path).toBe('/api/agent/config')
    expect(jsonBody(reqs()[1])).toEqual({ model: 'deepseek-reasoner', apiKey: 'sk-x' })
  })

  it('listModels 拆开 { models: [...] }，坏形状给出明确错误', async () => {
    reply(200, { models: ['qwen3-vl-plus', 'deepseek-chat', 3] })
    await expect(listModels()).resolves.toEqual(['qwen3-vl-plus', 'deepseek-chat'])

    reply(200, { foo: [] })
    await expect(listModels()).rejects.toThrow('模型列表格式不对')
  })

  it('chat：message / imageDataUrl 常驻，sessionId 仅在传入时出现', async () => {
    reply(200, { reply: '好', tools: [], sessionId: 7 })
    await chat('你好', undefined, 7)
    reply(200, { reply: '记好了', tools: ['record_meal'], sessionId: 1 })
    await chat('看图', 'data:image/png;base64,AAAA')

    const calls = reqs()
    expect(calls.map((r) => r.method)).toEqual(['POST', 'POST'])
    expect(calls.map((r) => r.path)).toEqual(['/api/agent/chat', '/api/agent/chat'])
    // 降级时带当前会话：body 里出现 sessionId
    expect(jsonBody(calls[0])).toEqual({ message: '你好', sessionId: 7 })
    // 旧调用方（DietView 拍照记一餐）不传 sessionId：body 里不能多出这个键
    expect(jsonBody(calls[1])).toEqual({
      message: '看图',
      imageDataUrl: 'data:image/png;base64,AAAA',
    })
    expect(jsonBody(calls[1])).not.toHaveProperty('sessionId')
  })

  it('旧 history 仍是 GET；撤销上一步的客户端函数已删除', async () => {
    reply(200, [])
    await expect(history()).resolves.toEqual([])

    const calls = reqs()
    expect(calls[0]).toMatchObject({ method: 'GET', path: '/api/agent/history' })
    // P8：用户要求删掉撤销功能 —— API 客户端不再导出 undo，也不会再发 /api/agent/undo
    const api = await import('./agent')
    expect('undo' in api).toBe(false)
  })

  it('chat：可选的 attachments / webSearch 只在传入时出现（P8）', async () => {
    reply(200, { reply: '好', tools: [], sessionId: 7 })
    await chat('读这个', undefined, 7, {
      attachments: [{ name: 'a.pdf', mime: 'application/pdf', dataUrl: 'data:application/pdf;base64,JVBERg==' }],
      webSearch: true,
    })
    reply(200, { reply: '好', tools: [], sessionId: 7 })
    await chat('普通消息', undefined, undefined, { webSearch: false, attachments: [] })

    const calls = reqs()
    expect(jsonBody(calls[0])).toEqual({
      message: '读这个',
      sessionId: 7,
      webSearch: true,
      attachments: [{ name: 'a.pdf', mime: 'application/pdf', dataUrl: 'data:application/pdf;base64,JVBERg==' }],
    })
    // 默认值不写进 body：空 attachments / webSearch=false 都不出现
    expect(jsonBody(calls[1])).toEqual({ message: '普通消息' })
  })
})

// ── 会话 / 消息 ────────────────────────────────────────────────────

describe('会话与消息 API', () => {
  const S1 = {
    id: 11,
    title: '这周练得怎么样',
    createdAt: '2026-12-17T10:00:00',
    updatedAt: '2026-12-17T10:05:00',
    messageCount: 2,
  }
  const S2 = {
    id: 12,
    title: '深蹲膝盖疼',
    createdAt: '2026-12-16T09:00:00',
    updatedAt: '2026-12-16T09:10:00',
    messageCount: 4,
  }

  it('listSessions：GET /api/agent/sessions，保持最近在前；非数组报错', async () => {
    reply(200, [S1, S2])
    const list = await listSessions()
    expect(list).toEqual([S1, S2])
    expect(reqs()[0]).toMatchObject({ method: 'GET', path: '/api/agent/sessions' })

    reply(200, { items: [] })
    await expect(listSessions()).rejects.toThrow('会话列表格式不对')
  })

  it('createSession：POST 201 正常解析；title 可选', async () => {
    reply(201, {
      id: 21,
      title: '新会话',
      createdAt: '2026-12-17T11:00:00',
      updatedAt: '2026-12-17T11:00:00',
      messageCount: 0,
    })
    const created = await createSession('新会话')
    expect(created.id).toBe(21)
    expect(created.messageCount).toBe(0)

    reply(201, {
      id: 22,
      title: '新对话',
      createdAt: '2026-12-17T11:01:00',
      updatedAt: '2026-12-17T11:01:00',
      messageCount: 0,
    })
    const plain = await createSession()
    expect(plain.title).toBe('新对话')

    const calls = reqs()
    expect(calls[0]).toMatchObject({ method: 'POST', path: '/api/agent/sessions' })
    expect(jsonBody(calls[0])).toEqual({ title: '新会话' })
    expect(calls[1]).toMatchObject({ method: 'POST', path: '/api/agent/sessions' })
    expect(jsonBody(calls[1])).toEqual({})
  })

  it('deleteSession：POST /sessions/{id}/delete，无 body；204 解析为 undefined', async () => {
    reply(204, '')
    await expect(deleteSession(12)).resolves.toBeUndefined()

    const call = reqs()[0]
    expect(call.method).toBe('POST')
    expect(call.path).toBe('/api/agent/sessions/12/delete')
    // 契约：无 body。callApi 在 body === undefined 时不会发 Content-Type/body。
    expect(call.body).toBeUndefined()
  })

  it('listMessages：分页参数正确，并把 toolCalls / references / elapsedMs 归一化', async () => {
    reply(200, {
      items: [
        {
          id: 901,
          role: 'user',
          content: '深蹲膝盖疼怎么办',
          toolCalls: null,
          references: [],
          elapsedMs: null,
          createdAt: '2026-12-17T10:00:00',
        },
        {
          id: 902,
          role: 'assistant',
          content: '根据体检报告…',
          toolCalls: ['search_knowledge'],
          references: [
            {
              documentId: 3,
              fileName: '体检报告.pdf',
              content: '膝关节半月板轻度磨损',
              score: 0.0328,
            },
            // 脏数据：缺字段的参考来源应被丢弃，而不是让整页崩掉
            { documentId: 4, fileName: '坏数据' },
          ],
          elapsedMs: 4200,
          createdAt: '2026-12-17T10:00:04',
        },
        {
          // 旧文档里 toolCalls 是 JSON 字符串；兼容它
          id: 903,
          role: 'assistant',
          content: '旧格式',
          toolCalls: '["search_exercises","record_workout"]',
          references: null,
          elapsedMs: null,
          createdAt: '2026-12-17T10:01:00',
        },
        // 不认识的角色直接丢弃
        { id: 904, role: 'tool', content: 'x', toolCalls: null, references: [] },
      ],
      total: 4,
      page: 2,
      size: 20,
    })

    const page = await listMessages(5, 2, 20)
    expect(reqs()[0]).toMatchObject({
      method: 'GET',
      path: '/api/agent/sessions/5/messages?page=2&size=20',
    })
    expect(page.total).toBe(4)
    expect(page.page).toBe(2)
    expect(page.size).toBe(20)
    expect(page.items).toHaveLength(3)
    expect(page.items[0]).toMatchObject({
      role: 'user',
      toolCalls: null,
      references: [],
      elapsedMs: null,
    })
    expect(page.items[1]).toMatchObject({
      role: 'assistant',
      toolCalls: ['search_knowledge'],
      elapsedMs: 4200,
    })
    expect(page.items[1].references).toEqual([
      { documentId: 3, fileName: '体检报告.pdf', content: '膝关节半月板轻度磨损', score: 0.0328 },
    ])
    expect(page.items[2].toolCalls).toEqual(['search_exercises', 'record_workout'])
    expect(page.items[2].references).toEqual([])
    expect(page.items[2].elapsedMs).toBeNull()
  })

  it('listMessages 默认 page=1&size=50；坏形状报错', async () => {
    reply(200, { items: [], total: 0, page: 1, size: 50 })
    await listMessages(7)
    expect(reqs()[0].path).toBe('/api/agent/sessions/7/messages?page=1&size=50')

    reply(200, { rows: [] })
    await expect(listMessages(7)).rejects.toThrow('消息列表格式不对')
  })
})

// ── WebSocket 协议 ─────────────────────────────────────────────────

describe('WebSocket 协议', () => {
  it('agentSocketUrl：http→ws、https→wss，token 做 URL 编码', () => {
    expect(agentSocketUrl('abc', { protocol: 'http:', host: 'change.test' })).toBe(
      'ws://change.test/ws/agent?token=abc',
    )
    expect(agentSocketUrl('abc', { protocol: 'https:', host: 'change.example.com' })).toBe(
      'wss://change.example.com/ws/agent?token=abc',
    )
    expect(agentSocketUrl('a b+c', { protocol: 'https:', host: 'h' })).toBe(
      'wss://h/ws/agent?token=a%20b%2Bc',
    )
    // 默认取当前页面 location：与页面同源（Vite/Nginx 的 /ws 代理）
    expect(agentSocketUrl('abc')).toMatch(/^ws:\/\/[^/]+\/ws\/agent\?token=abc$/)
  })

  it('parseAgentEvent：解析所有服务端事件', () => {
    expect(parseAgentEvent(JSON.stringify({
      type: 'start', generationId: 'g-1', sessionId: 7, userMessageId: 900,
    }))).toEqual({ type: 'start', generationId: 'g-1', sessionId: 7, userMessageId: 900 })

    expect(parseAgentEvent(JSON.stringify({
      type: 'tool', name: 'search_knowledge', args: { query: '深蹲 膝盖' },
    }))).toEqual({ type: 'tool', name: 'search_knowledge', args: { query: '深蹲 膝盖' } })
    // args 不是对象时兜成 {}，不让整帧作废
    expect(parseAgentEvent(JSON.stringify({ type: 'tool', name: 'x', args: 'oops' }))).toEqual({
      type: 'tool', name: 'x', args: {},
    })

    expect(parseAgentEvent(JSON.stringify({ type: 'tool_result', name: 'search_knowledge', hits: 3 })))
      .toEqual({ type: 'tool_result', name: 'search_knowledge', hits: 3 })
    expect(parseAgentEvent(JSON.stringify({ type: 'tool_result', name: 'x', error: 'boom' })))
      .toEqual({ type: 'tool_result', name: 'x', error: 'boom' })

    expect(parseAgentEvent(JSON.stringify({ type: 'delta', content: '根据' }))).toEqual({
      type: 'delta', content: '根据',
    })

    const done = parseAgentEvent(JSON.stringify({
      type: 'done',
      generationId: 'g-1',
      sessionId: 7,
      messageId: 901,
      elapsedMs: 4200,
      tools: ['search_knowledge', 5],
      references: [
        { documentId: 3, fileName: '体检报告.pdf', content: '片段', score: 0.0328 },
        { documentId: 'bad' },
      ],
      stopped: true,
    }))
    expect(done).toEqual({
      type: 'done',
      generationId: 'g-1',
      sessionId: 7,
      messageId: 901,
      elapsedMs: 4200,
      tools: ['search_knowledge'],
      references: [{ documentId: 3, fileName: '体检报告.pdf', content: '片段', score: 0.0328 }],
      stopped: true,
    })

    expect(parseAgentEvent(JSON.stringify({ type: 'error', message: '模型服务超时' }))).toEqual({
      type: 'error', message: '模型服务超时',
    })
    expect(parseAgentEvent(JSON.stringify({
      type: 'error', message: '会话不存在', generationId: 'g-2',
    }))).toEqual({ type: 'error', message: '会话不存在', generationId: 'g-2' })
    expect(parseAgentEvent(JSON.stringify({ type: 'pong' }))).toEqual({ type: 'pong' })
  })

  it('parseAgentEvent：坏 JSON / 非对象 / 未知类型 / 字段不对 → null', () => {
    expect(parseAgentEvent('')).toBeNull()
    expect(parseAgentEvent('not json')).toBeNull()
    expect(parseAgentEvent('[]')).toBeNull()
    expect(parseAgentEvent('null')).toBeNull()
    expect(parseAgentEvent(JSON.stringify({ type: 'mystery' }))).toBeNull()
    expect(parseAgentEvent(JSON.stringify({ type: 'delta' }))).toBeNull()
    expect(parseAgentEvent(JSON.stringify({ type: 'delta', content: 1 }))).toBeNull()
    expect(parseAgentEvent(JSON.stringify({ type: 'start', generationId: 'g' }))).toBeNull()
    expect(parseAgentEvent(JSON.stringify({ type: 'tool' }))).toBeNull()
    expect(parseAgentEvent(JSON.stringify({ type: 'tool_result' }))).toBeNull()
    expect(parseAgentEvent(JSON.stringify({ type: 'done', generationId: 'g' }))).toBeNull()
    expect(parseAgentEvent(JSON.stringify({ type: 'error' }))).toBeNull()
    expect(parseAgentEvent(JSON.stringify({ type: 'done', sessionId: 1 }))).toMatchObject({
      type: 'done', generationId: '', messageId: 0, elapsedMs: 0, tools: [], references: [], stopped: false,
    })
  })
})

// ── AgentSocket ────────────────────────────────────────────────────

describe('AgentSocket 客户端', () => {
  it('建连 URL 带 token；open 后能发 chat / stop / ping；收到事件解析后回调；close 不触发回调', async () => {
    const events: AgentServerEvent[] = []
    const onOpen = vi.fn()
    const onError = vi.fn()
    const onClose = vi.fn()
    const sock = new AgentSocket('test-access-token', {
      onEvent: (e) => events.push(e),
      onOpen,
      onError,
      onClose,
    })
    expect(sock.state).toBe('closed')
    expect(sock.url).toContain('/ws/agent?token=test-access-token')
    expect(sock.isOpen()).toBe(false)
    // 没连上时发送直接 false（页面据此降级）
    expect(sock.sendChat({ message: '你好' })).toBe(false)
    expect(sock.sendStop('g-1')).toBe(false)

    sock.connect()
    const ws = FakeWebSocket.instances[0]
    expect(ws).toBeDefined()
    expect(ws.url).toBe(sock.url)
    expect(sock.state).toBe('connecting')
    expect(sock.isOpen()).toBe(false)

    const waiting = sock.waitForOpen(5000)
    ws.open()
    await expect(waiting).resolves.toBe(true)
    expect(onOpen).toHaveBeenCalledTimes(1)
    expect(sock.state).toBe('open')
    expect(sock.isOpen()).toBe(true)

    expect(sock.sendChat({ message: '深蹲膝盖疼怎么办' })).toBe(true)
    expect(sock.sendChat({
      message: '',
      sessionId: 7,
      imageDataUrl: 'data:image/jpeg;base64,AAAA',
    })).toBe(true)
    expect(sock.sendChat({
      message: '看看这个文件',
      attachments: [{ name: '计划.txt', mime: 'text/plain', dataUrl: 'data:text/plain;base64,5eGk' }],
      webSearch: true,
    })).toBe(true)
    expect(sock.sendStop('g-1')).toBe(true)
    expect(sock.sendPing()).toBe(true)
    expect(ws.frames()).toEqual([
      { type: 'chat', message: '深蹲膝盖疼怎么办' },
      { type: 'chat', message: '', sessionId: 7, imageDataUrl: 'data:image/jpeg;base64,AAAA' },
      {
        type: 'chat',
        message: '看看这个文件',
        attachments: [{ name: '计划.txt', mime: 'text/plain', dataUrl: 'data:text/plain;base64,5eGk' }],
        webSearch: true,
      },
      { type: 'stop', generationId: 'g-1' },
      { type: 'ping' },
    ])

    ws.emit({ type: 'start', generationId: 'g-1', sessionId: 7, userMessageId: 900 })
    ws.emit({ type: 'tool', name: 'search_knowledge', args: {} })
    ws.emit({ type: 'tool_result', name: 'search_knowledge', hits: 3 })
    ws.emit({ type: 'delta', content: '根据' })
    ws.emit({ type: 'error', message: '模型服务超时' })
    ws.emit({ type: 'pong' })
    expect(events.map((e) => e.type)).toEqual([
      'start', 'tool', 'tool_result', 'delta', 'error', 'pong',
    ])

    sock.close()
    expect(ws.closeCalls).toBe(1)
    expect(sock.state).toBe('closed')
    // 主动关闭不回传 onClose/onError：页面卸载时不该被当成「意外断线」去提示用户
    expect(onClose).not.toHaveBeenCalled()
    expect(onError).not.toHaveBeenCalled()
    // 再关一次也不能抛
    sock.close()
  })

  it('坏帧 / 非字符串帧不会打断事件流', () => {
    const onEvent = vi.fn()
    const sock = new AgentSocket('t', { onEvent })
    sock.connect()
    const ws = FakeWebSocket.instances[0]
    ws.open()
    ws.emit('not json')
    ws.emit({ type: 'mystery' })
    ws.emitRaw(new ArrayBuffer(4))
    expect(onEvent).not.toHaveBeenCalled()
    ws.emit({ type: 'delta', content: '好' })
    expect(onEvent).toHaveBeenCalledWith({ type: 'delta', content: '好' })
  })

  it('连接阶段 error：waitForOpen 立即 false、onError 被调用、状态回 closed', async () => {
    const onError = vi.fn()
    const onClose = vi.fn()
    const sock = new AgentSocket('t', { onEvent: vi.fn(), onError, onClose })
    sock.connect()
    const ws = FakeWebSocket.instances[0]
    const waiting = sock.waitForOpen(5000)
    ws.fail()
    await expect(waiting).resolves.toBe(false)
    expect(onError).toHaveBeenCalledTimes(1)
    expect(sock.state).toBe('closed')
    expect(sock.isOpen()).toBe(false)
    // 连接阶段出错后这条连接被丢弃：下次 connect 会新建
    sock.connect()
    expect(FakeWebSocket.instances).toHaveLength(2)
    expect(FakeWebSocket.instances[1].url).toBe(sock.url)
    expect(onClose).not.toHaveBeenCalled()
  })

  it('打开后被服务端关闭：onClose 收到 code/reason，waitForOpen 的等待者收到 false', async () => {
    const onClose = vi.fn()
    const sock = new AgentSocket('t', { onEvent: vi.fn(), onClose })
    sock.connect()
    const ws = FakeWebSocket.instances[0]
    const waiting = sock.waitForOpen(5000)
    ws.serverClose(1006, 'server down')
    await expect(waiting).resolves.toBe(false)
    expect(onClose).toHaveBeenCalledWith({ code: 1006, reason: 'server down', wasClean: false })
    expect(sock.state).toBe('closed')
    // 断线后可以重连
    sock.connect()
    expect(FakeWebSocket.instances).toHaveLength(2)
    FakeWebSocket.instances[1].open()
    expect(sock.isOpen()).toBe(true)
  })

  it('waitForOpen 超时返回 false，且之后 open 不再影响结果', async () => {
    const sock = new AgentSocket('t', { onEvent: vi.fn() })
    sock.connect()
    const ws = FakeWebSocket.instances[0]
    await expect(sock.waitForOpen(5)).resolves.toBe(false)
    ws.open()
    expect(sock.isOpen()).toBe(true)
  })

  it('构造抛错与 send 抛错都不会把异常抛给调用方', async () => {
    const onError = vi.fn()
    FakeWebSocket.throwOnConstruct = true
    const broken = new AgentSocket('t', { onEvent: vi.fn(), onError })
    expect(() => broken.connect()).not.toThrow()
    expect(onError).toHaveBeenCalledTimes(1)
    expect(broken.state).toBe('closed')
    await expect(broken.waitForOpen(5000)).resolves.toBe(false)
    FakeWebSocket.throwOnConstruct = false

    const sock = new AgentSocket('t', { onEvent: vi.fn() })
    sock.connect()
    const ws = FakeWebSocket.instances[0]
    ws.open()
    ws.throwOnSend = true
    expect(sock.sendChat({ message: '你好' })).toBe(false)
    expect(sock.sendStop('g')).toBe(false)
    ws.throwOnSend = false
    expect(sock.sendChat({ message: '你好' })).toBe(true)
  })
})
