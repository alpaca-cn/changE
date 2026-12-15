import { computed, ref } from 'vue'
import { refreshAccess, setToken, type AuthResult } from '../api/token'
import * as authApi from '../api/auth'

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
    const token = await refreshAccess()
    if (token === null) {
      currentUser.value = null
      return
    }
    const u = await authApi.me()
    currentUser.value = u
    if (u === null) {
      // token 换到了但 /me 不通：说明账号被禁用了，按未登录处理
      setToken(null)
    }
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
