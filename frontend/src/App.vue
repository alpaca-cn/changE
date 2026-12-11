<script setup lang="ts">
import AppSidebar from './components/AppSidebar.vue'
import AppToolbar from './components/AppToolbar.vue'

/**
 * 应用外壳：侧边栏 + 工具条 + 路由视图。
 *
 * ## 2026-12-11：启动门删除
 *
 * 桌面版有一个 `StartupGate`：后端是本机子进程，首次启动要 12 秒导入动作库，
 * 那期间得挡住业务页，否则用户看到一屏红字。Web 版没有这个问题 ——
 * 后端常驻在服务器上，打开页面时它早就在跑。
 *
 * 认证门（未登录跳 `/login`）由路由守卫负责，不在这里。
 */
</script>

<template>
  <div class="shell">
    <AppSidebar />
    <div class="main">
      <AppToolbar />
      <main class="workspace">
        <RouterView />
      </main>
    </div>
  </div>
</template>

<style scoped>
.shell { display: flex; height: 100%; }
.main { flex: 1 1 auto; display: flex; flex-direction: column; min-width: 0; }
.workspace { flex: 1 1 auto; overflow-y: auto; }
</style>
