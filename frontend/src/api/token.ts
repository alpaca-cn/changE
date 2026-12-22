import { setTokenReader, setTokenRefresher } from './training'

/**
 * access token 的存放与刷新。
 *
 * ## access 放内存，不放 localStorage
 *
 * XSS 攻击者能读到 localStorage，读不到闭包里的变量。代价是**刷新页面就没了** ——
 * 所以启动时要先拿 refresh（在 httpOnly cookie 里）换一个新的 access。
 * 这个代价换来的是一段真实的价值：即使某个第三方脚本被注入，它也拿不到 token。
 *
 * ## 刷新要合并
 *
 * 页面一打开常会并发发几个请求，它们同时收到 401 时会各自去刷新 ——
 * 而 refresh 是**一次性**的（用过即废，见后端 RefreshTokenStore）。
 * 结果第一个成功、其余全失败，用户被踢回登录页。
 * 所以这里用一个 `refreshing` 变量把并发的刷新合并成一次。
 */

/** 内存里的 access。**不要 export 成可写引用**，只能通过 getToken 读。 */
let accessToken: string | null = null

/** 正在进行的刷新。并发 401 共享它。 */
let refreshing: Promise<string | null> | null = null

/** 当前 token。未登录或刷新失败时是 null。 */
export function getToken(): string | null {
  return accessToken
}

export function setToken(t: string | null) {
  accessToken = t
}

/** 后端登录/刷新接口的返回。 */
export interface AuthResult {
  accessToken: string
  expiresIn: number
  user: { id: number; email: string; nickname: string; role: string }
}

/**
 * 拿 refresh cookie 换一个新的 access。
 *
 * @return 新的 access；失败时 null（调用方据此跳登录页）
 */
/**
 * 用 refresh cookie 换一份完整登录态（access + user）。
 *
 * 与 {@link refreshAccess} 分开：后者给 401 重试路径用（只要 access），
 * 这里给启动恢复用 —— 需要 user 才知道「我是谁」，而 refresh 的响应本来就有它。
 */
export async function refreshSession(): Promise<AuthResult | null> {
  try {
    const res = await fetch('/api/auth/refresh', {
      method: 'POST',
      credentials: 'same-origin',
    })
    if (!res.ok) {
      accessToken = null
      return null
    }
    const body = (await res.json()) as AuthResult
    accessToken = body.accessToken
    return body
  } catch {
    accessToken = null
    return null
  }
}

export async function refreshAccess(): Promise<string | null> {
  // 并发合并：已经在刷新了就直接等那一次
  if (refreshing !== null) {
    return refreshing
  }
  refreshing = (async () => {
    try {
      const res = await fetch('/api/auth/refresh', {
        method: 'POST',
        credentials: 'same-origin',
      })
      if (!res.ok) {
        accessToken = null
        return null
      }
      const body = (await res.json()) as AuthResult
      accessToken = body.accessToken
      return accessToken
    } catch {
      // 网络断了一样按「刷新失败」处理：让界面上有明确的未登录态，
      // 而不是留一个「看起来登录了但每个请求都 401」的半死状态
      accessToken = null
      return null
    } finally {
      refreshing = null
    }
  })()
  return refreshing
}

// 把读取器注入给 api/training 的 callApi。
// **不在 training.ts 里直接 import 本模块**：两边会成环（callApi 要用 token，
// 刷新又要用 callApi 之外的 fetch），注入一个读取器打断它。
setTokenReader(getToken)
setTokenRefresher(refreshAccess)
