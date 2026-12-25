<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { EMPTY_GOAL, clearGoal, getGoal, saveGoal, type DailyGoal } from '../api/goals'

/**
 * 每日营养目标编辑器（P9）。
 *
 * 放在「设置」页的「每日目标」一节里。四个输入框都可以留空（留空 = 不设这一项）；
 * 保存是整行覆盖（PUT）。校验只做「必须是 >= 0 的数字」，上限交给后端给中文原因——
 * 前端再抄一份上限只会在两处不一致时骗人。
 */
const props = defineProps<{ goal: DailyGoal | null }>()
const emit = defineEmits<{ 'saved': [goal: DailyGoal]; 'cleared': [] }>()

const kcal = ref('')
const protein = ref('')
const carb = ref('')
const fat = ref('')
const saving = ref(false)
const error = ref<string | null>(null)
const saved = ref('')

function fill(g: DailyGoal | null) {
  kcal.value = g?.kcal === null || g?.kcal === undefined ? '' : String(g.kcal)
  protein.value = g?.protein === null || g?.protein === undefined ? '' : String(g.protein)
  carb.value = g?.carb === null || g?.carb === undefined ? '' : String(g.carb)
  fat.value = g?.fat === null || g?.fat === undefined ? '' : String(g.fat)
}

watch(() => props.goal, (g) => fill(g), { immediate: true })

/** 输入框文本 → number | null；非法（负数、非数字）返回 undefined 表示错误。 */
function parse(text: string, label: string): { ok: true; value: number | null } | { ok: false; message: string } {
  const t = text.trim()
  if (t === '') return { ok: true, value: null }
  const n = Number(t)
  if (!Number.isFinite(n)) return { ok: false, message: `${label}目标要填数字（不想设就留空）` }
  if (n < 0) return { ok: false, message: `${label}目标不能为负数（不想设就留空）` }
  return { ok: true, value: n }
}

const dirty = computed(() => {
  const g = props.goal ?? EMPTY_GOAL
  const norm = (v: string) => (v.trim() === '' ? null : Number(v.trim()))
  return norm(kcal.value) !== g.kcal || norm(protein.value) !== g.protein
    || norm(carb.value) !== g.carb || norm(fat.value) !== g.fat
})

async function save() {
  error.value = null
  saved.value = ''
  const fields: Array<[string, string, string]> = [
    ['热量', kcal.value, 'kcal'], ['蛋白质', protein.value, 'protein'],
    ['碳水', carb.value, 'carb'], ['脂肪', fat.value, 'fat'],
  ]
  const out: { kcal: number | null; protein: number | null; carb: number | null; fat: number | null } = {
    kcal: null, protein: null, carb: null, fat: null,
  }
  for (const [label, text, key] of fields) {
    const r = parse(text, label)
    if (!r.ok) { error.value = r.message; return }
    out[key as keyof typeof out] = r.value
  }
  saving.value = true
  try {
    const g = await saveGoal(out)
    emit('saved', g)
    saved.value = '已保存'
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e)
  } finally {
    saving.value = false
  }
}

async function clear() {
  error.value = null
  saved.value = ''
  saving.value = true
  try {
    await clearGoal()
    fill(EMPTY_GOAL)
    emit('cleared')
    saved.value = '已清空目标'
  } catch (e) {
    error.value = e instanceof Error ? e.message : String(e)
  } finally {
    saving.value = false
  }
}

/** 给别的组件（设置页）在保存后刷新用：不依赖 props 也能重新拉一次。 */
async function reload() {
  const g = await getGoal()
  fill(g)
}

defineExpose({ reload })
</script>

<template>
  <form class="goal-form" @submit.prevent="save">
    <div class="goal-grid">
      <label class="field">
        <span class="label">热量（千卡）</span>
        <input v-model="kcal" class="goal-kcal" inputmode="decimal" placeholder="例如 2100" aria-label="每日热量目标（千卡）" />
      </label>
      <label class="field">
        <span class="label">蛋白质（克）</span>
        <input v-model="protein" class="goal-protein" inputmode="decimal" placeholder="例如 140" aria-label="每日蛋白质目标（克）" />
      </label>
      <label class="field">
        <span class="label">碳水（克）</span>
        <input v-model="carb" class="goal-carb" inputmode="decimal" placeholder="例如 240" aria-label="每日碳水目标（克）" />
      </label>
      <label class="field">
        <span class="label">脂肪（克）</span>
        <input v-model="fat" class="goal-fat" inputmode="decimal" placeholder="例如 65" aria-label="每日脂肪目标（克）" />
      </label>
    </div>
    <p class="goal-hint">留空 = 不设这一项（今天/饮食页就不画它的进度条）。目标只是参照，不是医疗建议。</p>
    <div class="goal-actions">
      <button type="submit" class="goal-save primary" :disabled="saving || !dirty">保存目标</button>
      <button type="button" class="goal-clear" :disabled="saving" @click="clear">清空目标</button>
      <span v-if="saved" class="ok" role="status">{{ saved }}</span>
      <span v-if="error" class="err" role="alert">{{ error }}</span>
    </div>
  </form>
</template>

<style scoped>
.goal-form { display: flex; flex-direction: column; gap: var(--gap-sm); }
.goal-grid { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: var(--gap-sm); }
.field { display: flex; flex-direction: column; gap: 4px; }
.label { font-size: 11px; color: var(--eyebrow); text-transform: uppercase; letter-spacing: var(--eyebrow-tracking); }
input {
  font: inherit; color: inherit; background: var(--panel);
  border: var(--line-width) solid var(--line); border-radius: var(--radius); padding: 6px 9px; width: 100%;
}
.goal-hint { margin: 0; font-size: 12px; color: var(--text-dim); }
.goal-actions { display: flex; align-items: center; gap: var(--gap-sm); flex-wrap: wrap; }
.goal-save { border-color: var(--accent); color: var(--accent); font-weight: 600; }
.goal-save:disabled { opacity: 0.5; cursor: default; }
.ok { color: var(--ok); font-size: 12px; }
.err { color: var(--danger); font-size: 12px; }
@media (max-width: 720px) {
  .goal-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
</style>
