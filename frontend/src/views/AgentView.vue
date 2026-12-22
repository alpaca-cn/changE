<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import {
  AgentSocket,
  chat,
  createSession,
  deleteSession,
  getAgentConfig,
  listMessages,
  listSessions,
  type AgentAttachmentInput,
  type AgentConfig,
  type AgentDoneEvent,
  type AgentServerEvent,
  type AgentSession,
  type AgentSessionMessage,
} from '../api/agent'
import { getToken } from '../api/token'
import { FILE_ACCEPT, MAX_FILES, fileToAttachment } from '../lib/file'
import { renderMarkdown } from '../lib/markdown'
import { currentUser } from '../stores/session'
import {
  formatElapsed,
  formatReferenceScore,
  formatSessionTime,
  isReferenceLong,
  summarizeText,
  titleFromMessage,
  toolStatusText,
  toolsFromHistory,
  type UiMessage,
} from './agent-chat-store'

/**
 * 智能体对话页：流式多会话。
 *
 * 几件容易做错、这里刻意写清楚的事：
 *
 * 1. **发送态只由 `done` / `error` 结束**：点「停止」只是发 stop 帧，气泡里的已生成
 *    内容保留，等后端回 done(stopped=true) 才恢复可发送。生成中禁止切换/新建/删除会话。
 * 2. **连接失败才降级**：WS 还没连上/构造失败/send 抛错 → 回退非流式；
 *    chat 帧已经发出去之后断线属于「生成中中断」，只把气泡标未完成并提示，不再降级
 *    ——否则用户消息和已生成内容会在服务端重复一份。新对话降级时先建会话再 chat，
 *    否则后端「省略 sessionId = 最近会话」的旧语义会把新对话落进上一个旧会话。
 * 3. **start 回来才认会话**：新对话不预建空会话；首条消息经 WS 创建会话，start 带回
 *    sessionId 时先在侧栏插一条乐观会话并选中，done 后再向服务端刷新标题/条数。
 * 4. **事件按 socket 实例归属**：旧 socket 迟到的 close/error 不会影响新 socket 上的
 *    新一轮生成（每个 run 记着自己是在哪条连接上发的）。
 */
const router = useRouter()

const WS_OPEN_TIMEOUT_MS = 2500
const MESSAGE_PAGE_SIZE = 50
const NEAR_BOTTOM_PX = 80

// ── 配置 ───────────────────────────────────────────────────────────
const config = ref<AgentConfig | null>(null)
const configLoading = ref(true)
const configError = ref<string | null>(null)
const configured = computed(() => config.value?.configured === true)
/** 只有管理员能改模型配置；普通用户只读。 */
const isAdmin = computed(() => currentUser.value?.role === 'ADMIN')

// ── 会话侧栏 ───────────────────────────────────────────────────────
const sessions = ref<AgentSession[]>([])
const sessionsLoading = ref(true)
const sessionsError = ref<string | null>(null)
const activeSessionId = ref<number | null>(null)
const confirmingDeleteId = ref<number | null>(null)
const deletingId = ref<number | null>(null)
const deleteError = ref<string | null>(null)
const activeSession = computed(
  () => sessions.value.find((s) => s.id === activeSessionId.value) ?? null,
)

function initialSidebarOpen(): boolean {
  try {
    if (typeof window !== 'undefined' && typeof window.matchMedia === 'function') {
      return !window.matchMedia('(max-width: 900px)').matches
    }
  } catch {
    /* 匹配不到就按桌面处理：侧栏默认展开 */
  }
  return true
}
const sidebarOpen = ref(initialSidebarOpen())

// ── 消息区 ─────────────────────────────────────────────────────────
const messages = ref<UiMessage[]>([])
const messagesTotal = ref(0)
const messagesLoading = ref(false)
const messagesError = ref<string | null>(null)
const expandedRefs = ref<Record<string, boolean>>({})
let messagesEpoch = 0

// ── 输入区 ─────────────────────────────────────────────────────────
const draft = ref('')
const composerError = ref<string | null>(null)
const sending = ref(false)
const fallbackMode = ref(false)
const stopping = ref(false)
const elapsed = ref(0)
/**
 * P8：附件（文件按钮选的，支持 pdf / docx / txt / md / csv / png / jpg / webp）。
 * 所有文件（含图片）都编成 dataUrl 随 chat 帧的 attachments 发送，由后端
 * `AttachmentExtractor` 统一处理：文档走 Tika/POI，图片走视觉模型转成文字（见 lib/file.ts）。
 * 一次最多 3 个；只随本轮生效，不落库。
 */
const attachments = ref<PendingAttachment[]>([])
/** 输入框左侧「联网」开关：打开后本轮才把 web_search 工具下发给模型。 */
const webSearch = ref(false)

interface PendingAttachment {
  key: string
  name: string
  mime: string
  /** data URL（原始字节） */
  dataUrl: string
}

const canSend = computed(
  () =>
    configured.value &&
    !sending.value &&
    (draft.value.trim() !== '' || attachments.value.length > 0),
)
const canStop = computed(() => sending.value && !fallbackMode.value && !stopping.value)

const inputPlaceholder = computed(() => {
  if (!configured.value) {
    if (configError.value !== null) return '模型配置读取失败，暂时无法发送'
    return isAdmin.value ? '请先在设置中配置模型' : '模型由管理员统一配置，暂时无法发送'
  }
  // 提示语保持短：Enter / Shift+Enter 的说明在输入区 footer，不重复塞进 placeholder
  return activeSessionId.value === null ? '说点什么…' : '继续对话…'
})

const showConfigWarning = computed(
  () =>
    (configError.value !== null || (config.value !== null && !configured.value)) &&
    messages.value.length > 0,
)

type EmptyMode = 'loading' | 'config-error' | 'unconfigured' | 'session-empty' | 'welcome'
const emptyMode = computed<EmptyMode>(() => {
  if (configLoading.value) return 'loading'
  if (configError.value !== null) return 'config-error'
  if (!configured.value) return 'unconfigured'
  if (activeSessionId.value !== null) return 'session-empty'
  return 'welcome'
})

// ── 滚动跟随 ───────────────────────────────────────────────────────
const scroller = ref<HTMLElement | null>(null)
const composerEl = ref<HTMLTextAreaElement | null>(null)
const fileInput = ref<HTMLInputElement | null>(null)
let followBottom = true

function isNearBottom(): boolean {
  const el = scroller.value
  if (el === null) return true
  return el.scrollHeight - el.scrollTop - el.clientHeight <= NEAR_BOTTOM_PX
}

function onScrollerScroll() {
  followBottom = isNearBottom()
}

async function scrollToBottom(force = false) {
  await nextTick()
  if (!force && !followBottom) return
  const el = scroller.value
  if (el !== null) el.scrollTop = el.scrollHeight
  followBottom = true
}

// ── 小工具 ─────────────────────────────────────────────────────────
function reason(e: unknown): string {
  return e instanceof Error ? e.message : String(e)
}

let keySeq = 0
function nextKey(prefix: string): string {
  keySeq += 1
  return `${prefix}-${keySeq}`
}

function pushMessage(m: UiMessage) {
  messages.value.push(m)
}

function findMessage(key: string): UiMessage | undefined {
  return messages.value.find((m) => m.key === key)
}

function removeMessage(key: string) {
  const idx = messages.value.findIndex((m) => m.key === key)
  if (idx >= 0) messages.value.splice(idx, 1)
}

/** 在指定消息之前插入一条本地系统提示（例如「建会话失败、已改走最近会话」）。 */
function insertNoticeBefore(messageKey: string, content: string) {
  const notice: UiMessage = {
    key: nextKey('notice'),
    role: 'notice',
    content,
    tools: [],
    references: [],
    createdAt: new Date().toISOString(),
  }
  const idx = messages.value.findIndex((m) => m.key === messageKey)
  if (idx >= 0) messages.value.splice(idx, 0, notice)
  else messages.value.push(notice)
}

function toUiMessage(m: AgentSessionMessage, index: number): UiMessage {
  const key = `hist-${m.id}-${index}`
  if (m.role === 'assistant') {
    return {
      key,
      id: m.id,
      role: 'assistant',
      content: m.content,
      tools: toolsFromHistory(m.toolCalls).map((name, i) => ({
        id: `${key}-tool-${i}`,
        name,
        status: 'called',
      })),
      references: m.references,
      elapsedMs: m.elapsedMs ?? undefined,
      // V17：停止/断线提前结束的助手消息落库为 stopped=true，刷新后仍要标「已停止」；
      // 普通完成与旧数据（缺省/false）不显示。
      ...(m.stopped === true ? { stopped: true } : {}),
      createdAt: m.createdAt,
    }
  }
  return {
    key,
    id: m.id,
    role: 'user',
    content: m.content,
    tools: [],
    references: [],
    createdAt: m.createdAt,
  }
}

// ── 计时（只在生成中显示） ─────────────────────────────────────────
let ticker: ReturnType<typeof setInterval> | null = null
let runBeganAt = 0

function startTicker() {
  stopTicker()
  runBeganAt = Date.now()
  elapsed.value = 0
  ticker = setInterval(() => {
    elapsed.value = (Date.now() - runBeganAt) / 1000
  }, 200)
}

function stopTicker() {
  if (ticker !== null) {
    clearInterval(ticker)
    ticker = null
  }
}

// ── 配置与会话加载 ─────────────────────────────────────────────────
async function loadConfig() {
  configLoading.value = true
  configError.value = null
  try {
    config.value = await getAgentConfig()
  } catch (e) {
    configError.value = reason(e)
  } finally {
    configLoading.value = false
  }
}

function retryConfig() {
  void loadConfig()
}

async function loadMessages(sessionId: number) {
  const epoch = ++messagesEpoch
  messagesLoading.value = true
  messagesError.value = null
  expandedRefs.value = {}
  try {
    const page = await listMessages(sessionId, 1, MESSAGE_PAGE_SIZE)
    if (epoch !== messagesEpoch) return
    messages.value = page.items.map((m, i) => toUiMessage(m, i))
    messagesTotal.value = page.total
    await scrollToBottom(true)
  } catch (e) {
    if (epoch !== messagesEpoch) return
    messagesError.value = reason(e)
  } finally {
    if (epoch === messagesEpoch) messagesLoading.value = false
  }
}

function reloadMessages() {
  if (activeSessionId.value === null) return
  void loadMessages(activeSessionId.value)
}

/**
 * 用服务端列表刷新侧栏；当前会话如果还不在列表里（刚 start / 刚降级落库，服务端
 * 列表还没反映出来）就保留本地乐观条目，别把用户正在看的会话刷没。
 */
async function refreshSessionsSilently() {
  try {
    const list = await listSessions()
    let merged = list
    const active = activeSessionId.value
    if (active !== null && !list.some((s) => s.id === active)) {
      const local = sessions.value.find((s) => s.id === active)
      if (local !== undefined) merged = [local, ...list]
    }
    sessions.value = merged
    sessionsError.value = null
  } catch {
    // 列表刷新失败不该打断对话；保留当前列表
  }
}

async function selectSession(id: number) {
  if (sending.value) return
  if (
    id === activeSessionId.value &&
    messages.value.length > 0 &&
    !messagesLoading.value &&
    messagesError.value === null
  ) {
    return
  }
  activeSessionId.value = id
  confirmingDeleteId.value = null
  deleteError.value = null
  composerError.value = null
  await loadMessages(id)
}

async function loadSessions(opts: { selectFirst?: boolean } = {}) {
  sessionsLoading.value = true
  sessionsError.value = null
  try {
    const list = await listSessions()
    let merged = list
    const active = activeSessionId.value
    if (active !== null && !list.some((s) => s.id === active)) {
      const local = sessions.value.find((s) => s.id === active)
      if (local !== undefined) merged = [local, ...list]
    }
    sessions.value = merged
    if (opts.selectFirst === true && activeSessionId.value === null && merged.length > 0) {
      await selectSession(merged[0].id)
    }
  } catch (e) {
    sessionsError.value = reason(e)
  } finally {
    sessionsLoading.value = false
  }
}

function retrySessions() {
  void loadSessions({ selectFirst: activeSessionId.value === null })
}

function newChat() {
  if (sending.value) return
  messagesEpoch += 1
  activeSessionId.value = null
  messages.value = []
  messagesTotal.value = 0
  messagesLoading.value = false
  messagesError.value = null
  confirmingDeleteId.value = null
  deleteError.value = null
  expandedRefs.value = {}
  composerError.value = null
  followBottom = true
  void nextTick(() => composerEl.value?.focus())
}

function toggleSidebar() {
  sidebarOpen.value = !sidebarOpen.value
}

// ── 删除（行内二次确认） ───────────────────────────────────────────
function askDelete(s: AgentSession) {
  if (sending.value || deletingId.value !== null) return
  confirmingDeleteId.value = s.id
  deleteError.value = null
}

function cancelDelete() {
  if (deletingId.value !== null) return
  confirmingDeleteId.value = null
}

async function confirmDelete(session: AgentSession) {
  if (sending.value || deletingId.value !== null) return
  const wasActive = activeSessionId.value === session.id
  const index = sessions.value.findIndex((s) => s.id === session.id)
  deletingId.value = session.id
  deleteError.value = null
  try {
    await deleteSession(session.id)
    confirmingDeleteId.value = null
    let list: AgentSession[]
    try {
      list = (await listSessions()).filter((s) => s.id !== session.id)
    } catch {
      list = sessions.value.filter((s) => s.id !== session.id)
    }
    sessions.value = list
    sessionsError.value = null
    if (wasActive) {
      // 删的是当前会话：先清空当前视图，再选原位置上的下一条（没有就空态）。
      messagesEpoch += 1
      activeSessionId.value = null
      messages.value = []
      messagesTotal.value = 0
      messagesLoading.value = false
      messagesError.value = null
      expandedRefs.value = {}
      if (list.length > 0) {
        const next = list[Math.min(Math.max(index, 0), list.length - 1)]
        await selectSession(next.id)
      }
    }
  } catch (e) {
    // 失败时保留确认态，用户可直接重试或取消；后端 {error} 原样显示。
    deleteError.value = reason(e)
  } finally {
    deletingId.value = null
  }
}

// ── 会话/消息与 WS 的衔接 ──────────────────────────────────────────
function adoptSession(sessionId: number, text: string, hasImage = false, hasFiles = false) {
  let s = sessions.value.find((x) => x.id === sessionId)
  if (s === undefined) {
    const now = new Date().toISOString()
    s = {
      id: sessionId,
      title: titleFromMessage(text, hasImage, hasFiles),
      createdAt: now,
      updatedAt: now,
      messageCount: 1,
    }
    sessions.value = [s, ...sessions.value]
  } else {
    s.updatedAt = new Date().toISOString()
  }
  activeSessionId.value = sessionId
}

function bumpSession(sessionId: number, newSession: boolean) {
  const s = sessions.value.find((x) => x.id === sessionId)
  if (s === undefined) return
  s.updatedAt = new Date().toISOString()
  s.messageCount = newSession ? Math.max(s.messageCount, 2) : s.messageCount + 2
}

/** 采用后端刚创建的会话：放到侧栏最前并选中（标题/时间以服务端返回为准）。 */
function adoptCreatedSession(session: AgentSession) {
  sessions.value = [session, ...sessions.value.filter((x) => x.id !== session.id)]
  activeSessionId.value = session.id
}

interface ActiveRun {
  socket: AgentSocket | null
  userKey: string
  assistantKey: string
  text: string
  imageDataUrl?: string
  /** P8：本轮要带上的文件（dataUrl）与联网开关。 */
  attachments?: AgentAttachmentInput[]
  webSearch: boolean
  /** 发送时所在会话；null = 新会话（chat 帧省略 sessionId）。 */
  sessionId: number | null
  newSession: boolean
  generationId: string | null
  frameSent: boolean
  fallbackStarted: boolean
  stopping: boolean
}

let activeRun: ActiveRun | null = null
let socket: AgentSocket | null = null
let disposed = false

function ensureSocket(): AgentSocket | null {
  if (socket !== null && socket.state !== 'closed') return socket
  const token = getToken()
  if (token === null || token === '') {
    socket = null
    return null
  }
  let instance: AgentSocket
  instance = new AgentSocket(token, {
    onEvent: (event) => handleSocketEvent(instance, event),
    onError: () => handleSocketDown(instance),
    onClose: () => {
      if (socket === instance) socket = null
      handleSocketDown(instance)
    },
  })
  socket = instance
  instance.connect()
  return instance
}

/**
 * 连接出问题时的统一处理：
 * - chat 帧还没发出去 → 本轮没在服务端生成，安全降级到非流式接口；
 * - chat 帧已发出 → 属于生成中断线，保留已生成内容、标未完成并提示，绝不重复回退。
 * 同一个 run 只处理一次（onError 与 onClose 可能先后到达）。
 */
function handleSocketDown(instance: AgentSocket) {
  const run = activeRun
  if (run === null || run.socket !== instance) return
  if (run.fallbackStarted) return
  if (run.frameSent) finishWithDisconnect(run)
  else void fallbackToRest(run)
}

function handleSocketEvent(instance: AgentSocket, event: AgentServerEvent) {
  if (event.type === 'pong') return
  const run = activeRun
  if (run === null || run.socket !== instance) return
  if (run.fallbackStarted) return
  switch (event.type) {
    case 'start': {
      run.generationId = event.generationId
      run.sessionId = event.sessionId
      adoptSession(event.sessionId, run.text, run.imageDataUrl !== undefined)
      if (run.stopping) sendStopFrame(run)
      void scrollToBottom(true)
      break
    }
    case 'tool': {
      const assistant = findMessage(run.assistantKey)
      if (assistant === undefined) return
      assistant.tools.push({ id: nextKey('tool'), name: event.name, status: 'running' })
      void scrollToBottom()
      break
    }
    case 'tool_result': {
      const assistant = findMessage(run.assistantKey)
      if (assistant === undefined) return
      let tool = [...assistant.tools]
        .reverse()
        .find((t) => t.name === event.name && t.status === 'running')
      if (tool === undefined) {
        tool = { id: nextKey('tool'), name: event.name, status: 'running' }
        assistant.tools.push(tool)
      }
      if (event.error !== undefined && event.error !== '') {
        tool.status = 'error'
        tool.error = event.error
      } else {
        tool.status = 'done'
        if (event.hits !== undefined) tool.hits = event.hits
      }
      void scrollToBottom()
      break
    }
    case 'delta': {
      const assistant = findMessage(run.assistantKey)
      if (assistant === undefined) return
      assistant.content += event.content
      void scrollToBottom()
      break
    }
    case 'done': {
      if (
        run.generationId !== null &&
        event.generationId !== '' &&
        event.generationId !== run.generationId
      ) {
        return
      }
      finishWithDone(run, event)
      break
    }
    case 'error': {
      if (
        event.generationId !== undefined &&
        run.generationId !== null &&
        event.generationId !== run.generationId
      ) {
        return
      }
      finishWithError(run, event.message)
      break
    }
  }
}

function sendStopFrame(run: ActiveRun) {
  if (run.socket === null || run.generationId === null) return
  run.socket.sendStop(run.generationId)
}

function stopGeneration() {
  const run = activeRun
  if (!sending.value || run === null || run.fallbackStarted || run.stopping) return
  run.stopping = true
  stopping.value = true
  // generationId 还没到（start 未回）：先记下，等 start 到达时补发 stop。
  if (run.generationId !== null) sendStopFrame(run)
}

function endRun(run: ActiveRun) {
  if (activeRun === run) activeRun = null
  sending.value = false
  fallbackMode.value = false
  stopping.value = false
  elapsed.value = 0
  stopTicker()
}

/** 一轮结束时，别让没有后续结果的工具 chip 永远停在「执行中…」。 */
function settleRunningTools(assistant: UiMessage | undefined, outcome: 'done' | 'error') {
  if (assistant === undefined) return
  for (const tool of assistant.tools) {
    if (tool.status !== 'running') continue
    if (outcome === 'done') {
      tool.status = 'done'
    } else {
      tool.status = 'error'
      tool.error = '未返回结果'
    }
  }
}

function finishWithDone(run: ActiveRun, event: AgentDoneEvent) {
  const assistant = findMessage(run.assistantKey)
  if (assistant !== undefined) {
    assistant.pending = false
    assistant.incomplete = false
    assistant.elapsedMs = event.elapsedMs
    assistant.stopped = event.stopped
    if (event.messageId > 0) assistant.id = event.messageId
    assistant.references = event.references
    settleRunningTools(assistant, 'done')
    // 后端没推 tool 事件、只在 done.tools 里汇总时，也要让用户看见调了什么。
    if (assistant.tools.length === 0 && event.tools.length > 0) {
      assistant.tools = event.tools.map((name) => ({
        id: nextKey('tool'),
        name,
        status: 'called' as const,
      }))
    }
  }
  run.sessionId = event.sessionId
  adoptSession(event.sessionId, run.text, run.imageDataUrl !== undefined)
  bumpSession(event.sessionId, run.newSession)
  endRun(run)
  void scrollToBottom(true)
  void refreshSessionsSilently()
}

function finishWithError(run: ActiveRun, message: string) {
  const assistant = findMessage(run.assistantKey)
  if (assistant !== undefined) {
    assistant.pending = false
    settleRunningTools(assistant, 'error')
    // 一个字都没生成出来就别留空气泡；有半截内容则保留，错误另起一条。
    if (assistant.content === '' && assistant.tools.length === 0) {
      removeMessage(run.assistantKey)
    }
  }
  pushMessage({
    key: nextKey('err'),
    role: 'error',
    content: message,
    tools: [],
    references: [],
    createdAt: new Date().toISOString(),
  })
  const sessionId = run.sessionId
  endRun(run)
  void scrollToBottom(true)
  if (sessionId !== null) void refreshSessionsSilently()
}

function finishWithDisconnect(run: ActiveRun) {
  const assistant = findMessage(run.assistantKey)
  if (assistant !== undefined) {
    assistant.pending = false
    settleRunningTools(assistant, 'error')
    if (assistant.content === '' && assistant.tools.length === 0) {
      removeMessage(run.assistantKey)
    } else {
      assistant.incomplete = true
    }
  }
  pushMessage({
    key: nextKey('notice'),
    role: 'notice',
    content: '连接断开，回答可能不完整，已保存部分',
    tools: [],
    references: [],
    createdAt: new Date().toISOString(),
  })
  const sessionId = run.sessionId
  endRun(run)
  void scrollToBottom(true)
  if (sessionId !== null) void refreshSessionsSilently()
}

/**
 * 回退到非流式对话。
 *
 * 后端 `/api/agent/chat` 省略 sessionId 时走「最近会话」（兼容旧客户端），
 * 所以在**新对话**（activeSessionId 为空）降级时，先 `POST /api/agent/sessions`
 * 建一个新会话，再带着它的 id 去 chat——否则这一轮会落进上一个旧会话。
 * 建会话失败不拖垮整轮：退回不带 sessionId 的 chat（后端走最近会话），并在流里
 * 明确提示；拿到回答后照常把会话选中、把本轮计入会话条数并刷新列表。
 * 已有 activeSessionId 时行为不变：直接带它 chat。
 */
async function fallbackToRest(run: ActiveRun) {
  if (run.fallbackStarted) return
  run.fallbackStarted = true
  fallbackMode.value = true
  const began = Date.now()
  try {
    const hasImage = run.imageDataUrl !== undefined
    let targetSessionId = run.sessionId
    if (targetSessionId === null) {
      try {
        const hasFiles = (run.attachments?.length ?? 0) > 0
        const created = await createSession(titleFromMessage(run.text, hasImage, hasFiles))
        if (disposed) return
        targetSessionId = created.id
        run.sessionId = created.id
        adoptCreatedSession(created)
      } catch (e) {
        if (disposed) return
        // 多一步失败不能整条失败：退回旧语义（不带 sessionId → 后端走最近会话），并说明原因
        insertNoticeBefore(
          run.assistantKey,
          `新建独立会话失败（${reason(e)}），这条消息已改用最近会话。`,
        )
      }
    }

    const result = await chat(run.text, run.imageDataUrl, targetSessionId ?? undefined, {
      attachments: run.attachments,
      webSearch: run.webSearch,
    })
    if (disposed) return
    const assistant = findMessage(run.assistantKey)
    if (assistant !== undefined) {
      assistant.content = typeof result.reply === 'string' ? result.reply : ''
      assistant.tools = Array.isArray(result.tools)
        ? result.tools
            .filter((n): n is string => typeof n === 'string' && n !== '')
            .map((name) => ({ id: nextKey('tool'), name, status: 'called' as const }))
        : []
      assistant.elapsedMs = Date.now() - began
      assistant.pending = false
      assistant.incomplete = false
      assistant.stopped = false
    }
    const sid = typeof result.sessionId === 'number' ? result.sessionId : null
    if (sid !== null) {
      // 在 adopt 之前记下它是否已在列表里：
      // - 已在（本轮建好的会话 / 原来的当前会话）：在已有条数上 +2；
      // - 不在（建会话失败后落到别的会话，或后端新建）：adopt 会插入 count=1，本轮共 2 条。
      const existedBefore = sessions.value.some((s) => s.id === sid)
      run.sessionId = sid
      adoptSession(sid, run.text, hasImage, (run.attachments?.length ?? 0) > 0)
      const s = sessions.value.find((x) => x.id === sid)
      if (s !== undefined) {
        s.updatedAt = new Date().toISOString()
        s.messageCount = existedBefore ? s.messageCount + 2 : 2
      }
    }
    endRun(run)
    await scrollToBottom(true)
    void refreshSessionsSilently()
  } catch (e) {
    if (disposed) return
    const assistant = findMessage(run.assistantKey)
    if (assistant !== undefined && assistant.content === '' && assistant.tools.length === 0) {
      removeMessage(run.assistantKey)
    }
    pushMessage({
      key: nextKey('err'),
      role: 'error',
      content: reason(e),
      tools: [],
      references: [],
      createdAt: new Date().toISOString(),
    })
    const sessionId = run.sessionId
    endRun(run)
    void scrollToBottom(true)
    if (sessionId !== null) void refreshSessionsSilently()
  }
}

function sendChatFrame(sock: AgentSocket, run: ActiveRun): boolean {
  let ok = false
  try {
    ok = sock.sendChat({
      message: run.text,
      sessionId: run.sessionId ?? undefined,
      imageDataUrl: run.imageDataUrl,
      attachments: run.attachments,
      webSearch: run.webSearch,
    })
  } catch {
    ok = false
  }
  if (ok) run.frameSent = true
  return ok
}

// ── 发送 ───────────────────────────────────────────────────────────
async function send() {
  if (sending.value || !configured.value) return
  const text = draft.value.trim()
  const pending = attachments.value.slice()
  if (text === '' && pending.length === 0) return
  const attachmentInputs: AgentAttachmentInput[] = pending.map((p) => ({
    name: p.name,
    mime: p.mime,
    dataUrl: p.dataUrl,
  }))
  const hasFiles = pending.length > 0

  const now = new Date().toISOString()
  const userKey = nextKey('user')
  const assistantKey = nextKey('assistant')
  messages.value.push({
    key: userKey,
    role: 'user',
    content: text === '' ? '（文件：' + pending.map((p) => p.name).join('、') + '）' : text,
    attachments: hasFiles ? pending.map((p) => ({ name: p.name, kind: 'file' as const })) : undefined,
    tools: [],
    references: [],
    createdAt: now,
  })
  draft.value = ''
  attachments.value = []
  composerError.value = null
  messages.value.push({
    key: assistantKey,
    role: 'assistant',
    content: '',
    tools: [],
    references: [],
    pending: true,
    createdAt: now,
  })
  followBottom = true
  sending.value = true
  fallbackMode.value = false
  stopping.value = false
  startTicker()

  const run: ActiveRun = {
    socket: null,
    userKey,
    assistantKey,
    text,
    attachments: hasFiles ? attachmentInputs : undefined,
    webSearch: webSearch.value,
    sessionId: activeSessionId.value,
    newSession: activeSessionId.value === null,
    generationId: null,
    frameSent: false,
    fallbackStarted: false,
    stopping: false,
  }
  activeRun = run
  await scrollToBottom(true)

  const sock = ensureSocket()
  if (sock === null) {
    await fallbackToRest(run)
    return
  }
  run.socket = sock

  if (sock.state === 'open') {
    if (!sendChatFrame(sock, run)) await fallbackToRest(run)
    return
  }

  const opened = await sock.waitForOpen(WS_OPEN_TIMEOUT_MS)
  // 等 open 期间可能已经因连接错误触发了降级，或页面已卸载。
  if (disposed || activeRun !== run || run.fallbackStarted) return
  if (!opened || !sock.isOpen()) {
    await fallbackToRest(run)
    return
  }
  if (!sendChatFrame(sock, run)) await fallbackToRest(run)
}


// ── 输入 / 图片 / 键盘 ─────────────────────────────────────────────
function onKeydown(e: KeyboardEvent) {
  if (e.key !== 'Enter' || e.shiftKey || e.isComposing) return
  e.preventDefault()
  if (sending.value || !configured.value) return
  void send()
}

async function pickFile(e: Event) {
  const input = e.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = '' // 清掉，允许连续选同一个文件
  if (file === undefined) return
  composerError.value = null
  if (attachments.value.length >= MAX_FILES) {
    composerError.value = `一次最多带 ${MAX_FILES} 个文件`
    return
  }
  try {
    const picked = await fileToAttachment(file)
    attachments.value = [...attachments.value, picked]
  } catch (err) {
    composerError.value = reason(err)
  }
}

function removeAttachment(key: string) {
  attachments.value = attachments.value.filter((a) => a.key !== key)
}

function useSuggestion(text: string) {
  if (!configured.value || sending.value) return
  draft.value = text
  void nextTick(() => composerEl.value?.focus())
}

function refKey(messageKey: string, index: number): string {
  return `${messageKey}:${index}`
}

function refExpanded(messageKey: string, index: number): boolean {
  return expandedRefs.value[refKey(messageKey, index)] === true
}

function toggleRef(messageKey: string, index: number) {
  const key = refKey(messageKey, index)
  expandedRefs.value = { ...expandedRefs.value, [key]: !expandedRefs.value[key] }
}

// ── 生命周期 ───────────────────────────────────────────────────────
async function init() {
  ensureSocket()
  await Promise.all([loadConfig(), loadSessions({ selectFirst: true })])
}

onMounted(() => {
  void init()
})

onUnmounted(() => {
  disposed = true
  stopTicker()
  if (socket !== null) {
    socket.close()
    socket = null
  }
  activeRun = null
  messagesEpoch += 1
})
</script>

<template>
  <section class="page agent-page">
    <header class="page-head">
      <div class="page-head-text">
        <p class="eyebrow">助手</p>
        <h2>智能体对话</h2>
        <p class="page-lead">
          会记住上下文的私人教练：可以记训练、记饮食、查知识库，也能联网搜索、读你上传的文件。
          对话与消息按账号保存在服务端，换设备也能接着聊。
        </p>
      </div>
    </header>

    <div class="layout" :class="{ 'sidebar-hidden': !sidebarOpen }">
      <!-- 左：会话列表 -->
      <aside class="session-sidebar" aria-label="会话列表">
        <div class="sidebar-head">
          <p class="eyebrow">会话</p>
          <span v-if="sessions.length > 0" class="session-total mono">{{ sessions.length }}</span>
        </div>

        <button
          type="button"
          class="new-chat-btn"
          :disabled="sending"
          aria-label="新对话"
          title="新对话（不预建空会话，发出第一条消息才创建）"
          @click="newChat"
        >
          新对话
        </button>

        <p v-if="sessionsError !== null" class="session-error err" role="alert">
          {{ sessionsError }}
          <button
            type="button"
            class="retry-link sessions-retry"
            :disabled="sessionsLoading"
            @click="retrySessions"
          >
            {{ sessionsLoading ? '重试中…' : '重试' }}
          </button>
        </p>
        <p v-if="deleteError !== null" class="session-error err" role="alert">
          {{ deleteError }}
        </p>
        <p v-if="sessionsLoading && sessions.length === 0" class="sidebar-note">正在加载会话…</p>
        <p v-else-if="sessions.length === 0 && sessionsError === null" class="sidebar-note">
          还没有会话。在右侧发出第一条消息，就会在这里出现。
        </p>

        <ul v-else class="session-list">
          <li
            v-for="s in sessions"
            :key="s.id"
            class="session-row"
            :class="{ active: s.id === activeSessionId, confirming: confirmingDeleteId === s.id }"
          >
            <button
              type="button"
              class="session-item"
              :class="{ active: s.id === activeSessionId }"
              :disabled="sending"
              :aria-current="s.id === activeSessionId ? 'true' : undefined"
              :title="s.title"
              @click="selectSession(s.id)"
            >
              <span class="session-title">{{ s.title || '新对话' }}</span>
              <span class="session-sub">
                <span class="session-time">{{ formatSessionTime(s.updatedAt || s.createdAt) }}</span>
                <span v-if="s.messageCount > 0" class="session-count">{{ s.messageCount }} 条</span>
              </span>
            </button>

            <template v-if="confirmingDeleteId === s.id">
              <div class="session-confirm">
                <span class="confirm-q">确认删除？</span>
                <button
                  type="button"
                  class="session-confirm-delete"
                  :disabled="deletingId === s.id || sending"
                  @click="confirmDelete(s)"
                >
                  {{ deletingId === s.id ? '删除中…' : '删除' }}
                </button>
                <button
                  type="button"
                  class="session-cancel-delete"
                  :disabled="deletingId === s.id"
                  @click="cancelDelete"
                >
                  取消
                </button>
              </div>
            </template>
            <button
              v-else
              type="button"
              class="session-delete"
              :disabled="sending || deletingId !== null"
              :aria-label="'删除会话：' + s.title"
              title="删除会话"
              @click.stop="askDelete(s)"
            >
              删除
            </button>
          </li>
        </ul>
      </aside>

      <!-- 右：当前对话 -->
      <section class="chat-panel glass" aria-label="智能体对话">
        <header class="chat-head">
          <div class="chat-head-left">
            <button
              type="button"
              class="sidebar-toggle"
              :aria-label="sidebarOpen ? '收起会话列表' : '展开会话列表'"
              :aria-expanded="sidebarOpen"
              :title="sidebarOpen ? '收起会话列表' : '展开会话列表'"
              @click="toggleSidebar"
            >
              会话
            </button>
            <div class="chat-title-wrap">
              <p class="eyebrow">{{ activeSession === null ? '新对话' : '当前会话' }}</p>
              <h3 class="chat-title">{{ activeSession?.title ?? '新对话' }}</h3>
            </div>
          </div>
          <div v-if="sending" class="stream-status" role="status">
            <i class="status-dot" aria-hidden="true" />
            {{ fallbackMode ? '正在请求…' : stopping ? '正在停止…' : '正在生成…' }}
          </div>
        </header>

        <div v-if="showConfigWarning" class="config-warning" role="status">
          <template v-if="configError !== null">
            <span>模型配置读取失败：{{ configError }}</span>
            <button
              type="button"
              class="retry-link config-retry"
              :disabled="configLoading"
              @click="retryConfig"
            >
              {{ configLoading ? '重试中…' : '重试' }}
            </button>
          </template>
          <template v-else>
            <span>还没有配置模型，对话暂时用不了。</span>
            <template v-if="isAdmin">
              <button type="button" class="go-settings" @click="router.push('/settings')">
                去设置
              </button>
            </template>
            <span v-else>请联系管理员在设置中配置模型。</span>
          </template>
        </div>


        <div
          ref="scroller"
          class="chat-scroller"
          role="log"
          aria-label="对话消息"
          @scroll.passive="onScrollerScroll"
        >
          <p v-if="messagesLoading" class="chat-loading">正在加载对话…</p>

          <div v-else-if="messagesError !== null" class="chat-error">
            <p class="err">{{ messagesError }}</p>
            <button type="button" class="retry-btn messages-retry" @click="reloadMessages">
              重新加载
            </button>
          </div>

          <template v-else>
            <p
              v-if="messages.length > 0 && messagesTotal > messages.length"
              class="history-note"
            >
              仅显示最近 {{ messages.length }} 条消息（共 {{ messagesTotal }} 条）。
            </p>

            <div v-if="messages.length === 0" class="empty-state" :class="emptyMode">
              <template v-if="emptyMode === 'loading'">
                <p class="eyebrow">助手</p>
                <p class="empty-title">正在读取模型配置…</p>
              </template>

              <template v-else-if="emptyMode === 'config-error'">
                <p class="eyebrow">配置读取失败</p>
                <p class="empty-title">没能读到模型配置</p>
                <p class="empty-hint">{{ configError }}</p>
                <button
                  type="button"
                  class="retry-btn config-retry"
                  :disabled="configLoading"
                  @click="retryConfig"
                >
                  {{ configLoading ? '重试中…' : '重试' }}
                </button>
              </template>

              <template v-else-if="emptyMode === 'unconfigured'">
                <p class="eyebrow">开始新对话</p>
                <p class="empty-title">还没有配置模型</p>
                <template v-if="isAdmin">
                  <p class="empty-hint">
                    去「设置」里填好接口地址、模型名与 API Key，就能开始对话了。
                    Key 只保存在服务器上，不会回显到界面。
                  </p>
                  <button
                    type="button"
                    class="primary go-settings"
                    aria-label="去设置配置模型"
                    @click="router.push('/settings')"
                  >
                    去设置
                  </button>
                </template>
                <template v-else>
                  <p class="empty-hint">
                    请联系管理员在设置中配置模型。配置好之后，就可以在这里和智能体对话了。
                  </p>
                </template>
              </template>

              <template v-else-if="emptyMode === 'session-empty'">
                <p class="eyebrow">空会话</p>
                <p class="empty-title">这个会话还没有消息</p>
                <p class="empty-hint">在下面输入你的问题，开始第一轮对话。</p>
              </template>

              <template v-else>
                <p class="eyebrow">开始新对话</p>
                <p class="empty-title">今天想聊点什么？</p>
                <p class="empty-hint">
                  试着说：「今天卧推 60 公斤做了 3 组，每组 8 个」，或者「这周练得怎么样」。
                  也可以问知识库里的内容，比如「深蹲膝盖疼怎么办」。
                </p>
                <div class="suggestions">
                  <button
                    type="button"
                    class="suggestion"
                    @click="useSuggestion('今天卧推 60 公斤做了 3 组，每组 8 个')"
                  >
                    记一组训练
                  </button>
                  <button
                    type="button"
                    class="suggestion"
                    @click="useSuggestion('这周练得怎么样？')"
                  >
                    看看这周练得怎么样
                  </button>
                  <button
                    type="button"
                    class="suggestion"
                    @click="useSuggestion('深蹲膝盖疼怎么办？')"
                  >
                    查查知识库
                  </button>
                </div>
              </template>
            </div>

            <template v-for="m in messages" :key="m.key">
              <div v-if="m.role === 'user'" class="msg user">
                <ul v-if="m.attachments && m.attachments.length > 0" class="msg-files" aria-label="发送的文件">
                  <li v-for="a in m.attachments" :key="a.name" class="msg-file">{{ a.name }}</li>
                </ul>
                <p v-if="m.content !== ''" class="text">{{ m.content }}</p>
              </div>

              <div
                v-else-if="m.role === 'assistant'"
                class="msg assistant"
                :class="{ pending: m.pending, incomplete: m.incomplete }"
              >
                <ul v-if="m.tools.length > 0" class="tool-events" aria-label="工具调用">
                  <li
                    v-for="t in m.tools"
                    :key="t.id"
                    class="tool-chip"
                    :class="`tool-${t.status}`"
                    :title="toolStatusText(t)"
                  >
                    <i class="tool-dot" aria-hidden="true" />{{ toolStatusText(t) }}
                  </li>
                </ul>

                <!-- 只有助手正文走 Markdown 渲染；用户消息保持纯文本（white-space: pre-wrap） -->
                <div
                  v-if="m.content !== ''"
                  class="text md"
                  v-html="renderMarkdown(m.content)"
                ></div>

                <p v-if="m.pending" class="msg-pending">
                  <i class="pending-dot" aria-hidden="true" />
                  {{ m.content === '' ? '正在思考…' : '正在回答…' }}
                  <span v-if="elapsed > 0" class="elapsed-live mono">{{ elapsed.toFixed(1) }} 秒</span>
                </p>

                <section v-if="m.references.length > 0" class="refs" aria-label="参考来源">
                  <p class="refs-title">参考来源</p>
                  <ul class="ref-list">
                    <li
                      v-for="(r, ri) in m.references"
                      :key="`${m.key}-ref-${ri}`"
                      class="ref-item"
                    >
                      <div class="ref-head">
                        <span class="ref-file">{{ r.fileName }}</span>
                        <span class="ref-score mono">分数 {{ formatReferenceScore(r.score) }}</span>
                      </div>
                      <p class="ref-snippet">
                        {{ refExpanded(m.key, ri) ? r.content : summarizeText(r.content) }}
                      </p>
                      <button
                        v-if="isReferenceLong(r.content)"
                        type="button"
                        class="ref-toggle"
                        :aria-expanded="refExpanded(m.key, ri)"
                        @click="toggleRef(m.key, ri)"
                      >
                        {{ refExpanded(m.key, ri) ? '收起全文' : '展开全文' }}
                      </button>
                    </li>
                  </ul>
                </section>

                <p v-if="m.elapsedMs != null || m.stopped || m.incomplete" class="msg-meta">
                  <span v-if="m.elapsedMs != null" class="msg-elapsed">
                    用时 {{ formatElapsed(m.elapsedMs) }}
                  </span>
                  <span v-if="m.stopped" class="msg-stopped">已停止</span>
                  <span v-if="m.incomplete" class="msg-incomplete">未完成</span>
                </p>
              </div>

              <div v-else-if="m.role === 'error'" class="msg error" role="alert">
                <p class="text">{{ m.content }}</p>
              </div>

              <div v-else class="msg notice" role="status">
                <p class="text">{{ m.content }}</p>
              </div>
            </template>
          </template>
        </div>

        <footer class="composer">
          <!-- P8：选了文件之后显示文件名 chip（图片带缩略图） -->
          <div v-if="attachments.length > 0" class="file-chips" aria-label="待发送的文件">
            <span v-for="a in attachments" :key="a.key" class="file-chip">
              <img v-if="a.mime.startsWith('image/')" :src="a.dataUrl" class="file-chip-thumb" alt="" />
              <span class="file-chip-name">{{ a.name }}</span>
              <button
                type="button"
                class="file-chip-remove"
                :aria-label="`移除 ${a.name}`"
                :title="`移除 ${a.name}`"
                @click="removeAttachment(a.key)"
              >
                ×
              </button>
            </span>
          </div>

          <div class="composer-box">
            <input
              ref="fileInput"
              class="file-input"
              type="file"
              :accept="FILE_ACCEPT"
              aria-label="选择文件"
              @change="pickFile"
            />
            <button
              type="button"
              class="attach-btn"
              :disabled="!configured"
              aria-label="选择文件或图片"
              title="选择文件或图片（pdf / docx / txt / md / csv / png / jpg）"
              @click="fileInput?.click()"
            >
              文件
            </button>
            <!-- P8：联网搜索开关（默认关）；打开后本轮才把 web_search 工具下发给模型 -->
            <button
              type="button"
              class="web-btn"
              :class="{ on: webSearch }"
              :disabled="!configured"
              role="switch"
              :aria-checked="webSearch"
              aria-label="联网搜索"
              :title="webSearch ? '联网搜索：已开启（本轮会先查再答）' : '联网搜索：已关闭（点击打开，让智能体上网查最新信息）'"
              @click="webSearch = !webSearch"
            >
              联网{{ webSearch ? ' · 已开' : '' }}
            </button>
            <textarea
              ref="composerEl"
              v-model="draft"
              class="composer-input"
              rows="2"
              :disabled="!configured"
              :placeholder="inputPlaceholder"
              aria-label="输入消息"
              @keydown="onKeydown"
            />
            <button
              v-if="sending"
              type="button"
              class="stop-btn"
              :disabled="!canStop"
              :aria-label="stopping ? '正在停止' : canStop ? '停止生成' : '当前无法停止'"
              :title="
                fallbackMode
                  ? '当前为降级模式，无法中断，请等待回答返回'
                  : stopping
                    ? '正在停止…'
                    : '停止生成（已生成内容会保留）'
              "
              @click="stopGeneration"
            >
              {{ stopping ? '正在停止…' : '停止' }}
            </button>
            <button
              v-else
              type="button"
              class="send-btn primary"
              :disabled="!canSend"
              aria-label="发送消息"
              title="发送（Enter）；Shift+Enter 换行"
              @click="send"
            >
              发送
            </button>
          </div>

          <p v-if="composerError !== null" class="composer-error" role="alert">{{ composerError }}</p>
          <p class="composer-hint">
            <template v-if="!configured">
              模型未配置，暂时无法发送消息。
            </template>
            <template v-else>
              Enter 发送 · Shift+Enter 换行 · 图片 / 文件仅本轮有效（一次最多 {{ MAX_FILES }} 个）
            </template>
          </p>
        </footer>
      </section>
    </div>
  </section>
</template>

<style scoped>
.page {
  margin-inline: auto;
  padding: var(--gap-md) var(--gap-xl) var(--gap-lg);
  max-width: 1440px;
  height: 100%;
  min-height: 0;
  display: flex;
  flex-direction: column;
  gap: var(--gap-md);
}

h2 { font-size: 24px; margin: 6px 0 0; }
.eyebrow { margin: 0; }

.page-head {
  flex: none;
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: 8px 18px;
  flex-wrap: wrap;
}
.page-head-text { min-width: 0; }
.page-lead {
  margin: 6px 0 0;
  max-width: 620px;
  color: var(--text-dim);
  font-size: 12px;
  line-height: 1.8;
}

.layout {
  flex: 1 1 auto;
  min-height: 0;
  display: grid;
  grid-template-columns: 260px minmax(0, 1fr);
  gap: var(--gap-md);
}
.layout.sidebar-hidden { grid-template-columns: minmax(0, 1fr); }
.layout.sidebar-hidden .session-sidebar { display: none; }

/* ── 左侧会话栏 ─────────────────────────────────────────── */
.session-sidebar {
  display: flex;
  flex-direction: column;
  min-height: 0;
  min-width: 0;
  padding: 14px 10px 10px;
  background: var(--sidebar);
  border: var(--line-width) solid var(--line);
  border-radius: var(--radius);
}
.sidebar-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 6px 8px;
}
.session-total { font-size: 10px; color: var(--eyebrow); }

.new-chat-btn {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  width: 100%;
  flex: none;
  padding: 9px 10px;
  font-size: 13px;
  font-weight: 600;
  border-color: var(--accent);
  color: var(--accent);
  background: var(--panel);
  border-radius: var(--radius-sm);
}
.new-chat-btn:hover:not(:disabled) { background: var(--accent-soft); }
.new-chat-btn:disabled {
  border-color: var(--line);
  color: var(--text-dim);
  background: transparent;
  cursor: not-allowed;
}

.sidebar-note {
  margin: 12px 6px 0;
  color: var(--text-dim);
  font-size: 11px;
  line-height: 1.75;
}
.session-error {
  margin: 8px 6px 0;
  color: var(--danger);
  font-size: 11px;
  line-height: 1.7;
  word-break: break-word;
}
.retry-link {
  margin-left: 4px;
  padding: 0;
  border: none;
  background: none;
  color: var(--accent);
  font-size: 11px;
  text-decoration: underline dotted;
  cursor: pointer;
}
.retry-link:disabled { color: var(--text-dim); cursor: wait; }

.session-list {
  list-style: none;
  margin: 10px 0 0;
  padding: 0;
  flex: 1 1 auto;
  min-height: 0;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 3px;
}
.session-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 2px;
  border-radius: var(--radius-sm);
}
.session-row:hover { background: var(--bg); }
.session-row.active { background: var(--panel); }
.session-item {
  flex: 1 1 auto;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 3px;
  text-align: left;
  padding: 8px 8px 8px 10px;
  border: 1px solid transparent;
  border-radius: var(--radius-sm);
  background: transparent;
  color: var(--text);
  cursor: pointer;
}
.session-row.active .session-item {
  background: var(--panel);
  border-color: var(--line);
  box-shadow: inset 3px 0 0 var(--accent);
}
.session-item:focus-visible { outline: 2px solid var(--accent); outline-offset: 1px; }
.session-item:disabled { cursor: not-allowed; opacity: 0.68; }
.session-title {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 12.5px;
  font-weight: 600;
}
.session-sub {
  display: flex;
  align-items: center;
  gap: 8px;
  color: var(--eyebrow);
  font-size: 10px;
  font-variant-numeric: tabular-nums;
}
.session-delete {
  flex: none;
  opacity: 0;
  padding: 3px 6px;
  border: 1px solid transparent;
  border-radius: 6px;
  background: transparent;
  color: var(--text-dim);
  font-size: 11px;
  cursor: pointer;
}
.session-row:hover .session-delete,
.session-row:focus-within .session-delete { opacity: 1; }
.session-delete:hover:not(:disabled) { border-color: var(--danger); color: var(--danger); }
.session-delete:disabled { opacity: 0.35; cursor: not-allowed; }

.session-confirm {
  flex: 1 1 100%;
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 5px;
  padding: 0 8px 8px 10px;
}
.confirm-q { color: var(--danger); font-size: 11px; }
.session-confirm-delete {
  padding: 2px 8px;
  border: 1px solid var(--danger);
  border-radius: 6px;
  background: transparent;
  color: var(--danger);
  font-size: 11px;
  cursor: pointer;
}
.session-confirm-delete:disabled { opacity: 0.6; cursor: wait; }
.session-cancel-delete {
  padding: 2px 8px;
  border: 1px solid var(--line);
  border-radius: 6px;
  background: transparent;
  color: var(--text-dim);
  font-size: 11px;
  cursor: pointer;
}
.session-cancel-delete:disabled { opacity: 0.6; cursor: default; }

/* ── 右侧对话面板 ───────────────────────────────────────── */
.chat-panel {
  min-width: 0;
  min-height: 0;
  display: flex;
  flex-direction: column;
  border-radius: var(--radius);
  overflow: hidden;
  background: var(--panel);
}

.chat-head {
  flex: none;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 10px 14px;
  border-bottom: var(--line-width) solid var(--line);
}
.chat-head-left { display: flex; align-items: center; gap: 10px; min-width: 0; }
.chat-title-wrap { min-width: 0; }
.chat-title {
  margin: 2px 0 0;
  font-size: 14px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.sidebar-toggle {
  flex: none;
  height: 30px;
  padding: 0 9px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 11px;
  color: var(--text-dim);
  background: transparent;
  border-color: var(--line);
}
.sidebar-toggle:hover { color: var(--accent); border-color: var(--accent); }
.sidebar-toggle:focus-visible { outline: 2px solid var(--accent); outline-offset: 1px; }

.stream-status {
  flex: none;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  color: var(--accent);
  font-size: 11px;
}
.status-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--accent);
  animation: agent-pulse 1.4s ease-in-out infinite;
}

.config-warning {
  flex: none;
  margin: 10px 14px 0;
  padding: 8px 10px;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px 10px;
  border: var(--line-width) solid var(--warn);
  border-radius: var(--radius-sm);
  background: var(--bg);
  color: var(--warn);
  font-size: 12px;
  line-height: 1.7;
}
.go-settings {
  flex: none;
  padding: 7px 16px;
  border-color: var(--accent);
  color: var(--accent);
  font-weight: 600;
  font-size: 12px;
}
.go-settings:hover { background: var(--accent-soft); }

.ok { color: var(--ok); }
.err { color: var(--danger); }

.chat-scroller {
  flex: 1 1 auto;
  min-height: 0;
  overflow-y: auto;
  overflow-x: hidden;
  padding: 16px 16px 8px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.history-note {
  margin: 0 auto;
  color: var(--eyebrow);
  font-size: 10px;
}
.chat-loading {
  margin: 18px auto;
  color: var(--text-dim);
  font-size: 12px;
}
.chat-error {
  margin: 18px auto;
  max-width: 460px;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
  text-align: center;
  font-size: 12px;
  line-height: 1.7;
}
.chat-error .err { margin: 0; word-break: break-word; }
.retry-btn {
  padding: 5px 14px;
  border-color: var(--accent);
  color: var(--accent);
  font-size: 12px;
}
.retry-btn:hover { background: var(--accent-soft); }
.retry-btn:disabled { border-color: var(--line); color: var(--text-dim); cursor: wait; }

/* 空状态 */
.empty-state {
  margin: auto;
  width: 100%;
  max-width: 560px;
  padding: 20px 8px 28px;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
  text-align: center;
}
.empty-title {
  margin: 2px 0 0;
  font-size: 20px;
  font-weight: 600;
  letter-spacing: var(--title-tracking);
}
.empty-hint {
  margin: 0;
  max-width: 470px;
  color: var(--text-dim);
  font-size: 12px;
  line-height: 1.85;
}
.empty-state .go-settings { margin-top: 6px; padding: 8px 20px; }
.suggestions {
  display: flex;
  flex-wrap: wrap;
  justify-content: center;
  gap: 8px;
  margin-top: 8px;
}
.suggestion {
  padding: 6px 12px;
  border-radius: 999px;
  background: var(--panel);
  color: var(--text-dim);
  font-size: 12px;
  cursor: pointer;
}
.suggestion:hover { border-color: var(--accent); color: var(--accent); }

/* 消息 */
.msg {
  min-width: 0;
  font-size: 13px;
  line-height: 1.75;
  overflow-wrap: anywhere;
  word-break: break-word;
}
.msg .text {
  margin: 0;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  word-break: break-word;
}

.msg.user {
  align-self: flex-end;
  max-width: min(78%, 620px);
  padding: 9px 13px;
  border-radius: 16px 4px 16px 16px;
  background: var(--pill);
  color: var(--pill-ink);
}
.msg-image {
  display: block;
  max-width: 220px;
  max-height: 220px;
  border-radius: 10px;
  margin-bottom: 6px;
}

.msg.assistant {
  align-self: flex-start;
  max-width: min(84%, 760px);
  padding: 11px 14px;
  border: var(--line-width) solid var(--line);
  border-radius: 4px 16px 16px 16px;
  background: var(--panel);
}
.msg.assistant.incomplete { border-style: dashed; }

/* 助手正文 Markdown：只作用于 renderMarkdown 生成的白名单标签 */
.msg .md {
  white-space: normal;
  overflow-wrap: anywhere;
  word-break: break-word;
}
.md > :first-child { margin-top: 0; }
.md > :last-child { margin-bottom: 0; }
.md p { margin: 0 0 8px; }
.md h1,
.md h2,
.md h3 {
  margin: 12px 0 6px;
  font-weight: var(--title-weight);
  letter-spacing: var(--title-tracking);
  line-height: 1.45;
}
.md h1 { font-size: 15px; }
.md h2 { font-size: 14px; }
.md h3 { font-size: 13px; }
.md strong { font-weight: 600; }
.md em { font-style: italic; }
.md ul,
.md ol { margin: 6px 0 8px; padding-left: 20px; }
.md li { margin: 2px 0; }
.md blockquote {
  margin: 8px 0;
  padding: 2px 0 2px 10px;
  border-left: 1px solid var(--accent);
  color: var(--text-dim);
}
.md blockquote p { margin: 0; }
.md code {
  padding: 1px 5px;
  border: 1px solid var(--line-soft);
  border-radius: 5px;
  background: var(--bg);
  font-family: var(--mono);
  font-size: 12px;
  overflow-wrap: anywhere;
}
.md pre {
  margin: 8px 0;
  padding: 9px 11px;
  max-width: 100%;
  overflow-x: auto;
  border: 1px solid var(--line);
  border-radius: var(--radius-sm);
  background: var(--bg);
  line-height: 1.65;
}
.md pre code {
  display: block;
  padding: 0;
  border: none;
  border-radius: 0;
  background: transparent;
  font-size: 12px;
  white-space: pre;
  overflow-wrap: normal;
  word-break: normal;
}
.md a {
  color: var(--accent);
  text-decoration: underline;
  text-underline-offset: 2px;
  overflow-wrap: anywhere;
}
.md a:hover { text-decoration-thickness: 2px; }
.md hr {
  margin: 10px 0;
  border: none;
  border-top: 1px solid var(--line);
}

.msg.error {
  align-self: stretch;
  max-width: 100%;
  padding: 8px 12px;
  border: var(--line-width) solid var(--danger);
  border-radius: var(--radius-sm);
  background: var(--panel);
  color: var(--danger);
  font-size: 12px;
}
.msg.notice {
  align-self: stretch;
  max-width: 100%;
  padding: 8px 12px;
  border: var(--line-width) solid var(--warn);
  border-radius: var(--radius-sm);
  background: var(--panel);
  color: var(--warn);
  font-size: 12px;
}

/* 工具事件 chip */
.tool-events {
  list-style: none;
  margin: 0 0 8px;
  padding: 0;
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.tool-chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  max-width: 100%;
  padding: 2px 8px;
  border: var(--line-width) solid var(--line);
  border-radius: 999px;
  background: var(--bg);
  color: var(--text-dim);
  font-size: 11px;
  line-height: 1.6;
  overflow-wrap: anywhere;
}
.tool-dot {
  flex: none;
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: currentColor;
}
.tool-running {
  color: var(--accent);
  border-color: var(--accent);
  background: var(--accent-soft);
}
.tool-running .tool-dot { animation: agent-pulse 1.2s ease-in-out infinite; }
.tool-done { color: var(--ok); border-color: var(--ok); }
.tool-error { color: var(--danger); border-color: var(--danger); }

/* 流式中的状态 */
.msg-pending {
  margin: 4px 0 0;
  display: flex;
  align-items: center;
  gap: 6px;
  color: var(--text-dim);
  font-size: 12px;
}
.pending-dot {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: var(--accent);
  animation: agent-pulse 1.2s ease-in-out infinite;
}
.elapsed-live { font-size: 11px; color: var(--eyebrow); }

/* 参考来源 */
.refs {
  margin-top: 10px;
  padding-top: 8px;
  border-top: 1px dashed var(--line);
}
.refs-title {
  margin: 0 0 6px;
  color: var(--eyebrow);
  font-size: 10px;
  font-weight: 600;
  letter-spacing: var(--eyebrow-tracking);
  text-transform: uppercase;
}
.ref-list { list-style: none; margin: 0; padding: 0; display: flex; flex-direction: column; gap: 8px; }
.ref-item {
  padding: 7px 9px;
  border: var(--line-width) solid var(--line);
  border-radius: var(--radius-sm);
  background: var(--bg);
}
.ref-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}
.ref-file { font-size: 12px; font-weight: 600; word-break: break-all; }
.ref-score { flex: none; color: var(--eyebrow); font-size: 10px; }
.ref-snippet {
  margin: 4px 0 0;
  color: var(--text-dim);
  font-size: 11px;
  line-height: 1.75;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
.ref-toggle {
  margin-top: 3px;
  padding: 0;
  border: none;
  background: none;
  color: var(--accent);
  font-size: 11px;
  text-decoration: underline dotted;
  cursor: pointer;
}
.ref-toggle:hover { background: none; }

.msg-meta {
  margin: 6px 0 0;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 10px;
  color: var(--text-dim);
  font-size: 11px;
}
.msg-stopped { color: var(--warn); }
.msg-incomplete { color: var(--danger); }

/* 输入区 */
.composer {
  flex: none;
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 10px 14px 9px;
  border-top: var(--line-width) solid var(--line);
}
.composer-box {
  display: flex;
  align-items: flex-end;
  gap: 6px;
  padding: 5px 6px 5px 7px;
  background: var(--bg);
  border: var(--line-width) solid var(--line);
  border-radius: 14px;
}
.composer-box:focus-within { border-color: var(--accent); }
.composer-input {
  flex: 1 1 auto;
  min-width: 0;
  min-height: 34px;
  max-height: 140px;
  padding: 6px 4px;
  border: none;
  outline: none;
  background: transparent;
  color: var(--text);
  font: inherit;
  font-size: 13px;
  line-height: 1.6;
  resize: vertical;
}
.composer-input::placeholder { color: var(--eyebrow); }
.composer-input:disabled { cursor: not-allowed; opacity: 0.65; }
.web-btn {
  flex: none;
  display: inline-flex;
  align-items: center;
  padding: 6px 9px;
  border: 1px solid var(--line);
  border-radius: 9px;
  background: transparent;
  color: var(--text-dim);
  font-size: 12px;
  cursor: pointer;
  white-space: nowrap;
}
.web-btn:hover:not(:disabled) { border-color: var(--accent); color: var(--accent); }
.web-btn.on {
  border-color: var(--accent);
  color: var(--accent);
  background: var(--accent-soft);
  font-weight: 600;
}
.web-btn:disabled { opacity: 0.5; cursor: not-allowed; }

.file-chips { display: flex; flex-wrap: wrap; gap: 6px; }
.file-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  max-width: 260px;
  padding: 2px 4px 2px 9px;
  border: 1px solid var(--line);
  border-radius: 999px;
  background: var(--panel);
  font-size: 11px;
  color: var(--text);
}
.file-chip-name { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.file-chip-thumb { width: 20px; height: 20px; object-fit: cover; border-radius: 5px; flex: none; }
.file-chip-remove {
  flex: none;
  border: none;
  background: transparent;
  color: var(--text-dim);
  font-size: 13px;
  line-height: 1;
  padding: 1px 5px;
  cursor: pointer;
  border-radius: 999px;
}
.file-chip-remove:hover { color: var(--danger); background: var(--bg); }
.msg-files { list-style: none; margin: 0 0 4px; padding: 0; display: flex; flex-wrap: wrap; gap: 4px; }
.msg-file {
  padding: 1px 8px;
  border-radius: 999px;
  background: rgba(255, 255, 255, 0.16);
  font-size: 11px;
  line-height: 1.7;
}
.attach-btn {
  flex: none;
  display: inline-flex;
  align-items: center;
  padding: 6px 9px;
  border: 1px solid var(--line);
  border-radius: 9px;
  background: transparent;
  color: var(--text-dim);
  font-size: 12px;
  cursor: pointer;
}
.attach-btn:hover:not(:disabled) { border-color: var(--accent); color: var(--accent); }
.attach-btn:disabled { opacity: 0.5; cursor: not-allowed; }
.send-btn {
  flex: none;
  padding: 8px 16px;
  border-color: var(--accent);
  color: var(--accent);
  font-weight: 600;
  font-size: 13px;
  border-radius: 10px;
}
.send-btn:hover:not(:disabled) { background: var(--accent-soft); }
.send-btn:disabled { border-color: var(--line); color: var(--text-dim); background: transparent; cursor: not-allowed; }
.stop-btn {
  flex: none;
  padding: 8px 13px;
  border-color: var(--danger);
  color: var(--danger);
  font-weight: 600;
  font-size: 13px;
  border-radius: 10px;
}
.stop-btn:hover:not(:disabled) { background: var(--bg); }
.stop-btn:disabled { border-color: var(--line); color: var(--text-dim); cursor: not-allowed; }

.preview {
  display: flex;
  align-items: center;
  gap: 8px;
}
.preview img {
  max-height: 64px;
  max-width: 110px;
  border-radius: 8px;
  border: var(--line-width) solid var(--line);
}
.preview-remove {
  padding: 2px 8px;
  border: 1px solid var(--line);
  border-radius: 6px;
  background: transparent;
  color: var(--text-dim);
  font-size: 11px;
  cursor: pointer;
}
.preview-remove:hover { border-color: var(--danger); color: var(--danger); }

.composer-error { margin: 0; color: var(--danger); font-size: 11px; line-height: 1.6; }
.composer-hint { margin: 0; padding: 0 4px; color: var(--eyebrow); font-size: 10px; line-height: 1.6; }
.file-input { display: none; }

.mono { font-family: var(--mono); font-variant-numeric: tabular-nums; }

@keyframes agent-pulse {
  0%, 100% { opacity: 0.35; }
  50% { opacity: 1; }
}

@media (max-width: 900px) {
  .page { padding: var(--gap-sm) var(--gap-sm) var(--gap-sm); gap: var(--gap-sm); }
  .page-lead { display: none; }
  .layout {
    grid-template-columns: minmax(0, 1fr);
    grid-template-rows: auto minmax(0, 1fr);
    gap: var(--gap-sm);
  }
  .layout.sidebar-hidden { grid-template-rows: minmax(0, 1fr); }
  .session-sidebar { max-height: 42vh; }
  .msg.user { max-width: 88%; }
  .msg.assistant { max-width: 94%; }
}

@media (max-width: 600px) {
  h2 { font-size: 20px; }
  .chat-head { padding: 8px 10px; }
  .chat-scroller { padding: 12px 10px 6px; }
  .composer { padding: 8px 10px 7px; }
  .composer-hint { display: none; }
  }

@media (prefers-reduced-motion: reduce) {
  .status-dot,
  .pending-dot,
  .tool-running .tool-dot { animation: none; }
}
</style>
