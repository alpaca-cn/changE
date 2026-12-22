/**
 * 对话页的纯函数工具与界面消息类型。
 *
 * 旧版把整份对话状态放在模块单例里（为了切页不丢）；现在会话与消息都由后端按用户
 * 持久化，页面挂载时从 `GET /api/agent/sessions` + `messages` 恢复，所以这里只留
 * 「一段消息长什么样」和「怎么把它显示成中文」——不持有状态，测试也就不用重置单例。
 */
import type { AgentReference } from '../api/agent'

export type UiRole = 'user' | 'assistant' | 'error' | 'notice'

/**
 * 一条工具事件。
 *
 * - `running`：`tool` 事件到了，模型还在调；
 * - `done`：`tool_result` 成功（检索类带 `hits`）；
 * - `error`：`tool_result` 带 `error`；
 * - `called`：只从历史 `toolCalls` 或 `done.tools` 知道「调用过」，没有过程细节。
 */
export interface UiToolEvent {
  id: string
  name: string
  status: 'running' | 'done' | 'error' | 'called'
  hits?: number
  error?: string
}

/** 对话流里的一条界面消息。`error` / `notice` 是本地插入的系统提示，不进后端历史。 */
export interface UiMessage {
  key: string
  /** 后端消息 id（流式 done 的 messageId 或历史里的 id）。 */
  id?: number
  role: UiRole
  content: string
  /** 用户本轮附带的图片（data URL）。后端历史不保存图片，刷新后会消失。 */
  image?: string
  /** P8：用户本轮附带的文件（只用于本地气泡显示文件名；后端历史只保留文字标注）。 */
  attachments?: { name: string; kind: 'image' | 'file' }[]
  tools: UiToolEvent[]
  references: AgentReference[]
  elapsedMs?: number
  /** 服务端明确回了 stopped=true。 */
  stopped?: boolean
  /** 生成中途连接断开，保留已生成的部分。 */
  incomplete?: boolean
  /** 正在流式生成。 */
  pending?: boolean
  createdAt: string
}

/** 工具名 → 界面中文名。没收录的（以后新增的工具）原样显示。 */
const TOOL_LABELS: Record<string, string> = {
  // 只读
  weekly_volume: '查本周容量',
  recent_sessions: '查最近训练',
  today_nutrition: '查今日饮食',
  search_exercises: '找动作',
  search_foods: '找食物',
  create_food: '新建食物',
  body_metrics: '查身体数据',
  search_knowledge: '检索知识库',
  web_search: '联网搜索',
  session_detail: '看训练明细',
  list_meals: '看某天饮食',
  list_body_metrics: '看身体记录',
  // 写入（新增）
  record_workout: '记训练',
  record_meal: '记一餐',
  record_body_metric: '记身体数据',
  // 写入（修改，P7）
  update_workout_session: '改训练信息',
  update_workout_set: '改某一组',
  add_workout_exercise: '追加训练动作',
  update_meal: '改一餐',
  update_meal_item: '改饮食条目',
  add_meal_item: '追加饮食条目',
  update_body_metric: '改身体数据',
}

export function toolDisplayName(name: string): string {
  return TOOL_LABELS[name] ?? name
}

/** 一条工具 chip 的文案，例如「检索知识库 · 命中 3 条」「检索知识库 · 执行中…」。 */
export function toolStatusText(tool: UiToolEvent): string {
  const label = toolDisplayName(tool.name)
  switch (tool.status) {
    case 'running':
      return `${label} · 执行中…`
    case 'error':
      return tool.error ? `${label} · 失败：${tool.error}` : `${label} · 失败`
    case 'called':
      return `${label} · 已调用`
    case 'done':
      if (typeof tool.hits === 'number') return `${label} · 命中 ${tool.hits} 条`
      return `${label} · 完成`
  }
}

/** 历史消息的 `toolCalls` → 工具名列表（null / 脏数据一律变空数组）。 */
export function toolsFromHistory(toolCalls: string[] | null | undefined): string[] {
  if (!Array.isArray(toolCalls)) return []
  return toolCalls.filter((name): name is string => typeof name === 'string' && name !== '')
}

/** 用时（毫秒）→ 「4.2 秒」。非法值返回空串（模板据此不显示）。 */
export function formatElapsed(ms: number | null | undefined): string {
  if (typeof ms !== 'number' || !Number.isFinite(ms) || ms < 0) return ''
  return `${(ms / 1000).toFixed(1)} 秒`
}

function pad2(n: number): string {
  return n < 10 ? `0${n}` : String(n)
}

function sameDay(a: Date, b: Date): boolean {
  return (
    a.getFullYear() === b.getFullYear() &&
    a.getMonth() === b.getMonth() &&
    a.getDate() === b.getDate()
  )
}

/**
 * 会话列表里的简短时间：刚刚 / N 分钟前 / 今天 HH:mm / 昨天 / M月D日 / YYYY/M/D。
 * 后端时间形如 `2026-12-17T10:05:00`（本地时间，无时区后缀）。
 */
export function formatSessionTime(iso: string, now: Date = new Date()): string {
  if (typeof iso !== 'string' || iso.trim() === '') return ''
  const t = new Date(iso)
  if (Number.isNaN(t.getTime())) return ''
  const diff = now.getTime() - t.getTime()
  if (diff >= 0 && diff < 60_000) return '刚刚'
  if (diff >= 0 && diff < 3_600_000) return `${Math.floor(diff / 60_000)} 分钟前`
  if (sameDay(t, now)) return `${pad2(t.getHours())}:${pad2(t.getMinutes())}`
  const yesterday = new Date(now.getFullYear(), now.getMonth(), now.getDate() - 1)
  if (sameDay(t, yesterday)) return '昨天'
  if (t.getFullYear() === now.getFullYear()) return `${t.getMonth() + 1}月${t.getDate()}日`
  return `${t.getFullYear()}/${t.getMonth() + 1}/${t.getDate()}`
}

/** 参考来源分数：固定四位小数（RRF 分数很小，示例 0.0328）。 */
export function formatReferenceScore(score: number): string {
  return Number.isFinite(score) ? score.toFixed(4) : '—'
}

/** 参考来源的摘要上限（按折叠空白后的字符数算）。 */
export const REF_SNIPPET_MAX = 80

/** 片段摘要：折叠换行/多余空白，超长截断加省略号；展开全文时用原始 content。 */
export function summarizeText(text: string, max: number = REF_SNIPPET_MAX): string {
  const flat = (text ?? '').replace(/\s+/g, ' ').trim()
  if (flat.length <= max) return flat
  return `${flat.slice(0, max)}…`
}

/** 片段是否需要「展开全文」按钮。 */
export function isReferenceLong(text: string, max: number = REF_SNIPPET_MAX): boolean {
  return (text ?? '').replace(/\s+/g, ' ').trim().length > max
}

/**
 * 新会话的乐观标题，与后端 `AgentChatService.titleFrom` 保持同一口径：
 * 折叠空白；纯图片 →「图片对话」；超过 30 字截断加省略号。
 */
export function titleFromMessage(text: string, hasImage = false, hasFiles = false): string {
  const clean = (text ?? '').replace(/\s+/g, ' ').trim()
  if (clean === '') return hasImage ? '图片对话' : hasFiles ? '文件对话' : '新对话'
  return clean.length > 30 ? `${clean.slice(0, 30)}…` : clean
}
