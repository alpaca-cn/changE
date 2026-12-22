import { callApi } from './training'

/**
 * 智能体域的 API 客户端：模型配置、会话/消息 REST、以及流式对话的 WebSocket 客户端。
 *
 * **注意这个文件里没有 apiKey 的读回。** 后端的 `GET /api/agent/config` 只认
 * `configured / model`（管理员还会看到 `baseUrl`），key 只在**发出去**的方向存在
 * （`AgentConfigInput`），从不读回来。普通用户的 `GET /api/agent/config` 连
 * `baseUrl` 都没有——那是管理员才维护的东西。
 *
 * WebSocket 契约见 `docs/接口文档.md` 第 5 节与 `ChatWebSocketHandler`：
 * 同一连接可复用，一条会话同一时刻只跑一个生成；`done` / `error` 才是终止帧。
 */

/** 模型配置。普通用户没有 `baseUrl`（后端不下发），管理员才有。 */
export interface AgentConfig {
  configured: boolean
  baseUrl?: string
  model: string
}

/** 写配置时传的字段。三个都可省略：省略 = 这项不动（apiKey 传空串 = 清除）。 */
export interface AgentConfigInput {
  baseUrl?: string
  model?: string
  apiKey?: string
}

/** 一轮非流式对话的结果（WebSocket 失败时的降级路径用）。`tools` 是本轮真正执行过的工具名。 */
export interface AgentChatResult {
  reply: string
  tools: string[]
  sessionId: number
}

/**
 * 旧版 `/api/agent/history` 的一条历史消息（保留导出供兼容）。
 * 新页面不再使用这个接口，改用 `listMessages()` 的分页消息形状。
 */
export interface AgentMessage {
  role: 'user' | 'assistant' | 'tool'
  content: string | null
  tool_calls: string | null
  created_at: string
}

/** 一条参考来源：回答里实际引用到的知识库片段。 */
export interface AgentReference {
  documentId: number
  fileName: string
  content: string
  score: number
}

/** 会话列表里的一行。 */
export interface AgentSession {
  id: number
  title: string
  createdAt: string
  updatedAt: string
  messageCount: number
}

/** 某会话历史里的一条消息。`toolCalls` 无工具时为 null。 */
export interface AgentSessionMessage {
  id: number
  role: 'user' | 'assistant'
  content: string
  toolCalls: string[] | null
  references: AgentReference[]
  elapsedMs: number | null
  /**
   * 这一轮是否被停止 / 断线提前结束（V17 起后端落库）。
   * 旧数据与 user 消息为 false / 缺省；前端只在 `=== true` 时显示「已停止」。
   */
  stopped?: boolean
  createdAt: string
}

/** 分页消息。`GET /api/agent/sessions/{id}/messages?page=1&size=50`。 */
export interface AgentMessagePage {
  items: AgentSessionMessage[]
  total: number
  page: number
  size: number
}

// ── 小工具：把后端返回的形状收窄成前端的类型 ─────────────────────

function asRecord(value: unknown): Record<string, unknown> | null {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
    ? (value as Record<string, unknown>)
    : null
}

function isFiniteNumber(value: unknown): value is number {
  return typeof value === 'number' && Number.isFinite(value)
}

function normalizeReference(raw: unknown): AgentReference | null {
  const o = asRecord(raw)
  if (o === null) return null
  if (!isFiniteNumber(o.documentId)) return null
  if (typeof o.fileName !== 'string' || typeof o.content !== 'string') return null
  if (!isFiniteNumber(o.score)) return null
  return { documentId: o.documentId, fileName: o.fileName, content: o.content, score: o.score }
}

function normalizeReferences(raw: unknown): AgentReference[] {
  if (!Array.isArray(raw)) return []
  const out: AgentReference[] = []
  for (const item of raw) {
    const ref = normalizeReference(item)
    if (ref !== null) out.push(ref)
  }
  return out
}

/**
 * `toolCalls` 契约上是 `string[] | null`，但旧版历史里存的是 JSON 数组字符串
 * （见 docs/接口文档.md 5.3）。两种都收下，界面就不用关心后端存的是哪种。
 */
function normalizeToolCalls(raw: unknown): string[] | null {
  let value: unknown = raw
  if (typeof raw === 'string') {
    try {
      value = JSON.parse(raw)
    } catch {
      return null
    }
  }
  if (!Array.isArray(value)) return null
  return value.filter((x): x is string => typeof x === 'string' && x !== '')
}

function normalizeSessionMessage(raw: unknown): AgentSessionMessage | null {
  const o = asRecord(raw)
  if (o === null) return null
  if (o.role !== 'user' && o.role !== 'assistant') return null
  return {
    id: isFiniteNumber(o.id) ? o.id : 0,
    role: o.role,
    content: typeof o.content === 'string' ? o.content : '',
    toolCalls: normalizeToolCalls(o.toolCalls),
    references: normalizeReferences(o.references),
    elapsedMs: isFiniteNumber(o.elapsedMs) ? o.elapsedMs : null,
    ...(typeof o.stopped === 'boolean' ? { stopped: o.stopped } : {}),
    createdAt: typeof o.createdAt === 'string' ? o.createdAt : '',
  }
}

function normalizeSession(raw: unknown): AgentSession | null {
  const o = asRecord(raw)
  if (o === null) return null
  if (!isFiniteNumber(o.id)) return null
  const createdAt = typeof o.createdAt === 'string' ? o.createdAt : ''
  const updatedAt = typeof o.updatedAt === 'string' ? o.updatedAt : createdAt
  return {
    id: o.id,
    title: typeof o.title === 'string' && o.title !== '' ? o.title : '新对话',
    createdAt,
    updatedAt,
    messageCount: isFiniteNumber(o.messageCount) ? o.messageCount : 0,
  }
}

// ── 模型配置（旧导出保留） ─────────────────────────────────────────

export function getAgentConfig(): Promise<AgentConfig> {
  return callApi('GET', '/api/agent/config') as Promise<AgentConfig>
}

export function putAgentConfig(input: AgentConfigInput): Promise<AgentConfig> {
  return callApi('POST', '/api/agent/config', input) as Promise<AgentConfig>
}

/**
 * 服务商当前可用的模型列表。
 *
 * **为什么不让人手打型号**：型号会下线。让界面把服务商**真实存在的 id** 拉回来选，
 * 就不会再撞 `model_not_found` 的墙。后端回的是 `{ models: [...] }`，不是裸数组。
 */
export async function listModels(): Promise<string[]> {
  const raw = await callApi('GET', '/api/agent/models', undefined, 30_000)
  const models = (raw as { models?: unknown } | null)?.models
  if (!Array.isArray(models)) {
    throw new Error('后端返回的模型列表格式不对（期望 { models: [...] }）')
  }
  return models.filter((m): m is string => typeof m === 'string')
}

// ── 非流式对话（降级路径；DietView 的拍照记一餐也在用） ────────────

const CHAT_TIMEOUT_MS = 180_000

/**
 * 一轮对话。`imageDataUrl` 可选，必须是 `data:image/...;base64,...`。
 *
 * `sessionId` 只在 WebSocket 降级时由会话页传入：传了就把这一轮落进该会话；
 * 不传则由后端决定（新建 / 最近会话）。DietView 只传前两个参数。
 */
export interface AgentAttachmentInput {
  name: string
  mime: string
  /** base64 data URL（原始字节） */
  dataUrl: string
}

export interface AgentChatOptions {
  /** P8：本轮带的文件（最多 3 个，后端再校验） */
  attachments?: AgentAttachmentInput[]
  /** P8：联网搜索开关；false 时 web_search 不下发给模型 */
  webSearch?: boolean
}

export function chat(
  message: string,
  imageDataUrl?: string,
  sessionId?: number,
  options: AgentChatOptions = {},
): Promise<AgentChatResult> {
  const body: {
    message: string
    imageDataUrl?: string
    sessionId?: number
    attachments?: AgentAttachmentInput[]
    webSearch?: boolean
  } = { message }
  if (imageDataUrl !== undefined) body.imageDataUrl = imageDataUrl
  if (sessionId !== undefined) body.sessionId = sessionId
  if (options.attachments !== undefined && options.attachments.length > 0) body.attachments = options.attachments
  if (options.webSearch === true) body.webSearch = true
  return callApi('POST', '/api/agent/chat', body, CHAT_TIMEOUT_MS) as Promise<AgentChatResult>
}

/** 旧版历史接口（保留导出；新页面改用 `listMessages`）。 */
export function history(): Promise<AgentMessage[]> {
  return callApi('GET', '/api/agent/history') as Promise<AgentMessage[]>
}


// ── 会话与消息 ─────────────────────────────────────────────────────

/** 当前用户自己的会话列表（最近的在前）。 */
export async function listSessions(): Promise<AgentSession[]> {
  const raw = await callApi('GET', '/api/agent/sessions')
  if (!Array.isArray(raw)) {
    throw new Error('后端返回的会话列表格式不对（期望数组）')
  }
  const out: AgentSession[] = []
  for (const item of raw) {
    const s = normalizeSession(item)
    if (s !== null) out.push(s)
  }
  return out
}

/** 新建一个空会话（201）。新页面不预建会话；这个函数留给需要显式建会话的调用方。 */
export async function createSession(title?: string): Promise<AgentSession> {
  const body = title === undefined ? {} : { title }
  const raw = await callApi('POST', '/api/agent/sessions', body)
  const s = normalizeSession(raw)
  if (s === null) {
    throw new Error('后端返回的新建会话结果格式不对（缺少 id）')
  }
  return s
}

/** 删除会话及其消息（204，无 body）。 */
export async function deleteSession(sessionId: number): Promise<void> {
  await callApi('POST', `/api/agent/sessions/${sessionId}/delete`)
}

/** 某会话的历史消息（分页，按 id 升序）。 */
export async function listMessages(
  sessionId: number,
  page = 1,
  size = 50,
): Promise<AgentMessagePage> {
  const raw = await callApi(
    'GET',
    `/api/agent/sessions/${sessionId}/messages?page=${page}&size=${size}`,
  )
  const o = asRecord(raw)
  if (o === null || !Array.isArray(o.items)) {
    throw new Error('后端返回的消息列表格式不对（期望 { items: [...] }）')
  }
  const items: AgentSessionMessage[] = []
  for (const item of o.items) {
    const m = normalizeSessionMessage(item)
    if (m !== null) items.push(m)
  }
  return {
    items,
    total: isFiniteNumber(o.total) ? o.total : items.length,
    page: isFiniteNumber(o.page) ? o.page : page,
    size: isFiniteNumber(o.size) ? o.size : size,
  }
}

// ── WebSocket 协议类型 ─────────────────────────────────────────────

export interface AgentStartEvent {
  type: 'start'
  generationId: string
  sessionId: number
  userMessageId: number
}

export interface AgentToolEvent {
  type: 'tool'
  name: string
  args: Record<string, unknown>
}

export interface AgentToolResultEvent {
  type: 'tool_result'
  name: string
  hits?: number
  error?: string
}

export interface AgentDeltaEvent {
  type: 'delta'
  content: string
}

export interface AgentDoneEvent {
  type: 'done'
  generationId: string
  sessionId: number
  messageId: number
  elapsedMs: number
  tools: string[]
  references: AgentReference[]
  stopped: boolean
}

/** 服务端错误。`generationId` 是后端附带的定位信息（可能没有，例如 start 之前的错误）。 */
export interface AgentErrorEvent {
  type: 'error'
  message: string
  generationId?: string
}

export interface AgentPongEvent {
  type: 'pong'
}

export type AgentServerEvent =
  | AgentStartEvent
  | AgentToolEvent
  | AgentToolResultEvent
  | AgentDeltaEvent
  | AgentDoneEvent
  | AgentErrorEvent
  | AgentPongEvent

export type AgentClientFrame =
  | { type: 'chat'; message: string; sessionId?: number; imageDataUrl?: string; attachments?: AgentAttachmentInput[]; webSearch?: boolean }
  | { type: 'stop'; generationId: string }
  | { type: 'ping' }

/** 拼 WebSocket 地址：与页面同源，token 放 query（浏览器 WS 不能自定义请求头）。 */
export interface AgentSocketLocation {
  protocol: string
  host: string
}

export function agentSocketUrl(
  token: string,
  loc: AgentSocketLocation = window.location,
): string {
  const scheme = loc.protocol === 'https:' ? 'wss' : 'ws'
  return `${scheme}://${loc.host}/ws/agent?token=${encodeURIComponent(token)}`
}

/**
 * 把一帧文本解析成服务端事件。
 *
 * 坏 JSON、非对象、不认识的 type、字段类型不对——一律返回 null 忽略，
 * 绝不让一条脏帧把整条消息流打断。
 */
export function parseAgentEvent(raw: string): AgentServerEvent | null {
  if (typeof raw !== 'string' || raw === '') return null
  let data: unknown
  try {
    data = JSON.parse(raw)
  } catch {
    return null
  }
  const m = asRecord(data)
  if (m === null) return null
  switch (m.type) {
    case 'start': {
      if (
        typeof m.generationId !== 'string' ||
        !isFiniteNumber(m.sessionId) ||
        !isFiniteNumber(m.userMessageId)
      ) {
        return null
      }
      return {
        type: 'start',
        generationId: m.generationId,
        sessionId: m.sessionId,
        userMessageId: m.userMessageId,
      }
    }
    case 'tool': {
      if (typeof m.name !== 'string' || m.name === '') return null
      const args = asRecord(m.args)
      return { type: 'tool', name: m.name, args: args ?? {} }
    }
    case 'tool_result': {
      if (typeof m.name !== 'string' || m.name === '') return null
      const event: AgentToolResultEvent = { type: 'tool_result', name: m.name }
      if (isFiniteNumber(m.hits)) event.hits = m.hits
      if (typeof m.error === 'string' && m.error !== '') event.error = m.error
      return event
    }
    case 'delta': {
      if (typeof m.content !== 'string') return null
      return { type: 'delta', content: m.content }
    }
    case 'done': {
      if (!isFiniteNumber(m.sessionId)) return null
      return {
        type: 'done',
        generationId: typeof m.generationId === 'string' ? m.generationId : '',
        sessionId: m.sessionId,
        messageId: isFiniteNumber(m.messageId) ? m.messageId : 0,
        elapsedMs: isFiniteNumber(m.elapsedMs) ? m.elapsedMs : 0,
        tools: Array.isArray(m.tools)
          ? m.tools.filter((t): t is string => typeof t === 'string')
          : [],
        references: normalizeReferences(m.references),
        stopped: m.stopped === true,
      }
    }
    case 'error': {
      if (typeof m.message !== 'string') return null
      const event: AgentErrorEvent = { type: 'error', message: m.message }
      if (typeof m.generationId === 'string' && m.generationId !== '') {
        event.generationId = m.generationId
      }
      return event
    }
    case 'pong':
      return { type: 'pong' }
    default:
      return null
  }
}

// ── WebSocket 客户端 ───────────────────────────────────────────────

export interface AgentSocketCloseInfo {
  code: number
  reason: string
  wasClean: boolean
}

export interface AgentSocketHandlers {
  /** 收到一条合法的服务端事件。 */
  onEvent: (event: AgentServerEvent) => void
  /** 连接打开（可发送 chat 了）。 */
  onOpen?: () => void
  /** 连接出错。注意：浏览器随后通常还会触发 onClose；调用方需自行幂等。 */
  onError?: () => void
  /** 连接关闭（主动 `close()` 不会再触发这个回调）。 */
  onClose?: (info: AgentSocketCloseInfo) => void
}

interface OpenWaiter {
  resolve: (ok: boolean) => void
  timer: ReturnType<typeof setTimeout>
}

const WS_OPEN = 1

/**
 * 智能体 WebSocket 的一层薄封装。
 *
 * 只负责：拼 URL、建连、发帧、解析帧、暴露「等连接打开」的 Promise。
 * 重连策略、降级、断线后的消息状态都由页面决定（页面才知道当前是哪一轮）。
 *
 * 连接失败（构造抛错 / error / 在 open 之前 close）时，`waitForOpen` 会立即
 * 以 `false` 结束——页面据此回退到非流式 `POST /api/agent/chat`。
 */
export class AgentSocket {
  readonly url: string
  private ws: WebSocket | null = null
  private waiters: OpenWaiter[] = []

  constructor(
    token: string,
    private readonly handlers: AgentSocketHandlers,
    loc?: AgentSocketLocation,
  ) {
    this.url = agentSocketUrl(token, loc)
  }

  /** 连接状态：closed（还没建/已断）、connecting、open。 */
  get state(): 'closed' | 'connecting' | 'open' {
    if (this.ws === null) return 'closed'
    if (this.ws.readyState === 0) return 'connecting'
    if (this.ws.readyState === 1) return 'open'
    return 'closed'
  }

  isOpen(): boolean {
    return this.ws !== null && this.ws.readyState === WS_OPEN
  }

  /** 建连。已经连着或正在连时什么都不做；构造失败会触发 `onError` 并把状态留在 closed。 */
  connect(): void {
    if (this.ws !== null && (this.ws.readyState === 0 || this.ws.readyState === 1)) return

    const Ctor = globalThis.WebSocket
    if (typeof Ctor !== 'function') {
      this.failWaiters()
      this.handlers.onError?.()
      return
    }

    let ws: WebSocket
    try {
      ws = new Ctor(this.url)
    } catch {
      // URL 非法 / 环境不支持 / 测试里构造抛错：按连接失败处理
      this.failWaiters()
      this.handlers.onError?.()
      return
    }
    this.ws = ws

    ws.onopen = () => {
      if (this.ws !== ws) return
      this.resolveWaiters(true)
      this.handlers.onOpen?.()
    }
    ws.onmessage = (ev: MessageEvent) => {
      if (this.ws !== ws) return
      if (typeof ev.data !== 'string') return
      const event = parseAgentEvent(ev.data)
      if (event !== null) this.handlers.onEvent(event)
    }
    ws.onerror = () => {
      if (this.ws !== ws) return
      this.failWaiters()
      // 还没连上就出错：丢弃这条连接，免得 onclose 不来时一直卡在 connecting
      if (ws.readyState === 0) this.ws = null
      this.handlers.onError?.()
    }
    ws.onclose = (ev: CloseEvent) => {
      if (this.ws !== ws) return
      this.ws = null
      this.failWaiters()
      this.handlers.onClose?.({
        code: typeof ev.code === 'number' ? ev.code : 1006,
        reason: typeof ev.reason === 'string' ? ev.reason : '',
        wasClean: ev.wasClean === true,
      })
    }
  }

  /**
   * 等连接打开。已打开 → true；已经关闭 → false（不傻等）；正在连接 → 等 open / 超时。
   * 超时或连接失败都会清理 waiter，不会泄漏定时器。
   */
  waitForOpen(timeoutMs: number): Promise<boolean> {
    if (this.isOpen()) return Promise.resolve(true)
    if (this.state === 'closed') return Promise.resolve(false)
    return new Promise<boolean>((resolve) => {
      const entry: OpenWaiter = {
        resolve: (ok: boolean) => {
          clearTimeout(entry.timer)
          resolve(ok)
        },
        timer: undefined as unknown as ReturnType<typeof setTimeout>,
      }
      entry.timer = setTimeout(() => {
        this.waiters = this.waiters.filter((w) => w !== entry)
        resolve(false)
      }, Math.max(0, timeoutMs))
      this.waiters.push(entry)
    })
  }

  /** 发一条 chat。连接没打开或底层 send 抛错时返回 false（调用方据此降级）。 */
  sendChat(input: {
    message: string
    sessionId?: number
    imageDataUrl?: string
    attachments?: AgentAttachmentInput[]
    webSearch?: boolean
  }): boolean {
    const frame: AgentClientFrame = { type: 'chat', message: input.message }
    if (input.sessionId !== undefined) frame.sessionId = input.sessionId
    if (input.imageDataUrl !== undefined) frame.imageDataUrl = input.imageDataUrl
    if (input.attachments !== undefined && input.attachments.length > 0) frame.attachments = input.attachments
    if (input.webSearch === true) frame.webSearch = true
    return this.send(frame)
  }

  sendStop(generationId: string): boolean {
    return this.send({ type: 'stop', generationId })
  }

  sendPing(): boolean {
    return this.send({ type: 'ping' })
  }

  /** 主动关闭（卸载页面时）。不会触发 `onClose`/`onError`。 */
  close(): void {
    this.failWaiters()
    const ws = this.ws
    this.ws = null
    if (ws !== null) {
      try {
        ws.close()
      } catch {
        /* 已经断了也无所谓：主动关闭本来就不该抛给界面 */
      }
    }
  }

  private send(frame: AgentClientFrame): boolean {
    const ws = this.ws
    if (ws === null || ws.readyState !== WS_OPEN) return false
    try {
      ws.send(JSON.stringify(frame))
      return true
    } catch {
      return false
    }
  }

  private resolveWaiters(ok: boolean): void {
    const pending = this.waiters
    this.waiters = []
    for (const w of pending) w.resolve(ok)
  }

  private failWaiters(): void {
    this.resolveWaiters(false)
  }
}
