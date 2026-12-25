import { callApi } from './training'

/**
 * 每日营养目标（P9）的 API 客户端。
 *
 * 一个用户一份目标；四项都可为 null（= 没设，界面不画那一项的进度）。
 * 保存是整行覆盖（PUT）：每次把四个输入框整份提交，null 即清掉该项。
 */
export interface DailyGoal {
  kcal: number | null
  protein: number | null
  carb: number | null
  fat: number | null
  updatedAt: string | null
}

/** 空目标：从没设过时后端就是这个形状（四项全 null），不是 404。 */
export const EMPTY_GOAL: DailyGoal = { kcal: null, protein: null, carb: null, fat: null, updatedAt: null }

/** 读取当前用户的目标（没设过 = 四项全 null）。 */
export async function getGoal(): Promise<DailyGoal> {
  return (await callApi('GET', '/api/goals')) as DailyGoal
}

/** 整行保存（PUT）：没给/为 null 的项会被清掉。 */
export async function saveGoal(input: { kcal: number | null; protein: number | null; carb: number | null; fat: number | null }): Promise<DailyGoal> {
  return (await callApi('PUT', '/api/goals', input)) as DailyGoal
}

/** 清空目标（删除整行）。 */
export async function clearGoal(): Promise<{ cleared: boolean }> {
  return (await callApi('DELETE', '/api/goals')) as { cleared: boolean }
}

/**
 * 进度条宽度（0..100 的百分比整数）与状态。
 *
 * - 没有目标（goal 为 null）→ null：调用方不画进度条，而不是画 0%。
 * - 目标为 0 → 特殊处理：有理（0 克脂肪的极端目标不太合理但允许存）；已完成 0 算 100%？不算——
 *   返回 0，除非实际值也为 0 才 100，避免「0/0 显示满格」误导。
 * - 超过 100% 封顶在 100（宽度），是否超标由调用方用 tone 判断。
 */
export type GoalTone = 'under' | 'near' | 'over' | 'done'

export function goalPercent(value: number, goal: number | null | undefined): number | null {
  if (goal === null || goal === undefined) return null
  if (goal <= 0) return value <= 0 ? 100 : 0
  return Math.max(0, Math.min(100, Math.round((value / goal) * 100)))
}

/**
 * 进度的状态色：
 * - under：< 80%
 * - near：80% ~ 100%（快到了 / 正好）
 * - over：> 105%（明显超了）—— 100~105% 仍算 near（称量误差不报警）
 */
export function goalTone(value: number, goal: number | null | undefined): GoalTone | null {
  if (goal === null || goal === undefined) return null
  if (value <= 0 && goal > 0) return 'under'
  const pct = goal <= 0 ? (value <= 0 ? 100 : 999) : (value / goal) * 100
  if (pct > 105) return 'over'
  if (pct >= 80) return 'near'
  return 'under'
}

/** 还差多少（保留一位小数；超了返回负数 = 超出量）。没有目标 → null。 */
export function goalRemaining(value: number, goal: number | null | undefined): number | null {
  if (goal === null || goal === undefined) return null
  return Math.round((goal - value) * 10) / 10
}
