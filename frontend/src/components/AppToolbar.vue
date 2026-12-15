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
  <header class="toolbar">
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
.toolbar {
  flex: 0 0 auto;
  display: flex;
  align-items: center;
  height: 66px;
  padding: 0 30px;
  border-bottom: var(--line-width) solid var(--line);
}

/* 面包屑前缀用 ::before 而不是再写一个节点：
   h1 的文本必须保持「就是页名」，否则工具条的测试与读屏都会多出一个产品名。 */
h1 { font-size: 15px; }

h1::before {
  content: 'changE / ';
  color: var(--eyebrow);
  font-weight: 400;
  letter-spacing: 0.08em;
}

.who {
  margin-left: auto;
  position: relative;
}

.avatar {
  width: 32px;
  height: 32px;
  border-radius: 50%;
  border: var(--line-width) solid var(--line);
  background: var(--panel);
  color: var(--text);
  font: inherit;
  font-size: 13px;
  font-weight: 600;
  cursor: pointer;
}

.menu {
  position: absolute;
  right: 0;
  top: 40px;
  min-width: 190px;
  padding: 10px 12px;
  border: var(--line-width) solid var(--line);
  border-radius: var(--radius-sm);
  background: var(--panel);
  backdrop-filter: blur(12px);
  box-shadow: 0 8px 24px rgba(0, 0, 0, 0.06);
  z-index: 20;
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
}
.out:hover { border-color: var(--danger); color: var(--danger); }
</style>
