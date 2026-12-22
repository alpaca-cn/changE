<script setup lang="ts">
import { ref } from 'vue'
import { NAV_GROUPS } from '../nav'

const top = NAV_GROUPS.filter((g) => !g.pinnedBottom)
const bottom = NAV_GROUPS.filter((g) => g.pinnedBottom)

/**
 * 折叠态（2026-12-22 P7）。
 *
 * 宽屏默认展开；收起后只剩编号 + 一条选中态竖线，给宽表格（知识库、人体图）腾地方。
 * 状态只活在本组件里（刷新重置为展开），不写 localStorage —— 第一版先把「能收」做对。
 * 窄屏（< 900px）由 CSS 自动切成窄轨，不需要用户手动收。
 */
const collapsed = ref(false)
</script>

<template>
  <nav class="sidebar liquid" :class="{ collapsed }" aria-label="主导航">
    <!-- 品牌块：中文名 + 一行 8px 全大写字距标签。参考项目用的是 CSS ::before，
         这里用真节点，因为它是可被读屏读到的产品名。 -->
    <div class="brand">
      <span class="seal" aria-hidden="true">E</span>
      <div class="brand-text">
        <div class="nm">chang<i>E</i></div>
        <div class="cap">Personal Training System</div>
      </div>
      <button
        type="button"
        class="collapse-btn"
        :title="collapsed ? '展开侧栏' : '收起侧栏'"
        :aria-label="collapsed ? '展开侧栏' : '收起侧栏'"
        :aria-expanded="!collapsed"
        @click="collapsed = !collapsed"
      >
        <svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor"
             stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
          <path d="M15 6l-6 6 6 6" :class="{ flip: collapsed }" />
        </svg>
      </button>
    </div>

    <div class="scroll">
      <div v-for="group in top" :key="group.label" class="nav-group">
        <p class="group-label eyebrow">{{ group.label }}</p>
        <RouterLink
          v-for="item in group.items"
          :key="item.path"
          :to="item.path"
          class="nav-item"
          :title="collapsed ? `${item.label} · ${item.labelEn}` : undefined"
          :aria-label="collapsed ? item.label : undefined"
        >
          <span class="no">{{ item.no }}</span>
          <span class="tw">
            <b>{{ item.label }}</b>
            <em>{{ item.labelEn }}</em>
          </span>
          <span v-if="item.marker" class="marker">{{ item.marker }}</span>
        </RouterLink>
      </div>
    </div>

    <!-- 「我的」钉底部，用一条分隔线与功能区隔开 -->
    <div v-for="group in bottom" :key="group.label" class="nav-group pinned">
      <div class="divider" />
      <p class="group-label eyebrow">{{ group.label }}</p>
      <RouterLink
        v-for="item in group.items"
        :key="item.path"
        :to="item.path"
        class="nav-item"
        :title="collapsed ? `${item.label} · ${item.labelEn}` : undefined"
        :aria-label="collapsed ? item.label : undefined"
      >
        <span class="no">{{ item.no }}</span>
        <span class="tw">
          <b>{{ item.label }}</b>
          <em>{{ item.labelEn }}</em>
        </span>
      </RouterLink>
    </div>
  </nav>
</template>

<style scoped>
/* ── 液态玻璃侧栏（2026-12-22 P7 重做） ─────────────────────────────
   · 悬浮的圆角玻璃板（四周留 12px），不再是贴边的实色条。
   · 渐变半透明底 + 背后模糊饱和 + 顶部内高光 + 1px 亮边；左上斜向白光、
     右下淡铜反光两层叠在底色上，给玻璃「厚度」。
   · 选中态不再是一整块深色药丸，而是 铜边 + 半透亮底 + 左侧铜钉 —— 更像
     光在一层玻璃上被点亮。所有旧类名（.nav-item/.no/.tw/.group-label/
     .divider/.pinned/.marker/.brand .nm/.cap）保留，测试与读屏契约不变。
*/
.sidebar {
  position: sticky;
  top: 12px;
  align-self: flex-start;
  height: calc(100vh - 24px);
  width: 232px;
  flex: 0 0 232px;
  display: flex;
  flex-direction: column;
  padding: 18px 12px 14px;
  margin: 12px 0 12px 12px;
  border-radius: 22px;
  overflow: hidden;
  z-index: 30;
  transition: width 220ms var(--ease-out), flex-basis 220ms var(--ease-out), padding 220ms var(--ease-out);
}

/* 玻璃内的两层反光。伪元素在内容之下，不挡点击。 */
.sidebar::before {
  content: '';
  position: absolute;
  inset: 0;
  border-radius: inherit;
  background:
    linear-gradient(118deg, rgba(255, 255, 255, 0.55) 0%, rgba(255, 255, 255, 0) 32%),
    linear-gradient(300deg, rgba(181, 137, 58, 0.1) 0%, rgba(181, 137, 58, 0) 44%);
  pointer-events: none;
  z-index: 0;
}
/* 右侧内缘一条竖向高光，像玻璃切面 */
.sidebar::after {
  content: '';
  position: absolute;
  top: 12px;
  bottom: 12px;
  right: 0;
  width: 1px;
  border-radius: 1px;
  background: linear-gradient(to bottom, transparent, rgba(255, 255, 255, 0.9) 20%, rgba(181, 137, 58, 0.28) 60%, transparent);
  pointer-events: none;
  z-index: 0;
}
.sidebar > * {
  position: relative;
  z-index: 1;
}

/* ── 品牌 ─────────────────────────────────────────────── */
.brand {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 2px 4px 18px;
}

.seal {
  flex: none;
  width: 34px;
  height: 34px;
  display: grid;
  place-items: center;
  border-radius: 11px;
  background: linear-gradient(140deg, #c79a4e, var(--accent) 62%, #8f6a25);
  color: #fff;
  font-family: var(--serif);
  font-size: 19px;
  font-weight: 700;
  line-height: 1;
  box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.45), 0 6px 14px rgba(143, 106, 37, 0.32);
}

.brand-text { min-width: 0; flex: 1 1 auto; }

.brand .nm {
  font-size: 17px;
  font-weight: 700;
  letter-spacing: -0.01em;
  line-height: 1.05;
}

/* 只给最后一个字母上铜色，是一个很小的记忆点；其余靠字重与字距 */
.brand .nm i { font-style: normal; color: var(--accent); }

.brand .cap {
  margin-top: 5px;
  font-size: 8px;
  font-weight: 600;
  letter-spacing: var(--eyebrow-tracking);
  text-transform: uppercase;
  color: var(--eyebrow);
  white-space: nowrap;
}

.collapse-btn {
  flex: none;
  width: 26px;
  height: 26px;
  display: grid;
  place-items: center;
  padding: 0;
  border-radius: 8px;
  border: 1px solid rgba(255, 255, 255, 0.62);
  background: rgba(255, 255, 255, 0.42);
  color: var(--text-dim);
  cursor: pointer;
  transition: background var(--dur-fast) var(--ease-out), color var(--dur-fast) var(--ease-out);
}
.collapse-btn:hover {
  background: rgba(255, 255, 255, 0.86);
  color: var(--accent);
  border-color: rgba(181, 137, 58, 0.35);
}
.collapse-btn svg { transition: transform 200ms var(--ease-out); }
.collapse-btn svg.flip { transform: rotate(180deg); }

/* ── 分组与入口 ───────────────────────────────────────── */
.scroll {
  flex: 1 1 auto;
  overflow-y: auto;
  overflow-x: hidden;
  padding-right: 2px;
}

.nav-group { padding: 10px 0 0; }

/* 分组标题：很淡的小字，只是分区标记 */
.group-label {
  margin: 0 0 6px 10px;
  font-size: 9px;
  letter-spacing: var(--eyebrow-tracking);
  transition: opacity var(--dur-fast) ease;
}

.nav-item {
  display: flex;
  align-items: center;
  gap: 11px;
  padding: 10px 11px;
  margin-bottom: 2px;
  border-radius: 13px;
  border: 1px solid transparent;
  color: var(--text-dim);
  text-decoration: none;
  position: relative;
  transition:
    background-color var(--dur-fast) var(--ease-out),
    border-color var(--dur-fast) var(--ease-out),
    color var(--dur-fast) var(--ease-out),
    transform 120ms var(--ease-out);
}
.nav-item:active { transform: scale(0.98); }

.nav-item:hover {
  background: rgba(255, 255, 255, 0.62);
  border-color: rgba(255, 255, 255, 0.85);
  color: var(--text);
}
.nav-item:hover .no { color: var(--accent); }

/* 选中态：半透亮玻璃片 + 铜色左钉 + 一圈极细铜边。不是深色药丸——
   深色药丸和「悬浮的浅玻璃」不在一个材质语言里。 */
.nav-item.router-link-active {
  color: var(--text);
  background: linear-gradient(135deg, rgba(255, 255, 255, 0.92), rgba(252, 246, 234, 0.72));
  border-color: rgba(255, 255, 255, 0.95);
  box-shadow:
    inset 0 1px 0 rgba(255, 255, 255, 0.95),
    0 6px 16px rgba(120, 96, 52, 0.14),
    0 0 0 1px rgba(181, 137, 58, 0.16);
}
/* 选中项缓慢扫过的高光（仅此一处动，避免全屏闪烁） */
.nav-item.router-link-active::after {
  content: '';
  position: absolute;
  inset: 0;
  border-radius: inherit;
  background: var(--sheen);
  transform: translateX(-130%);
  animation: sidebar-sheen 7s var(--ease-in-out) 1.2s infinite;
  pointer-events: none;
  z-index: -1;
}
@keyframes sidebar-sheen {
  0%, 64% { transform: translateX(-130%); }
  90%, 100% { transform: translateX(130%); }
}

/* 左侧那条铜色竖条 */
.nav-item.router-link-active::before {
  content: '';
  position: absolute;
  left: -1px;
  top: 50%;
  transform: translateY(-50%);
  width: 3px;
  height: 18px;
  border-radius: 2px;
  background: linear-gradient(to bottom, #d8b06a, var(--accent));
  box-shadow: 0 0 8px rgba(181, 137, 58, 0.45);
}

.no {
  flex: none;
  width: 18px;
  text-align: center;
  font-family: var(--mono);
  font-size: 10px;
  font-weight: 600;
  color: var(--eyebrow);
  transition: color var(--dur-fast) ease;
}
.nav-item.router-link-active .no { color: var(--accent); }

.tw {
  display: flex;
  flex-direction: column;
  gap: 1px;
  min-width: 0;
  white-space: nowrap;
}

.tw b {
  font-weight: 500;
  font-size: 13px;
  line-height: 1.35;
}

.tw em {
  font-style: normal;
  font-size: 8px;
  font-weight: 600;
  letter-spacing: var(--eyebrow-tracking);
  text-transform: uppercase;
  color: var(--eyebrow);
}

.marker {
  margin-left: auto;
  font-size: 10px;
  letter-spacing: var(--eyebrow-tracking);
  color: var(--eyebrow);
  border: var(--line-width) solid var(--line);
  border-radius: var(--radius-sm);
  padding: 1px 5px;
}

.divider {
  height: 1px;
  background: linear-gradient(to right, transparent, var(--line) 12%, var(--line) 88%, transparent);
  margin: 6px 8px 12px;
}

.nav-group.pinned { padding-bottom: 2px; margin-top: auto; }

/* ── 折叠态：只留编号，品牌收成印章，分组标题淡出 ─────────────── */
.sidebar.collapsed { width: 72px; flex-basis: 72px; padding: 16px 10px 12px; }
.collapsed .brand { flex-direction: column; gap: 8px; padding-bottom: 14px; }
.collapsed .brand-text { display: none; }
.collapsed .seal { width: 30px; height: 30px; font-size: 17px; }
.collapsed .group-label { opacity: 0; height: 0; margin: 0; padding: 0; overflow: hidden; }
.collapsed .nav-item { justify-content: center; padding: 10px 0; gap: 0; }
.collapsed .tw { display: none; }
.collapsed .no { width: auto; font-size: 11px; }
.collapsed .divider { margin: 4px 4px 9px; }

/* ── 窄屏：自动收成窄轨（不含品牌文字），给工作区让路 ───────────── */
@media (max-width: 900px) {
  .sidebar {
    width: 72px;
    flex-basis: 72px;
    padding: 16px 10px 12px;
  }
  .brand { flex-direction: column; gap: 8px; padding-bottom: 14px; }
  .brand-text { display: none; }
  .brand .seal { width: 30px; height: 30px; font-size: 17px; }
  .group-label { opacity: 0; height: 0; margin: 0; padding: 0; overflow: hidden; }
  .nav-item { justify-content: center; padding: 10px 0; gap: 0; }
  .tw { display: none; }
  .no { width: auto; font-size: 11px; }
  .collapse-btn { display: none; }
  .divider { margin: 4px 4px 9px; }
}
</style>
