<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import AppSidebar from './components/AppSidebar.vue'
import AppToolbar from './components/AppToolbar.vue'
import AmbientBackdrop from './components/AmbientBackdrop.vue'

/**
 * 应用外壳：环境光背景 + 液态玻璃侧栏 + 玻璃工具条 + 路由视图。
 *
 * ## 2026-12-22 P7：渐进展示
 *
 * RouterView 用 v-slot 包一层带 key 的过渡容器：切页时旧页快速淡出、新页的
 * 标题与内容逐层上浮（各页面内部再用 v-reveal 做逐条错峰）。首屏没有「从别页
 * 滑入」——直接以进入动画出现。
 *
 * 认证门（未登录跳 `/login`）由路由守卫负责，不在这里。
 *
 * ## 2026-12-22：登录/注册页独立于主界面
 *
 * `meta.public` 的路由（登录/注册/重置密码）不渲染侧边栏、工具条与环境光，
 * 只有 AuthView 自己的整页品牌舞台；登录成功后路由跳到 `/today`，外壳才出现。
 */

const route = useRoute()
const standalone = computed(() => route.meta.public === true)

/**
 * 切页回到顶部。
 *
 * `.workspace` 是唯一的滚动容器，路由切换时它不会重建 —— 浏览器会保留上一页的
 * scrollTop（长页面滚到底再点侧栏，新页一进来就在半截）。2026-12-22 用户反馈
 * 「饮食页没有记下来的接口、输入不了东西」，截图正是从「从其他日期复制」开始：
 * 顶部的搜食物输入框与保存按钮被上一页的滚动位置顶出了视口。所以每次路径变化都
 * 立刻把滚动位置归零（behavior: instant，账户页不会先滚一段动画）。
 */
const workspaceEl = ref<HTMLElement | null>(null)
watch(
  () => route.path,
  () => {
    // 立刻归零一次：旧页还在做离场动画时就已经把滚动容器拉回顶部，
    // 新页挂载后不会再拿到上一页的 scrollTop。
    if (workspaceEl.value !== null) workspaceEl.value.scrollTop = 0
    void nextTick(() => {
      if (workspaceEl.value !== null) workspaceEl.value.scrollTop = 0
    })
  },
)
</script>

<template>
  <!-- 认证页：独立整页，不带任何外壳 -->
  <RouterView v-if="standalone" />

  <div v-else class="shell">
    <AmbientBackdrop />
    <AppSidebar />
    <div class="main">
      <AppToolbar />
      <main ref="workspaceEl" class="workspace">
        <RouterView v-slot="{ Component }">
          <Transition name="page" mode="out-in">
            <div :key="route.path" class="page-host">
              <component :is="Component" />
            </div>
          </Transition>
        </RouterView>
      </main>
    </div>
  </div>
</template>

<style scoped>
.shell {
  position: relative;
  display: flex;
  height: 100%;
  isolation: isolate;
}
.main {
  flex: 1 1 auto;
  display: flex;
  flex-direction: column;
  min-width: 0;
  position: relative;
  z-index: 1;
}
.workspace {
  flex: 1 1 auto;
  overflow-y: auto;
  overflow-x: hidden;
}
.page-host { min-height: 100%; }

/* 页面切换：旧页 140ms 淡出下沉，新页 320ms 上浮。
   用 mode="out-in" 避免两页叠在一起的高度跳变。 */
.page-enter-active {
  transition: opacity 320ms var(--ease-out), transform 320ms var(--ease-out);
}
.page-leave-active {
  transition: opacity 140ms ease, transform 140ms ease;
}
.page-enter-from {
  opacity: 0;
  transform: translateY(10px);
}
.page-leave-to {
  opacity: 0;
  transform: translateY(-6px);
}

@media (prefers-reduced-motion: reduce) {
  .page-enter-active, .page-leave-active { transition: none; }
  .page-enter-from, .page-leave-to { opacity: 1; transform: none; }
}
</style>
