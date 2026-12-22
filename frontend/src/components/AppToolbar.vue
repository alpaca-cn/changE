<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { allRoutes } from '../nav'
import { currentUser, isLoggedIn, signOut } from '../stores/session'

const route = useRoute()
const router = useRouter()

// 页名从 nav.ts 查，不在模板里手写——布局改了这里不用动。
const title = computed(
  () => allRoutes().find((r) => r.path === route.path)?.label ?? 'changE',
)

/** 用户菜单是否展开。 */
const menuOpen = ref(false)

/** 昵称没有时退到邮箱前缀——「未命名用户」比空白更让人不安。 */
const displayName = computed(() => {
  const u = currentUser.value
  if (u === null) return ''
  if (u.nickname && u.nickname.trim() !== '') return u.nickname
  return u.email.split('@')[0]
})

/** 头像里那个字。 */
const initial = computed(() => displayName.value.slice(0, 1).toUpperCase() || '?')

async function onSignOut() {
  menuOpen.value = false
  await signOut()
  await router.push('/auth')
}
</script>

<template>
  <header class="toolbar liquid">
    <!-- h1 的文本必须保持「就是页名」（测试与读屏都靠它），所以用户菜单放在它外面 -->
    <h1>{{ title }}</h1>

    <div v-if="isLoggedIn && currentUser" class="who">
      <button type="button" class="avatar" :title="displayName" @click="menuOpen = !menuOpen">
        {{ initial }}
      </button>
      <div v-if="menuOpen" class="menu">
        <p class="name">{{ displayName }}</p>
        <p class="mail">{{ currentUser.email }}</p>
        <button type="button" class="out" @click="onSignOut">退出登录</button>
      </div>
    </div>
  </header>
</template>

<style scoped>
/* 顶栏也是一块悬浮玻璃（2026-12-22 P7）：贴在滚动容器顶部，圆角只在宿主留白内好看见。
   高度略收（60px），主区页面上滚时这层模糊把内容压住、不抢戏。 */
.toolbar {
  flex: 0 0 auto;
  position: sticky;
  top: 0;
  z-index: 25;
  display: flex;
  align-items: center;
  height: 58px;
  margin: 12px 14px 0;
  padding: 0 18px 0 22px;
  border-radius: 18px;
}

/* 面包屑前缀用 ::before 而不是再写一个节点：
   h1 的文本必须保持「就是页名」，否则工具条的测试与读屏都会多出一个产品名。 */
h1 { font-size: 15px; letter-spacing: -0.005em; }

h1::before {
  content: 'changE / ';
  color: var(--accent);
  font-weight: 400;
  letter-spacing: 0.04em;
  opacity: 0.75;
}

.who {
  margin-left: auto;
  position: relative;
}

.avatar {
  width: 34px;
  height: 34px;
  border-radius: 50%;
  border: 1px solid rgba(255, 255, 255, 0.85);
  background: linear-gradient(140deg, #c79a4e, var(--accent) 64%, #8f6a25);
  color: #fff;
  font: inherit;
  font-size: 13px;
  font-weight: 600;
  cursor: pointer;
  box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.4), 0 5px 14px rgba(143, 106, 37, 0.28);
  transition: transform 120ms var(--ease-out), box-shadow var(--dur-fast) ease;
}
.avatar:active { transform: scale(0.95); }
.avatar:hover { box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.4), 0 8px 20px rgba(143, 106, 37, 0.36); }

.menu {
  position: absolute;
  right: 0;
  top: 42px;
  min-width: 190px;
  padding: 10px 12px;
  border: 1px solid rgba(255, 255, 255, 0.9);
  border-radius: 14px;
  background: var(--liquid-bg);
  -webkit-backdrop-filter: blur(18px) saturate(170%);
  backdrop-filter: blur(18px) saturate(170%);
  box-shadow: 0 18px 44px rgba(60, 48, 28, 0.16), inset 0 1px 0 rgba(255, 255, 255, 0.8);
  z-index: 40;
  animation: menu-in 180ms var(--ease-out) both;
  transform-origin: top right;
}
@keyframes menu-in {
  from { opacity: 0; transform: translateY(-6px) scale(0.97); }
  to { opacity: 1; transform: none; }
}

.name { margin: 0; font-size: 13px; font-weight: 600; }
.mail { margin: 2px 0 8px; font-size: 11px; color: var(--text-dim); word-break: break-all; }

.out {
  width: 100%;
  padding: 6px 8px;
  border: var(--line-width) solid var(--line);
  border-radius: 6px;
  background: transparent;
  font: inherit;
  font-size: 12px;
  cursor: pointer;
  transition: background var(--dur-fast) ease, border-color var(--dur-fast) ease, color var(--dur-fast) ease;
}
.out:hover { border-color: var(--danger); color: var(--danger); background: rgba(168, 72, 46, 0.06); }
</style>
