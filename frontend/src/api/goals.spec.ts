import {describe, expect, it} from 'vitest'
import { EMPTY_GOAL, goalPercent, goalRemaining, goalTone } from './goals'

describe('每日目标进度换算（api/goals）', () => {
  it('没设目标（null）时全部返回 null：调用方据此不画进度条', () => {
    expect(goalPercent(1200, null)).toBeNull()
    expect(goalTone(1200, null)).toBeNull()
    expect(goalRemaining(1200, null)).toBeNull()
    expect(EMPTY_GOAL.kcal).toBeNull()
  })

  it('百分比封顶 100、不低于 0、四舍五入为整数', () => {
    expect(goalPercent(0, 2000)).toBe(0)
    expect(goalPercent(1000, 2000)).toBe(50)
    expect(goalPercent(2000, 2000)).toBe(100)
    expect(goalPercent(3000, 2000)).toBe(100)
    expect(goalPercent(1, 3)).toBe(33)
  })

  it('目标是 0 时不出现 0/0=满格的假进度', () => {
    expect(goalPercent(0, 0)).toBe(100)
    expect(goalPercent(10, 0)).toBe(0)
    expect(goalTone(10, 0)).toBe('over')
  })

  it('状态：<80% under；80%~105% near；>105% over', () => {
    expect(goalTone(0, 2000)).toBe('under')
    expect(goalTone(1599, 2000)).toBe('under')
    expect(goalTone(1600, 2000)).toBe('near')
    expect(goalTone(2000, 2000)).toBe('near')
    expect(goalTone(2100, 2000)).toBe('near') // 105% 以内仍算 near（称量误差不报警）
    expect(goalTone(2101, 2000)).toBe('over')
  })

  it('还差多少：保留一位小数；超了是负数', () => {
    expect(goalRemaining(1500, 2100)).toBe(600)
    expect(goalRemaining(2100, 2100)).toBe(0)
    expect(goalRemaining(2300, 2100)).toBe(-200)
    expect(goalRemaining(120.34, 140)).toBe(19.7)
  })
})
