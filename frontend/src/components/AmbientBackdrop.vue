<script setup lang="ts">
/**
 * 全屏的环境光背景（2026-12-22 P7）。
 *
 * 液态玻璃需要背后有东西可折：三团缓慢漂移的暖光（铜 / 鼠尾草绿 / 玫瑰灰）+
 * 一道很淡的纸面细线网格。全部 pointer-events: none，永远在最底层；
 * 只在应用外壳里出现（登录页不需要）。
 */
</script>

<template>
  <div class="ambient" aria-hidden="true">
    <span class="orb orb-a" />
    <span class="orb orb-b" />
    <span class="orb orb-c" />
    <span class="grid" />
  </div>
</template>

<style scoped>
.ambient {
  position: fixed;
  inset: 0;
  z-index: 0;
  overflow: hidden;
  pointer-events: none;
}

.orb {
  position: absolute;
  border-radius: 50%;
  filter: blur(70px);
  opacity: 0.85;
  will-change: transform;
  animation: orb-drift 26s var(--ease-in-out) infinite alternate;
}

.orb-a {
  top: -14%;
  left: -6%;
  width: 44vw;
  height: 44vw;
  background: radial-gradient(closest-side, var(--ambient-1), transparent);
}
.orb-b {
  right: -8%;
  top: 6%;
  width: 38vw;
  height: 38vw;
  background: radial-gradient(closest-side, var(--ambient-2), transparent);
  animation-duration: 32s;
  animation-delay: -8s;
}
.orb-c {
  left: 30%;
  bottom: -18%;
  width: 40vw;
  height: 40vw;
  background: radial-gradient(closest-side, var(--ambient-3), transparent);
  animation-duration: 38s;
  animation-delay: -14s;
}

@keyframes orb-drift {
  from { transform: translate3d(-24px, -14px, 0) scale(1); }
  to { transform: translate3d(28px, 22px, 0) scale(1.1); }
}

/* 很淡的纸面细线网格：只在画面上半部可见，往下渐隐 */
.grid {
  position: absolute;
  inset: 0;
  background-image:
    linear-gradient(rgba(150, 128, 96, 0.05) 1px, transparent 1px),
    linear-gradient(90deg, rgba(150, 128, 96, 0.05) 1px, transparent 1px);
  background-size: 56px 56px;
  -webkit-mask-image: radial-gradient(ellipse 80% 62% at 52% 36%, #000 30%, transparent 78%);
  mask-image: radial-gradient(ellipse 80% 62% at 52% 36%, #000 30%, transparent 78%);
}

@media (prefers-reduced-motion: reduce) {
  .orb { animation: none; }
}
</style>
