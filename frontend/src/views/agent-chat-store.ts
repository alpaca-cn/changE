/**
 * 对话状态，**住在组件外面**。
 *
 * 2026-10-29 用户报「切一下界面对话就没了」，实测时序是这样的：
 *
 *   1. 发消息 → 用户那条进列表（后端也存了）
 *   2. 模型还在想（十几秒）
 *   3. 用户切走页面 → 组件销毁，`sending` 归零、列表清空
 *   4. 切回来 → 重新拉历史：**只有用户那条**，因为回答还没写进后端
 *
 * 表面看是「历史加载坏了」，实际是**对话状态住在组件里**：路由一换就断，
 * 还在飞的那次请求即使回来了也没人接。
 *
 * 所以这些 ref 提到模块作用域 —— 组件卸载时它们不动，进行中的请求也照样
 * 把结果写进同一个数组，切回来直接就是完整的。
 *
 * 没有用 Pinia：这里只有一份状态、没有复用与派生依赖，一个模块单例就够，
 * 少一层需要注册的东西。
 */
import { ref } from 'vue'
import type { AgentMessage } from '../api/agent'

export interface UiMessage extends AgentMessage {
  /** 这条消息附带的图片（data URL）。后端只存文字，刷新后图片会消失。 */
  image?: string
  /** 这一轮的用时。 */
  elapsedMs?: number
}

export const messages = ref<UiMessage[]>([])
export const draft = ref('')
export const image = ref<string | null>(null)
export const sending = ref(false)
export const error = ref<string | null>(null)
export const undoNote = ref<string | null>(null)

/** 本轮已经想了多久（秒）。 */
export const elapsed = ref(0)
let timer: ReturnType<typeof setInterval> | undefined

export function startTimer() {
  const began = Date.now()
  elapsed.value = 0
  stopTimer()
  timer = setInterval(() => {
    elapsed.value = (Date.now() - began) / 1000
  }, 100)
}

export function stopTimer() {
  if (timer !== undefined) {
    clearInterval(timer)
    timer = undefined
  }
}

/**
 * 历史只拉一次。
 *
 * 每次挂载都拉会把进行中的对话冲掉：切回来时后端还没有回答，
 * 拉到的是「只有用户那条」——正好复现用户报的那个现象。
 */
export function shouldLoadHistory(): boolean {
  return messages.value.length === 0 && !sending.value
}

/**
 * 清空对话状态。
 *
 * **测试之间必须调它**：状态现在住在模块作用域，同一个测试文件里上一个用例
 * 留下的对话会漏到下一个，表现成「明明清空了却还留着半条」。
 */
export function resetChatState() {
  stopTimer()
  messages.value = []
  draft.value = ''
  image.value = null
  sending.value = false
  error.value = null
  undoNote.value = null
  elapsed.value = 0
}
