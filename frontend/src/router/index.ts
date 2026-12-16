import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'
import type { Component } from 'vue'
import { allRoutes } from '../nav'
import { isLoggedIn, restoring, restoreSession, wireAuthLostHandler } from '../stores/session'

import TodayView from '../views/TodayView.vue'
import TrainingView from '../views/TrainingView.vue'
import DietView from '../views/DietView.vue'
import BodyMapView from '../views/BodyMapView.vue'
import ProgressView from '../views/ProgressView.vue'
import BodyDataView from '../views/BodyDataView.vue'
import AgentView from '../views/AgentView.vue'
import KnowledgeView from '../views/KnowledgeView.vue'
import SettingsView from '../views/SettingsView.vue'
import AboutView from '../views/AboutView.vue'
import AuthView from '../views/AuthView.vue'

// 用 Component 而不是 unknown：unknown 过不了 RouteRecordRaw 的 component 字段（TS2322）。
// 这里**刻意不写成更紧的键联合**（Record<'/today' | ..., Component>）——那样 nav.ts 里
// 拼错 path（比如 /body_map）会在编译期就报错，但路由表就再也无法由 nav.ts 派生。
// 代价是「nav.ts 加了项、忘了在这里加组件」编译期抓不到，改由 router.spec.ts 钉住。
const componentByPath: Record<string, Component> = {
  '/today': TodayView,
  '/training': TrainingView,
  '/diet': DietView,
  '/body-map': BodyMapView,
  '/progress': ProgressView,
  '/body': BodyDataView,
  '/agent': AgentView,
  '/kb': KnowledgeView,
  '/settings': SettingsView,
  '/about': AboutView,
}

// 路由表由 nav.ts 派生：布局改了这里不用动。
const routes: RouteRecordRaw[] = [
  { path: '/', redirect: '/today' },
  // 登录页独立于外壳：未登录不该看到侧边栏与导航
  { path: '/auth', name: 'auth', component: AuthView, meta: { public: true } },
  ...allRoutes().map((item) => ({
    path: item.path,
    name: item.name,
    component: componentByPath[item.path],
  })),
]

export const router = createRouter({
  history: createWebHistory(),
  routes,
})

// token 彻底失效时（refresh 也失败）由 api 层回调到这里。
// **放在 router 创建之后**：需要 push 才跳得了。
wireAuthLostHandler((to) => {
  void router.push(to)
})

/**
 * 登录守卫。
 *
 * ## 为什么要等 restoring
 *
 * access 放在内存里，刷新页面后就没了；而 refresh 在 httpOnly cookie 里还在。
 * 启动时 `restoreSession()` 要去换一个新的 access —— 这中间有一个短暂的空窗，
 * 此时 `isLoggedIn` 是 false。
 *
 * 如果守卫不等它，刷新页面会先跳登录页、再被拉回原页面，闪一下。
 * **闪一下不只是难看**：用户会以为「登录状态丢了」，然后去重新登录。
 */
router.beforeEach(async (to) => {
  // 等启动恢复完成（只做一次，之后 restoring 恒为 false）
  if (restoring.value) {
    await restoreSession()
  }

  const isPublic = to.meta.public === true

  if (!isPublic && !isLoggedIn.value) {
    // 记下本来想去哪，登录后跳回去 —— 否则用户点了个链接却被丢到首页
    return { path: '/auth', query: { next: to.fullPath } }
  }

  if (isPublic && isLoggedIn.value) {
    // 已登录还去登录页：直接进应用
    return { path: '/today' }
  }

  return true
})
