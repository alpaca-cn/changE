/**
 * 认证接口。
 *
 * 与其它 api 模块不同，这里**不经过 callApi**：登录与刷新时还没有 token，
 * 而 callApi 的 401 分支会去触发刷新 —— 那是给「已登录但 access 过期」用的，
 * 在登录本身上会变成自我循环（登录 401 → 去刷新 → 刷新 401 → 跳登录页，
 * 而用户明明还没登录）。
 *
 * 所以这两个接口用裸 fetch，并各自处理自己的错误。
 */

export interface AuthUser {
  id: number
  email: string
  nickname: string
  role: string
}

export interface LoginResult {
  accessToken: string
  expiresIn: number
  user: AuthUser
}

/** 后端的错误格式统一是 `{ error: "中文原因" }`。 */
async function failMessage(res: Response): Promise<string> {
  try {
    const b = (await res.json()) as { error?: string }
    return b.error ?? `请求失败（HTTP ${res.status}）`
  } catch {
    return `请求失败（HTTP ${res.status}）`
  }
}

export async function sendCode(email: string, scene: 'register' | 'reset'): Promise<void> {
  const res = await fetch('/api/auth/code', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ email, scene }),
  })
  if (!res.ok) throw new Error(await failMessage(res))
}

export async function register(input: {
  email: string
  password: string
  code: string
  nickname?: string
}): Promise<void> {
  const res = await fetch('/api/auth/register', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(input),
  })
  if (!res.ok) throw new Error(await failMessage(res))
}

export async function login(input: {
  email: string
  password: string
  rememberMe: boolean
}): Promise<LoginResult> {
  const res = await fetch('/api/auth/login', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(input),
    credentials: 'same-origin', // 要收 refresh 的 Set-Cookie
  })
  if (!res.ok) throw new Error(await failMessage(res))
  return (await res.json()) as LoginResult
}

export async function logout(): Promise<void> {
  // 失败也不抛：本地状态一定要清掉，否则用户「点了退出还在里面」
  try {
    await fetch('/api/auth/logout', { method: 'POST', credentials: 'same-origin' })
  } catch {
    /* 网络断了也要退出 */
  }
}

export async function me(): Promise<AuthUser | null> {
  const res = await fetch('/api/auth/me', { credentials: 'same-origin' })
  if (!res.ok) return null
  return (await res.json()) as AuthUser
}

export async function resetPassword(input: {
  email: string
  code: string
  newPassword: string
}): Promise<void> {
  const res = await fetch('/api/auth/reset', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(input),
  })
  if (!res.ok) throw new Error(await failMessage(res))
}
