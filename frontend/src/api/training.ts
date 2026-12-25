/**
 * 训练域的 API 客户端，也是**全部后端调用的唯一出口**。
 *
 * ## 2026-12-11：从「外壳代发」改成「浏览器直接发」
 *
 * 桌面版时期，前端不发 HTTP：页面源（`tauri://localhost`）与后端的随机端口不同源，
 * 响应里没有 `Access-Control-Allow-Origin` 会被浏览器拦掉，所以请求交给 Rust 外壳的
 * `api_request` 命令代发，绕开同源策略。
 *
 * Web 版没有外壳了，后端与前端由 Nginx 反代到**同一个源**（`https://域名/api/*`），
 * 同源问题自然消失，直接 `fetch` 即可。这也意味着：
 *
 * - 不再需要 CORS 配置（同源）
 * - 认证靠 `Authorization: Bearer <accessToken>`（见 `token.ts`）
 * - 请求超时用 `AbortController`，语义与原来一致
 */

/** 后端自报的容量状态，与 `com.change.calc.VolumeCalculator.Status` 一一对应。 */
export type VolumeStatus = 'NOT_CONFIGURED' | 'UNTRAINED' | 'BELOW' | 'IN_RANGE' | 'ABOVE'

/** `GET /api/volume/weekly` 里的一块肌群。 */
export interface MuscleVolume {
  muscleGroupId: number
  nameZh: string
  nameEn: string
  /** 折算组数：主肌群 +1/组、次要肌群 +0.5/组，只算已完成的组。可能是 .5。 */
  sets: number
  /** 建议区间。`null` = 没配目标（`neck` 就是），不是 0。 */
  min: number | null
  max: number | null
  status: VolumeStatus
  /** 父组 name_en；null = 顶层。容量面板靠它缩进。 */
  parentEn: string | null
}

export interface WeeklyVolume {
  weekStart: string
  weekEnd: string
  /** **固定 17 块**，含 0 组的——「本周 0 组」这类提醒不能从列表里消失。 */
  muscles: MuscleVolume[]
}

/** `GET /api/exercises` 选择器里的一行。 */
export interface ExerciseSummary {
  id: number
  nameEn: string
  nameZh: string | null
  equipment: string | null
  isCompound: boolean
  category: string | null
}

export interface SessionSummary {
  id: number
  sessionDate: string
  title: string | null
  perceivedState: string | null
  /** 这次训练里有几个动作。首页卡片用。 */
  exercises: number
  /** 总共几组（含未完成的）。 */
  sets: number
  /** 最重的一组来自哪个动作；全是自重时为 null。 */
  topExerciseName: string | null
  /** 最重的一组多少 kg；全是自重时为 null（**不是 0**）。 */
  topWeight: number | null
}

export interface SetSnapshot {
  setType: string
  weight: number | null
  repetitions: number | null
  durationSeconds: number | null
  perSide: boolean
}

/** `GET /api/exercises/{id}/last-performance`（从没做过时后端回 204，这里是 `null`）。 */
export interface LastPerformance {
  sessionDate: string
  sessionExerciseId: number
  sets: SetSnapshot[]
}

export interface SetDetail {
  id: number
  setIndex: number
  setType: string
  weight: number | null
  repetitions: number | null
  durationSeconds: number | null
  perSide: boolean
  rir: number | null
  restSeconds: number | null
  completed: boolean
  targetWeight: number | null
  targetReps: number | null
}

export interface ExerciseDetail {
  sessionExerciseId: number
  exerciseId: number
  nameZh: string | null
  nameEn: string | null
  orderIndex: number
  note: string | null
  supersetGroup: string | null
  sets: SetDetail[]
}

export interface SessionDetail {
  id: number
  sessionDate: string
  title: string | null
  perceivedState: string | null
  note: string | null
  startedAt: string | null
  endedAt: string | null
  exercises: ExerciseDetail[]
}

/** 写一组。除 `completed` 外都允许为 null——「还没记」是一个真实状态。 */
export interface SetInput {
  setType: string
  weight: number | null
  repetitions: number | null
  durationSeconds: number | null
  perSide: boolean
  rir: number | null
  restSeconds: number | null
  completed: boolean
  targetWeight: number | null
  targetReps: number | null
}

export interface ExerciseInput {
  exerciseId: number
  note: string | null
  supersetGroup: string | null
  sets: SetInput[]
}

/** `POST /api/sessions` 的请求体。与后端 `WorkoutService.SessionInput` 字段名一致。 */
export interface SessionInput {
  sessionDate: string
  title: string | null
  perceivedState: string | null
  note: string | null
  startedAt: string | null
  endedAt: string | null
  exercises: ExerciseInput[]
}

export interface RecordResult {
  sessionId: number
  exercises: number
  sets: number
}

/**
 * 后端**明确回了一个状态码**的错误（400 校验失败、404 找不到……）。
 *
 * 与 {@link ApiTransportError} 分开：这一类的 `message` 通常可以直接显示给用户
 * （后端 400 的 `{error}` 就是中文的校验文案），而传输失败那句话是外壳给的。
 */
export class ApiError extends Error {
  readonly status: number
  constructor(status: number, message: string) {
    super(message)
    this.name = 'ApiError'
    this.status = status
  }
}

/** 连不上 / 超时 / 响应读不懂 / 后端还没起来——**不是**任何状态码能表达的东西。 */
export class ApiTransportError extends Error {
  constructor(message: string) {
    super(message)
    this.name = 'ApiTransportError'
  }
}

// `invoke` 的返回值形状，与 Rust `http::ApiResponse` 对应。
/**
 * 把参数拼成查询串。`undefined` / `null` / 空串一律**不出现**在 URL 里——
 * 后端对「省略」和「空串」的解释可能不同（比如 `date` 省略是「今天」），
 * 前端不许替它做决定。
 */
function query(params: Record<string, string | number | undefined | null>): string {
  const parts: string[] = []
  for (const [k, v] of Object.entries(params)) {
    if (v === undefined || v === null || v === '') continue
    parts.push(`${k}=${encodeURIComponent(String(v))}`)
  }
  return parts.length > 0 ? `?${parts.join('&')}` : ''
}

/**
 * 唯一发请求的地方。
 *
 * 三条分流（每一条都有测试钉住）：
 * - `invoke` reject → `ApiTransportError`（连不上/超时/后端没起来）；
 * - `204` → `null`（「这个动作没做过」不是一个错误）；
 * - 2xx → 解析后的对象；**其它** → `ApiError`，`message` 取后端 `{error}`。
 */
/**
 * 读当前 accessToken 的函数，由 `token.ts` 在启动时注入。
 *
 * **为什么不直接 import token 模块**：`token.ts` 要用 `callApi` 去调刷新接口，
 * 而这里要用 token —— 直接互相 import 会成环。注入一个读取器打断这个环，
 * 也让测试可以塞一个假的。
 */
/**
 * 拿 refresh 换新 access 的函数，由 `token.ts` 注入。
 *
 * 与 `tokenReader` 同样的理由：直接 import 会成环。
 */
let refresher: () => Promise<string | null> = async () => null

export function setTokenRefresher(fn: () => Promise<string | null>) {
  refresher = fn
}

function refreshAccess(): Promise<string | null> {
  return refresher()
}

/**
 * 登录态失效时的回调，由 `router` 注入。
 *
 * **不在这个模块里直接 import router**：api 层不该依赖路由层
 * （会成环，且让 api 无法在纯单元测试里使用）。
 * 注入一个函数，测试里可以塞空的。
 */
let onAuthLost: ((returnTo: string) => void) | null = null

export function setAuthLostHandler(fn: (returnTo: string) => void) {
  onAuthLost = fn
}

let tokenReader: () => string | null = () => null

export function setTokenReader(reader: () => string | null) {
  tokenReader = reader
}

function accessToken(): string | null {
  return tokenReader()
}

/** 默认超时。普通请求都是服务端毫秒级，10 秒足够低调地失败。 */
const DEFAULT_TIMEOUT_MS = 10_000

/**
 * 发一次请求。**前端所有后端调用的唯一出口。**
 *
 * @param timeoutMs 可选超时。**只有「要等外部模型」的请求才该传它**——
 *   模型十几到几十秒，用默认 10 秒会在拿到答案前把自己掐断
 *   （2026-10-25 的「识别不了图片」就是这么来的）。
 */
export async function callApi(
  method: 'GET' | 'POST' | 'PUT' | 'DELETE',
  path: string,
  body?: unknown,
  timeoutMs?: number,
  opts: { isRetry?: boolean } = {},
): Promise<unknown> {
  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(), timeoutMs ?? DEFAULT_TIMEOUT_MS)

  let res: Response
  try {
    res = await fetch(path, {
      method,
      headers: {
        ...(body === undefined ? {} : { 'Content-Type': 'application/json' }),
        // token 由 initAuth 注入的读取器提供；未登录时为空，后端回 401
        ...(accessToken() === null ? {} : { Authorization: `Bearer ${accessToken()}` }),
      },
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: controller.signal,
      // refreshToken 走 httpOnly cookie，必须带上
      credentials: 'same-origin',
    })
  } catch (e) {
    // AbortError 要翻译成「超时」，否则用户看到的是一句 `The operation was aborted`
    if (e instanceof DOMException && e.name === 'AbortError') {
      const secs = Math.round((timeoutMs ?? DEFAULT_TIMEOUT_MS) / 1000)
      throw new ApiTransportError(`请求超过 ${secs} 秒没有响应`)
    }
    // fetch 只在**网络层**失败时抛（DNS、连接被拒、CORS）。HTTP 4xx/5xx 不抛。
    throw new ApiTransportError(`连不上服务器：${e instanceof Error ? e.message : String(e)}`)
  } finally {
    clearTimeout(timer)
  }

  if (res.status === 204) return null

  // 401：access 过期了，试着用 refresh 换一个新的再来一次。
  //
  // **只重试一次**：如果换了新 token 还是 401，说明问题不在 token（账号被禁用、
  // 或者 refresh 也失效了），再重试就是死循环。
  //
  // 这段逻辑放在这里而不是 axios 拦截器里，是因为前端本来就没有 axios ——
  // 桌面版用的是 Tauri 的 invoke，改成 fetch 后所有请求都经过这个函数，
  // 在这里做一次就等于给全部接口加了自动刷新。
  if (res.status === 401 && !opts.isRetry) {
    const fresh = await refreshAccess()
    if (fresh !== null) {
      return callApi(method, path, body, timeoutMs, { isRetry: true })
    }
    // 刷新也失败 = 真的登不上了。
    //
    // **必须主动跳登录页**：否则用户看到的是「这一页加载失败」，
    // 而刷新页面又能进去（因为 /auth 的判断在路由守卫里），
    // 表现成「时好时坏」，很难自己想到是登录过期。
    onAuthLost?.(window.location.pathname)
    throw new ApiError(401, '登录已过期，请重新登录')
  }

  if (res.status === 401) {
    onAuthLost?.(window.location.pathname)
    throw new ApiError(401, '登录已过期，请重新登录')
  }

  const text = await res.text()

  let parsed: unknown
  try {
    parsed = text ? JSON.parse(text) : null
  } catch {
    // **绝不能**把读不懂的正文当成 undefined 放过去：界面会静默渲染成空白，
    // 而调用方以为拿到了数据（`as T` 是不做校验的类型断言）。
    // 2026-10-25 就是因为这个，模型列表拉回来时界面一片空白。
    throw new ApiError(res.status, `服务器返回了读不懂的正文（HTTP ${res.status}）`)
  }

  if (res.ok) return parsed

  const message = (parsed as { error?: string } | null)?.error
  throw new ApiError(res.status, message ?? `服务器返回 HTTP ${res.status}`)
}

/** 本周容量（`date` 省略 = 今天，由后端决定，前端不自己算日期）。 */
export async function weeklyVolume(date?: string): Promise<WeeklyVolume> {
  return (await callApi('GET', `/api/volume/weekly${query({ date })}`)) as WeeklyVolume
}

/** 最近 5 次训练，新的在前。 */
export async function recentSessions(): Promise<SessionSummary[]> {
  return (await callApi('GET', '/api/sessions/recent')) as SessionSummary[]
}

/** 一次训练的完整内容。不存在时后端回 404 → `ApiError(404)`。 */
export async function sessionDetail(id: number): Promise<SessionDetail> {
  return (await callApi('GET', `/api/sessions/${id}`)) as SessionDetail
}

/** 动作选择器。`category` 不给时后端默认排除 `stretching`。 */
export async function searchExercises(params: {
  muscleGroupId?: number
  q?: string
  category?: string
  limit?: number
}): Promise<ExerciseSummary[]> {
  return (await callApi('GET', `/api/exercises${query(params)}`)) as ExerciseSummary[]
}

/** 某动作上次的表现；**从没做过**时返回 `null`（不是异常）。 */
export async function lastPerformance(exerciseId: number): Promise<LastPerformance | null> {
  return (await callApi('GET', `/api/exercises/${exerciseId}/last-performance`)) as LastPerformance | null
}

/** 记一次完整训练。校验失败时后端回 400，`message` 就是它的中文说明。 */
export async function recordSession(input: SessionInput): Promise<RecordResult> {
  return (await callApi('POST', '/api/sessions', input)) as RecordResult
}
