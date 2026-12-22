import type { Directive } from 'vue'

/**
 * v-reveal —— 渐进展示指令（2026-12-22 P7）。
 *
 * 语义：容器进入视口时，让它的直接子元素依次上浮（`.reveal` → `.is-in`），
 * 按 DOM 顺序错峰 70ms（最多计到第 9 个）。指令挂载时先给子元素加 `.reveal`
 * 让它们处于不可见初始态，进入视口后同一帧加 `.is-in` 开始动画。
 *
 * 设计取舍：
 *  - 只给标了 v-reveal 的容器参与；没标的地方原样渲染，页面不会无端闪。
 *  - 用 IntersectionObserver：滚到哪揭示到哪，首屏提前一点触发（rootMargin -6%）；
 *    元素**已经**在视口里时 observer 会在下一帧立即回调，所以首屏不会被藏住。
 *  - 不支持 IntersectionObserver 的环境（jsdom / 老浏览器）直接加 `.is-in`，
 *    内容始终可见 —— 渐进展示是增强，不是可见性的前提。
 *  - 用户开启「减少动态效果」时同样直接可见（CSS 里另有兜底）。
 *  - 只播一次：揭示后 disconnect，切回来不重播。
 *  - `data-reveal-self`：让容器自己入场（不碰子元素），适合整块卡片/整页舞台。
 */
interface RevealEl extends HTMLElement {
  __revealObserver?: IntersectionObserver
}

function reducedMotion(): boolean {
  return typeof window !== 'undefined'
    && typeof window.matchMedia === 'function'
    && window.matchMedia('(prefers-reduced-motion: reduce)').matches
}

function revealTargets(el: HTMLElement): HTMLElement[] {
  if (el.hasAttribute('data-reveal-self')) return [el]
  return Array.from(el.children) as HTMLElement[]
}

function revealAll(el: HTMLElement): void {
  revealTargets(el).forEach((target, i) => {
    if (!target.style.getPropertyValue('--i')) target.style.setProperty('--i', String(i))
    target.classList.add('reveal', 'is-in')
  })
}

const reveal: Directive<RevealEl> = {
  mounted(el) {
    const targets = revealTargets(el)
    if (targets.length === 0) return
    if (typeof IntersectionObserver === 'undefined' || reducedMotion()) {
      revealAll(el)
      return
    }
    // 先标 .reveal 让目标处于不可见初始态（与显隐同一帧由 revealAll 的 is-in 接管）
    for (const target of targets) target.classList.add('reveal')

    const io = new IntersectionObserver(
      (entries) => {
        for (const entry of entries) {
          if (!entry.isIntersecting) continue
          revealAll(el)
          io.disconnect()
          delete el.__revealObserver
          break
        }
      },
      { threshold: 0.04, rootMargin: '0px 0px -5% 0px' },
    )
    io.observe(el)
    el.__revealObserver = io
  },
  unmounted(el) {
    el.__revealObserver?.disconnect()
    delete el.__revealObserver
  },
}

export default reveal
