<script setup lang="ts">
import { onMounted, onUnmounted, ref, watch } from 'vue'
import SessionList from '../components/SessionList.vue'
import ExerciseDetailPanel from '../components/ExerciseDetailPanel.vue'
import { exerciseDetail, type ExerciseDetail } from '../api/exercise-detail'
import {
  lastPerformance,
  recordSession,
  recentSessions,
  searchExercises,
  sessionDetail,
  weeklyVolume,
  type ExerciseSummary,
  type MuscleVolume,
  type SessionDetail,
  type SessionSummary,
} from '../api/training'
import {
  emptyRow,
  lastPerformanceNote,
  rowsFromLastPerformance,
  toNumber,
  toSessionInputMulti,
  todayIso,
  validationErrorMulti,
  type DraftItem,
  type SetRow,
} from './training-form'

/**
 * 训练记录页：走设计文档流程①。
 *
 *   选肌群 → 出动作列表 → 选动作 → 填 60 × 8 · 打勾 → 自动带出上次重量
 *   → 继续下一组… → 结束训练 → 写入 Session / Exercise / Set
 *
 * 状态全部是**组件内的 ref**，没引入 store：这一页用完即弃，跨页共享的只有
 * 「最近训练」，而那一份每次进页面重取一次就够——引入 Pinia 只会多一层
 * 需要在页面间同步的缓存。
 */

/** 输入搜索的防抖。太短会在每个按键上都打一次后端，太长会显得迟钝。 */
const SEARCH_DEBOUNCE_MS = 300

function reason(e: unknown): string {
  return e instanceof Error ? e.message : String(e)
}

// ---- 肌群（复用周容量那 17 块，不新增后端端点）----
const muscles = ref<MuscleVolume[]>([])
const musclesError = ref<string | null>(null)
const selectedMuscleId = ref<number | ''>('')

// ---- 动作选择 ----
const query = ref('')
const exercises = ref<ExerciseSummary[]>([])
const exercisesError = ref<string | null>(null)
/**
 * 这次训练的草稿：**多个动作**，每个动作各自有自己的组。
 *
 * 2026-10-25 之前这里是 `selectedExercise` + 一份 `rows`，点第二个动作会把第一个
 * 覆盖掉 —— 用户报的就是「记完辅助引体，点高位下拉，引体的记录没了」。
 * 一天练一块肌肉不可能只有一个动作，所以模型必须是一列而不是一个。
 */
const draft = ref<DraftItem[]>([])

// ---- 训练本身 ----
const title = ref('')
const perceivedState = ref('')
const note = ref('')

// ---- 提交与历史 ----
const saving = ref(false)
const saveError = ref<string | null>(null)
const savedSummary = ref('')
const recent = ref<SessionSummary[]>([])
const recentError = ref<string | null>(null)
const detail = ref<SessionDetail | null>(null)
const detailError = ref<string | null>(null)

// ---- 组间休息计时器（P9）：对标 Hevy / Strong 的自动休息倒计时 ----
// 勾完一组就自动开始；可调 60/90/120 秒；可以 +30 秒或跳过；离开页面（组件卸载）清理定时器。
const REST_PRESETS = [60, 90, 120] as const
const restSeconds = ref(90)
const restLeft = ref(0)
const restRunning = ref(false)
let restTimer: number | undefined

function clearRestTimer() {
  if (restTimer !== undefined) {
    window.clearInterval(restTimer)
    restTimer = undefined
  }
}

function stopRest() {
  clearRestTimer()
  restRunning.value = false
  restLeft.value = 0
}

function startRest() {
  clearRestTimer()
  restLeft.value = restSeconds.value
  restRunning.value = true
  restTimer = window.setInterval(() => {
    if (restLeft.value <= 1) {
      restLeft.value = 0
      stopRest()
      return
    }
    restLeft.value -= 1
  }, 1000)
}

function addRest(seconds: number) {
  if (!restRunning.value) return
  restLeft.value += seconds
}

function setRestPreset(sec: number) {
  restSeconds.value = sec
}

/** 倒计时显示为 mm:ss。 */
function restClock(sec: number): string {
  const m = Math.floor(sec / 60)
  const ss = sec % 60
  return `${String(m).padStart(2, '0')}:${String(ss).padStart(2, '0')}`
}

/** 一组完成勾选状态变化时调用：勾上 → 开始休息；取消勾选不动计时器。 */
function onCompletedChange(completed: boolean) {
  if (completed) startRest()
}

// ---- 训练完成摘要（P9）：保存成功后展示这一场练了多少，然后清空草稿 ----
const lastSummary = ref<{ exercises: number; sets: number; completedSets: number; volume: number } | null>(null)

function summarizeDraft(items: DraftItem[]) {
  let sets = 0
  let completedSets = 0
  let volume = 0
  for (const it of items) {
    for (const r of it.rows) {
      sets += 1
      if (!r.completed) continue
      completedSets += 1
      const w = toNumber(r.weight)
      const reps = toNumber(r.repetitions)
      if (w !== null && reps !== null) volume += w * reps
    }
  }
  return { exercises: items.length, sets, completedSets, volume: Math.round(volume * 10) / 10 }
}

// ---- 动作详情抽屉（看做法） ----
// 与「这次训练的历史详情」是两件事：那个叫 detail，这个叫 panelDetail。
const panelOpen = ref(false)
const panelDetail = ref<ExerciseDetail | null>(null)
const panelLoading = ref(false)
const panelError = ref<string | null>(null)
let panelSeq = 0

async function loadMuscles() {
  try {
    const v = await weeklyVolume()
    muscles.value = v.muscles
    musclesError.value = null
  } catch (e) {
    // **不显示空列表**：空列表会让人以为「库里没有肌群」，而真因是取数失败。
    muscles.value = []
    musclesError.value = reason(e)
  }
}

async function loadRecent() {
  try {
    recent.value = await recentSessions()
    recentError.value = null
  } catch (e) {
    recentError.value = reason(e)
  }
}

async function runSearch() {
  const q = query.value.trim()
  const muscleGroupId = selectedMuscleId.value === '' ? undefined : selectedMuscleId.value
  if (q === '' && muscleGroupId === undefined) {
    exercises.value = []
    return
  }
  try {
    exercises.value = await searchExercises({
      muscleGroupId,
      q: q === '' ? undefined : q,
    })
    exercisesError.value = null
  } catch (e) {
    exercises.value = []
    exercisesError.value = reason(e)
  }
}

let searchTimer: number | undefined
function clearSearchTimer() {
  if (searchTimer !== undefined) {
    window.clearTimeout(searchTimer)
    searchTimer = undefined
  }
}

// 输入框防抖；选肌群走 `onMuscleChange` 立刻搜（点一下就该有结果）
watch(query, () => {
  clearSearchTimer()
  searchTimer = window.setTimeout(() => void runSearch(), SEARCH_DEBOUNCE_MS)
})

onUnmounted(() => {
  clearSearchTimer()
  clearRestTimer()
})

function onMuscleChange() {
  clearSearchTimer()
  void runSearch()
}

/** 选中一个动作：把「上次」带出来。 */
/**
 * 把一个动作**加进草稿**（不是替换）。
 *
 * 已在草稿里的动作不重复加：再点一次多半是想改它的组，而不是想要两条同名记录。
 */
async function pickExercise(ex: ExerciseSummary) {
  saveError.value = null
  savedSummary.value = ''

  if (draft.value.some((item) => item.exerciseId === ex.id)) {
    return
  }

  let rows: SetRow[] = [emptyRow()]
  let note = ''
  try {
    const lp = await lastPerformance(ex.id)
    rows = rowsFromLastPerformance(lp)
    note = lastPerformanceNote(lp)
  } catch (e) {
    // 带不出上次不该拦住记录：给一行空组，把原因说出来
    saveError.value = reason(e)
  }

  draft.value.push({
    exerciseId: ex.id,
    nameZh: ex.nameZh,
    nameEn: ex.nameEn,
    rows,
    prefillNote: note,
  })
}

function addRow(item: DraftItem) {
  item.rows.push(emptyRow())
}

function removeRow(item: DraftItem, index: number) {
  item.rows.splice(index, 1)
}

/** 把整个动作从草稿里去掉（不是删它的某一组）。 */
function removeExercise(index: number) {
  draft.value.splice(index, 1)
}

/** 这个动作是否已在草稿里（选择器上打高亮用）。 */
function isPicked(id: number): boolean {
  return draft.value.some((item) => item.exerciseId === id)
}

async function save() {
  saveError.value = ''
  savedSummary.value = ''

  const problem = validationErrorMulti(draft.value)
  if (problem !== null) {
    saveError.value = problem
    return
  }

  saving.value = true
  try {
    const result = await recordSession(
      toSessionInputMulti({
        sessionDate: todayIso(),
        title: title.value,
        perceivedState: perceivedState.value,
        note: note.value,
        items: draft.value,
      }),
    )
    savedSummary.value = `已记录：${result.exercises} 个动作 / ${result.sets} 组`
    lastSummary.value = summarizeDraft(draft.value)
    stopRest()
    // 清空草稿，但**保留肌群与搜索词**——下一场训练多半还是这几块肌肉
    draft.value = []
    title.value = ''
    perceivedState.value = ''
    note.value = ''
    await loadRecent()
  } catch (e) {
    // **表单不清空**：服务端拒绝时把用户填的东西丢掉是最气人的事
    saveError.value = reason(e)
  } finally {
    saving.value = false
  }
}

async function openDetail(id: number) {
  detailError.value = null
  try {
    detail.value = await sessionDetail(id)
  } catch (e) {
    detail.value = null
    detailError.value = reason(e)
  }
}

/**
 * 打开「看做法」抽屉并取详情。
 *
 * 不跳页：跳页会把已经填好的组丢掉。面板盖在当前页上，关掉后组还在。
 * 连点（或关掉又开）时用序号丢掉过期响应——先发的可能后到，把已关闭的
 * 面板改成有内容只会让人以为点错了。
 */
async function openExerciseDetail(item: DraftItem) {
  const seq = ++panelSeq
  panelOpen.value = true
  panelDetail.value = null
  panelError.value = null
  panelLoading.value = true
  try {
    const d = await exerciseDetail(item.exerciseId)
    if (seq !== panelSeq) return
    panelDetail.value = d
  } catch (e) {
    if (seq !== panelSeq) return
    panelError.value = reason(e)
  } finally {
    if (seq === panelSeq) panelLoading.value = false
  }
}

function closeExerciseDetail() {
  panelOpen.value = false
  // 推走序号：还在路上的响应不该写进一个已经关掉的面板
  panelSeq += 1
}

onMounted(() => {
  void loadMuscles()
  void loadRecent()
})
</script>

<template>
  <section class="page">
    <p class="eyebrow">记录</p>
    <h2>训练记录</h2>

    <!-- 1. 选肌群 → 出动作列表 -->
    <div class="picker">
      <label class="field">
        <span class="label">肌群</span>
        <!-- 取不到肌群时**不显示空下拉**：空列表会被读成「库里没有肌群」 -->
        <select v-if="!musclesError" v-model="selectedMuscleId" class="muscle-picker" @change="onMuscleChange">
          <option value="">选择肌群</option>
          <option v-for="m in muscles" :key="m.muscleGroupId" :value="m.muscleGroupId">
            {{ m.nameZh }}
          </option>
        </select>
        <span v-else class="err">{{ musclesError }}</span>
      </label>

      <label class="field">
        <span class="label">搜索动作</span>
        <input v-model="query" class="query" type="search" placeholder="中文名或英文名" />
      </label>
    </div>

    <p v-if="exercisesError" class="err">{{ exercisesError }}</p>
    <ul v-else-if="exercises.length > 0" class="exercises">
      <li v-for="ex in exercises" :key="ex.id">
        <button
          type="button"
          class="exercise"
          :class="{ picked: isPicked(ex.id) }"
          @click="pickExercise(ex)"
        >
          <span class="ex-name">{{ ex.nameZh || ex.nameEn }}</span>
          <span class="ex-meta">{{ ex.nameZh ? ex.nameEn : '' }}{{ ex.equipment ? ` · ${ex.equipment}` : '' }}</span>
        </button>
      </li>
    </ul>

    <!--
      2. 草稿：**多个动作**，每个动作一块，各自有自己的组。
         点「结束训练」一次性全部保存 —— 动作可以一直往上加，加错了就移除那一块。
    -->
    <template v-if="draft.length > 0">
      <section v-for="(item, idx) in draft" :key="item.exerciseId" class="draft-item">
        <div class="exercise-head">
          <h3>{{ item.nameZh || item.nameEn }}</h3>
          <div class="head-actions">
            <!-- 看做法是抽屉，不跳页：跳走会把已经填好的组丢掉 -->
            <button type="button" class="look-up" @click="openExerciseDetail(item)">看做法</button>
            <button type="button" class="drop-exercise" @click="removeExercise(idx)">移除动作</button>
          </div>
        </div>
        <p v-if="item.prefillNote" class="prefill">{{ item.prefillNote }}</p>

        <table class="sets">
          <thead>
            <tr><th>#</th><th>重量</th><th>次数</th><th>完成</th><th></th></tr>
          </thead>
          <tbody>
            <tr v-for="(row, i) in item.rows" :key="row.id" class="set-row">
              <td class="idx">{{ i + 1 }}</td>
              <td><input v-model="row.weight" class="weight" inputmode="decimal" /></td>
              <td><input v-model="row.repetitions" class="reps" inputmode="numeric" /></td>
              <td>
                <input
                  v-model="row.completed"
                  class="completed"
                  type="checkbox"
                  :aria-label="`第 ${i + 1} 组完成`"
                  @change="onCompletedChange(row.completed)"
                />
              </td>
              <td><button type="button" class="remove" @click="removeRow(item, i)">删除</button></td>
            </tr>
          </tbody>
        </table>

        <div class="row-actions">
          <button type="button" class="add-row" @click="addRow(item)">加一组</button>
        </div>
      </section>

      <!-- 这条口径不写出来就没人知道：没打勾的组**不计入**本周容量 -->
      <p class="hint">打勾的组才算训练量；没打勾的是「还没做 / 还没记」。</p>

      <div class="session-fields">
        <label class="field">
          <span class="label">标题</span>
          <input v-model="title" class="title" placeholder="胸 + 三头" />
        </label>
        <label class="field">
          <span class="label">今天状态</span>
          <input v-model="perceivedState" class="state" placeholder="睡得好" />
        </label>
        <label class="field">
          <span class="label">备注</span>
          <input v-model="note" class="note" />
        </label>
      </div>

      <div class="save-row">
        <button type="button" class="primary" :disabled="saving" @click="save">
          结束训练（{{ draft.length }} 个动作）
        </button>
      </div>
    </template>

    <p v-if="saveError" class="err save-error">{{ saveError }}</p>
    <p v-if="savedSummary" class="ok">{{ savedSummary }}</p>

    <!-- P9：训练完成摘要（保存成功后显示这一场的数据；保留到下一次保存或刷新） -->
    <div v-if="lastSummary !== null" class="workout-summary" role="status" aria-label="本次训练摘要">
      <div class="ws-head">
        <span class="ws-title">本次训练</span>
        <button type="button" class="ws-close" aria-label="关闭摘要" @click="lastSummary = null">×</button>
      </div>
      <div class="ws-stats">
        <div class="ws-stat"><b>{{ lastSummary.exercises }}</b><span>动作</span></div>
        <div class="ws-stat"><b>{{ lastSummary.completedSets }}<small>/{{ lastSummary.sets }}</small></b><span>完成组 / 总组</span></div>
        <div class="ws-stat"><b>{{ lastSummary.volume }}</b><span>总吨位 kg</span></div>
      </div>
    </div>

    <!-- P9：组间休息计时器（浮在页面底部，勾选一组后出现） -->
    <div v-if="restRunning" class="rest-timer" role="timer" aria-live="polite" aria-label="组间休息倒计时">
      <div class="rt-main">
        <span class="rt-label">组间休息</span>
        <span class="rt-clock">{{ restClock(restLeft) }}</span>
      </div>
      <div class="rt-presets" role="group" aria-label="休息时长">
        <button
          v-for="sec in REST_PRESETS"
          :key="sec"
          type="button"
          class="rt-preset"
          :class="{ on: restSeconds === sec }"
          :aria-pressed="restSeconds === sec"
          @click="setRestPreset(sec)"
        >{{ sec }}s</button>
      </div>
      <div class="rt-actions">
        <button type="button" class="rt-add" @click="addRest(30)">+30 秒</button>
        <button type="button" class="rt-skip" @click="stopRest">跳过</button>
      </div>
    </div>

    <!-- 3. 历史 -->
    <SessionList :sessions="recent" :error="recentError" @select="openDetail" />

    <p v-if="detailError" class="err">{{ detailError }}</p>
    <div v-if="detail" class="detail">
      <h3>{{ detail.sessionDate }} · {{ detail.title || '（未命名）' }}</h3>
      <ul class="detail-exercises">
        <li v-for="ex in detail.exercises" :key="ex.sessionExerciseId">
          <span class="ex-name">{{ ex.nameZh || ex.nameEn }}</span>
          <span class="ex-meta">{{ ex.sets.length }} 组</span>
        </li>
      </ul>
    </div>

    <!-- 动作详情抽屉：数据由本页拉，面板只负责渲染三种状态 -->
    <ExerciseDetailPanel
      v-if="panelOpen"
      :detail="panelDetail"
      :loading="panelLoading"
      :error="panelError"
      @close="closeExerciseDetail"
    />
  </section>
</template>

<style scoped>
.page {
  margin-inline: auto; padding: var(--gap-xl); max-width: 1440px; }
h2 { font-size: 26px; margin: var(--gap-sm) 0 var(--gap-md); }
h3 { font-size: 16px; margin: var(--gap-lg) 0 var(--gap-sm); }

.picker { display: flex; gap: var(--gap-lg); flex-wrap: wrap; }
.field { display: flex; flex-direction: column; gap: var(--gap-xs); }
.label { font-size: 11px; color: var(--eyebrow); text-transform: uppercase; letter-spacing: var(--eyebrow-tracking); }

select, input {
  font: inherit;
  color: inherit;
  background: var(--panel);
  border: var(--line-width) solid var(--line);
  border-radius: var(--radius);
  padding: 5px 8px;
}

.exercises { list-style: none; margin: var(--gap-md) 0 0; padding: 0; border-top: var(--line-width) solid var(--line); }
.exercise {
  display: flex;
  justify-content: space-between;
  gap: var(--gap-md);
  width: 100%;
  text-align: left;
  background: none;
  border: none;
  border-bottom: var(--line-width) solid var(--line);
  border-radius: 0;
  padding: 7px 0;
}
.exercise:hover .ex-name { color: var(--accent); }
.exercise.picked .ex-name { color: var(--accent); font-weight: 700; }
.ex-name { font-weight: 600; }
.ex-meta { color: var(--text-dim); font-size: 12px; }

/* 一个动作一块：用户明确要求「点击动作后应该有框框框住动作名字」。
   没有边框时，多个动作的组表会连成一片，分不清哪几行属于哪个动作。 */
.draft-item {
  border: var(--line-width) solid var(--line);
  border-radius: var(--radius-sm);
  padding: var(--gap-md);
  margin-top: var(--gap-md);
  background: var(--panel);
}

.head-actions { display: flex; gap: var(--gap-sm); }

.drop-exercise {
  font-size: 11px;
  padding: 3px 10px;
  border-color: var(--danger);
  color: var(--danger);
}

.exercise-head { display: flex; align-items: center; justify-content: space-between; gap: var(--gap-md); }
.exercise-head h3 { margin-bottom: 0; }
.look-up { border-color: var(--accent); color: var(--accent); font-weight: 600; }

.prefill { color: var(--text-dim); font-size: 12px; }

.sets { border-collapse: collapse; margin-top: var(--gap-sm); }
.sets th { font-size: 11px; color: var(--eyebrow); text-transform: uppercase; letter-spacing: var(--eyebrow-tracking); text-align: left; padding-right: var(--gap-md); }
.set-row td { padding: 3px var(--gap-md) 3px 0; }
.idx { color: var(--text-dim); font-variant-numeric: tabular-nums; }
.weight, .reps { width: 80px; }
.completed { width: auto; }
.remove { padding: 2px 8px; font-size: 12px; }

.hint { color: var(--text-dim); font-size: 12px; margin: var(--gap-sm) 0 0; }
.row-actions { margin-top: var(--gap-sm); }

.session-fields { display: flex; gap: var(--gap-lg); flex-wrap: wrap; margin-top: var(--gap-lg); }
.save-row { margin-top: var(--gap-lg); }
.primary { border-color: var(--accent); color: var(--accent); font-weight: 600; }
.primary:disabled { opacity: 0.5; cursor: default; }

.detail { margin-top: var(--gap-md); }
.detail-exercises { list-style: none; margin: 0; padding: 0; }
.detail-exercises li { display: flex; justify-content: space-between; gap: var(--gap-md); padding: 5px 0; border-bottom: var(--line-width) solid var(--line); }

.err { color: var(--danger); }
.ok { color: var(--ok); }

/* ── P9：训练完成摘要 ─────────────────────────────────────────── */
.workout-summary {
  margin-top: var(--gap-md);
  padding: var(--gap-md);
  border: var(--line-width) solid var(--line);
  border-left: 3px solid var(--ok);
  border-radius: var(--radius);
  background: var(--panel);
}
.ws-head { display: flex; align-items: center; justify-content: space-between; margin-bottom: var(--gap-sm); }
.ws-title { font-size: 11px; letter-spacing: 0.08em; text-transform: uppercase; color: var(--eyebrow); font-weight: 600; }
.ws-close { border: none; background: transparent; color: var(--text-dim); font-size: 16px; line-height: 1; padding: 2px 6px; cursor: pointer; }
.ws-stats { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: var(--gap-md); }
.ws-stat { display: flex; flex-direction: column; gap: 2px; }
.ws-stat b { font-size: 24px; font-weight: 600; line-height: 1.1; font-variant-numeric: tabular-nums; }
.ws-stat small { font-size: 12px; font-weight: 400; color: var(--text-dim); }
.ws-stat span { font-size: 10px; color: var(--eyebrow); letter-spacing: 0.04em; }

/* ── P9：组间休息计时器（sticky 在视口底部，不遮挡保存按钮太久） ── */
.rest-timer {
  position: sticky;
  bottom: var(--gap-sm);
  z-index: 5;
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--gap-md);
  margin-top: var(--gap-md);
  padding: 10px var(--gap-md);
  border: var(--line-width) solid var(--line);
  border-radius: var(--radius);
  background: var(--pill);
  color: var(--pill-ink);
  box-shadow: 0 10px 28px rgba(26, 26, 26, 0.22);
}
.rt-main { display: flex; align-items: baseline; gap: var(--gap-sm); }
.rt-label { font-size: 10px; letter-spacing: 0.12em; text-transform: uppercase; color: rgba(246, 244, 239, 0.6); }
.rt-clock { font-family: var(--mono); font-size: 26px; font-weight: 600; line-height: 1; font-variant-numeric: tabular-nums; }
.rt-presets { display: flex; gap: 4px; }
.rt-preset {
  padding: 3px 9px; font-size: 11px; border-radius: 999px;
  background: transparent; color: rgba(246, 244, 239, 0.72); border: 1px solid rgba(246, 244, 239, 0.25);
}
.rt-preset.on { background: var(--accent); border-color: var(--accent); color: #fff; font-weight: 600; }
.rt-actions { display: flex; gap: var(--gap-sm); margin-left: auto; }
.rt-add { background: transparent; color: var(--pill-ink); border: 1px solid rgba(246, 244, 239, 0.35); font-size: 12px; padding: 4px 10px; }
.rt-add:hover { border-color: var(--accent); color: var(--accent); }
.rt-skip { background: var(--accent); border-color: var(--accent); color: #fff; font-size: 12px; padding: 4px 12px; font-weight: 600; }
@media (max-width: 560px) {
  .rest-timer { gap: var(--gap-sm); }
  .rt-actions { margin-left: 0; width: 100%; justify-content: flex-end; }
}
</style>
