import { computed, ref } from 'vue'
import { refreshSession, setToken, type AuthResult } from '../api/token'
import { setAuthLostHandler } from '../api/training'
import * as authApi from '../api/auth'

/**
 * 把「token 彻底失效」接到路由上。
 *
 * 由 
outer/index.ts 调用一次。放在这里而不是 api 层，是因为
 * api 不该知道路由长什么样。
 */
export function wireAuthLostHandler(push: (p: string) => void) {
  setAuthLostHandler((from) => {
    // 清本地状态在前：否则跳过去的路由守卫会认为「还登录着」又弹回来
    setToken(null)
    currentUser.value = null
    push('/auth?next=' + encodeURIComponent(from))
  })
}

/**
 * 登录态。**住在组件外面**（模块单例），理由与 `agent-chat-store` 相同：
 * 路由切换会卸载组件，而登录态必须跨页面存活。
 *
 * 没有引入 Pinia：只有一份状态、没有 reducer 与派生依赖，
 * 一个模块单例比多一层需要注册的东西更直接。
 */

/** 当前用户。null = 未登录。 */
export const currentUser = ref<authApi.AuthUser | null>(null)

/** 启动时的「正在恢复登录态」标记。路由守卫要等它。 */
export const restoring = ref(true)

export const isLoggedIn = computed(() => currentUser.value !== null)

/**
 * 启动时恢复登录态。
 *
 * access 在内存里，刷新页面就没了；refresh 在 httpOnly cookie 里还在。
 * 所以启动时用 refresh 换一个新 access —— 这就是「记住我」的实现：
 * 用户不需要每次开页面都重新登录。
 */
export async function restoreSession(): Promise<void> {
  restoring.value = true
  try {
    // refresh 的响应里已经带 user（AuthResult），不必再拿 access 去调 /api/auth/me。
    // 2026-12-22 真机踩过：/me 走裸 fetch、不自动带 Authorization 头，于是刷新页面后
    // 总是 401 → 被踢回登录页，「记住我」等于没有。
    const result = await refreshSession()
    if (result === null) {
      currentUser.value = null
      return
    }
    applyLogin(result)
  } finally {
    restoring.value = false
  }
}

/** 登录成功后把结果落到内存与用户状态。 */
export function applyLogin(result: AuthResult) {
  setToken(result.accessToken)
  currentUser.value = result.user
}

/** 退出：**先清本地再看服务端**，后端挂了也不该把用户困在登录态里。 */
export async function signOut(): Promise<void> {
  await authApi.logout()
  setToken(null)
  currentUser.value = null
}

/** 供测试用：把状态重置回初始。 */
export function resetAuthState() {
  setToken(null)
  currentUser.value = null
  restoring.value = false
}
