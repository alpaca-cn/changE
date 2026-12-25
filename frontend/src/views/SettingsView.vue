<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { getAgentConfig, listModels, putAgentConfig, type AgentConfig } from '../api/agent'
import {
  backupInfo,
  createBackup,
  humanSize,
  listBackups,
  type Backup,
  type BackupInfo,
} from '../api/backup'
import { currentUser } from '../stores/session'
import GoalEditor from '../components/GoalEditor.vue'
import { getGoal, type DailyGoal } from '../api/goals'
import { LLM_PROVIDERS, providerById } from './llm-providers'

/**
 * 设置页。模型配置按角色分权：
 * - 管理员：保留完整表单（服务商预设、接口地址、模型名、拉取模型列表、API Key、保存、清除 Key）；
 * - 普通用户：只读说明（是否已配置、当前模型名；后端不会下发 baseUrl），不能改配置。
 *
 * **key 一旦写进去就再也读不回来**——后端只回 `configured / baseUrl / model`。
 * 所以这个输入框永远是空的，占位文案必须说清楚（「已保存，留空表示不改」），
 * 否则用户会以为自己的 key 丢了。
 */
const config = ref<AgentConfig | null>(null)
const loadingConfig = ref(true)
const isAdmin = computed(() => currentUser.value?.role === 'ADMIN')

// P9：每日营养目标（每个用户自己的，普通用户也可改）。放在设置页最上面一节。
const goal = ref<DailyGoal | null>(null)
const goalError = ref<string | null>(null)
const goalEditor = ref<{ reload(): Promise<void> } | null>(null)
async function loadGoal() {
  try {
    goal.value = await getGoal()
    goalError.value = null
  } catch (e) {
    goalError.value = e instanceof Error ? e.message : String(e)
  }
}
function onGoalSaved(g: DailyGoal) { goal.value = g }
function onGoalCleared() { goal.value = null; void loadGoal() }

// 服务商预设：换模型时不用自己记接口地址和型号名（各家路径都不一样）
/** 当前选中的预设 id。「自定义」时是 'custom'。 */
const providerId = ref('custom')

/** 选中一个预设：把地址与型号填进表单（仍可手动改）。 */
function applyProvider(id: string) {
  providerId.value = id
  const p = providerById(id)
  if (p === undefined) return
  baseUrl.value = p.baseUrl
  model.value = p.model
}

/** 从服务商拉回来的模型 id。拉失败时为空，界面退回到手填。 */
const availableModels = ref<string[]>([])
const modelsError = ref<string | null>(null)
const loadingModels = ref(false)

/**
 * 问服务商「你有哪些模型」。
 *
 * 这是**唯一可靠**的填型号方式：型号会下线，手打只能靠撞。
 */
async function fetchModels() {
  loadingModels.value = true
  modelsError.value = null
  try {
    availableModels.value = await listModels()
    if (availableModels.value.length === 0) {
      modelsError.value = '服务商返回了空列表，只能手动填型号'
    }
  } catch (e) {
    availableModels.value = []
    modelsError.value = e instanceof Error ? e.message : String(e)
  } finally {
    loadingModels.value = false
  }
}

/** 当前预设给的那句提示（没有预设时为空）。 */
const providerNote = computed(() => {
  const p = providerById(providerId.value)
  return p === undefined ? '' : p.note
})

/** 当前预设是不是**不支持图片**——拍照记饮食那一条会一直失败。 */
const providerLacksVision = computed(() => {
  const p = providerById(providerId.value)
  return p !== undefined && !p.vision
})

const baseUrl = ref('')
const model = ref('')
const apiKey = ref('')

const saving = ref(false)
const clearing = ref(false)
const error = ref<string | null>(null)
const saved = ref<string | null>(null)

/**
 * 只在真的填了某项时才把它放进请求体。
 *
 * 空串与「这项不动」是两件不同的事：后端把 `null` 当「不动」、把空串当「清除」。
 * 这里一律用「不放进 body」表示不动，于是用户只改模型时不会把 key 清掉。
 * 清除 key 是另一个显式动作（`clearKey()`，发 `{ apiKey: '' }`）。
 */
function payload(): { baseUrl?: string; model?: string; apiKey?: string } {
  const out: { baseUrl?: string; model?: string; apiKey?: string } = {}
  if (baseUrl.value.trim() !== '') out.baseUrl = baseUrl.value.trim()
  if (model.value.trim() !== '') out.model = model.value.trim()
  if (apiKey.value.trim() !== '') out.apiKey = apiKey.value.trim()
  return out
}

const canSave = computed(() => Object.keys(payload()).length > 0 && !saving.value && !clearing.value)

function reason(e: unknown): string {
  return e instanceof Error ? e.message : String(e)
}

async function load() {
  loadingConfig.value = true
  try {
    config.value = await getAgentConfig()
    // 普通用户的 GET config 没有 baseUrl（管理员才有）；这里用 ?? '' 兜住，避免 undefined 进输入框
    baseUrl.value = config.value.baseUrl ?? ''
    model.value = config.value.model ?? ''
    error.value = null
  } catch (e) {
    error.value = reason(e)
  } finally {
    loadingConfig.value = false
  }
}

async function save() {
  if (saving.value || clearing.value) return
  saving.value = true
  saved.value = null
  try {
    config.value = await putAgentConfig(payload())
    apiKey.value = '' // 立刻从内存里清掉——它本来也不该留在这里
    saved.value = config.value.configured
      ? '已保存，可以去对话了。'
      : '还缺一项，三项都填才能用。'
    error.value = null
  } catch (e) {
    error.value = reason(e)
  } finally {
    saving.value = false
  }
}

/**
 * 显式清除已保存的 API Key：后端把 `apiKey: ''` 当清除（与「不传 = 不动」区分）。
 * 只给管理员用；清除后 `configured` 会变回 false，需要重新填 key 才能对话。
 */
async function clearKey() {
  if (saving.value || clearing.value) return
  clearing.value = true
  saved.value = null
  error.value = null
  try {
    config.value = await putAgentConfig({ apiKey: '' })
    apiKey.value = ''
    baseUrl.value = config.value.baseUrl ?? baseUrl.value
    model.value = config.value.model ?? model.value
    saved.value = '已清除保存的 API Key。重新填写后才能继续对话。'
  } catch (e) {
    error.value = reason(e)
  } finally {
    clearing.value = false
  }
}

// ── 数据备份 ──────────────────────────────────────────────
const backups = ref<Backup[]>([])
const info = ref<BackupInfo | null>(null)
const backingUp = ref(false)
const backupError = ref<string | null>(null)
const justMade = ref<Backup | null>(null)
/** MySQL 运行时没有 SQLite 的「导出单文件」：后端 info().note 会说明改用 deploy/backup.sh。 */
const mysqlRuntime = computed(() => (info.value?.note ?? '').includes('MySQL 运行时'))

async function loadBackups() {
  try {
    backups.value = await listBackups()
    info.value = await backupInfo()
  } catch {
    // 备份列表读不到不该影响模型配置那块，安静地空着
    backups.value = []
  }
}

async function makeBackup() {
  backingUp.value = true
  backupError.value = null
  try {
    justMade.value = await createBackup()
    await loadBackups()
  } catch (e) {
    backupError.value = reason(e)
  } finally {
    backingUp.value = false
  }
}

onMounted(() => {
  void load()
  void loadBackups()
  void loadGoal()
})
</script>

<template>
  <section class="page">
    <p class="eyebrow">我的</p>
    <h2>设置</h2>

    <!-- P9：每日目标。每个用户自己的，普通用户也能改（与管理员模型配置无关）。 -->
    <section class="block goal-block">
      <h3>每日目标</h3>
      <p class="hint">
        设了之后，「今日」与「饮食记录」页会显示今天离目标还差多少。全部留空 = 不设（不画进度条）。
      </p>
      <p v-if="goalError" class="err">{{ goalError }}</p>
      <GoalEditor
        v-else
        ref="goalEditor"
        :goal="goal"
        @saved="onGoalSaved"
        @cleared="onGoalCleared"
      />
    </section>

    <section class="block">
      <h3>模型</h3>

      <!-- 管理员：完整配置表单 -->
      <template v-if="isAdmin">
        <p class="hint">
          智能体对话要用它。<b>key 只保存在服务器上</b>（<code>agent.json</code>），
          不进安装包、不写进数据库、也不会被回传到界面——保存之后这里就再也读不到它了。
        </p>

        <p v-if="config?.configured" class="ok config-status">已配置 · 模型 {{ config.model }}</p>
        <p v-else-if="config !== null" class="warn config-status">还没配置，智能体对话用不了。</p>

        <label class="field">
          <span class="label">服务商</span>
          <select
            class="provider"
            :value="providerId"
            @change="applyProvider(($event.target as HTMLSelectElement).value)"
          >
            <option v-for="p in LLM_PROVIDERS" :key="p.id" :value="p.id">{{ p.label }}</option>
          </select>
          <!-- 不支持图片的要说出来：否则用户会一直以为是自己照片的问题 -->
          <span v-if="providerNote" class="note" :class="{ bad: providerLacksVision }">
            {{ providerNote }}
          </span>
        </label>

        <label class="field">
          <span class="label">接口地址</span>
          <input
            v-model="baseUrl"
            class="base-url-input"
            type="text"
            placeholder="https://api.deepseek.com/v1"
          />
          <span class="note">要带版本号，但不要带 /chat/completions。</span>
        </label>

        <label class="field">
          <span class="label">模型名</span>
          <input
            v-model="model"
            class="model-input"
            type="text"
            placeholder="先点下面「获取可用模型」再选"
          />
        </label>

        <!--
          型号不能靠猜：服务商会下线旧型号，而手打只会得到一句 model_not_found。
          这里直接问服务商要列表，从真实存在的 id 里选。
        -->
        <div class="model-pick">
          <button
            type="button"
            class="ghost fetch-models-btn"
            :disabled="loadingModels || saving || clearing"
            @click="fetchModels"
          >
            {{ loadingModels ? '正在获取…' : '获取可用模型' }}
          </button>
          <select
            v-if="availableModels.length > 0"
            class="model-select"
            :value="model"
            aria-label="从可用模型里选择"
            @change="model = ($event.target as HTMLSelectElement).value"
          >
            <option value="">从 {{ availableModels.length }} 个模型里选一个</option>
            <option v-for="m in availableModels" :key="m" :value="m">{{ m }}</option>
          </select>
          <span v-if="modelsError" class="note bad">{{ modelsError }}</span>
        </div>

        <label class="field">
          <span class="label">API Key</span>
          <input
            v-model="apiKey"
            class="api-key-input"
            type="password"
            autocomplete="off"
            :placeholder="config?.configured ? '已保存，留空表示不改' : 'sk-…'"
          />
          <span class="note">留空 = 不改。要从零开始，把三项都填上再保存。</span>
        </label>

        <div v-if="config?.configured" class="key-actions">
          <button
            type="button"
            class="ghost clear-key-btn"
            :disabled="clearing || saving"
            title="清除已保存的 API Key；清除后智能体对话不可用"
            @click="clearKey"
          >
            {{ clearing ? '正在清除…' : '清除已保存的 Key' }}
          </button>
          <span class="note">清除后需要重新填写 API Key 才能对话。</span>
        </div>

        <p v-if="error" class="err config-error" role="alert">{{ error }}</p>
        <p v-if="saved" class="ok config-saved" role="status">{{ saved }}</p>

        <button
          type="button"
          class="primary save-config-btn"
          :disabled="!canSave"
          @click="save"
        >
          {{ saving ? '正在保存…' : '保存' }}
        </button>
      </template>

      <!-- 普通用户：只读说明（没有 baseUrl，也没有 key 输入与保存/拉模型按钮） -->
      <template v-else>
        <div class="readonly-config">
          <p class="hint">
            <b>模型由管理员统一配置。</b>
            普通用户只能查看当前状态，不能修改接口地址、模型名或 API Key。
          </p>

          <p v-if="loadingConfig && config === null" class="readonly-loading">正在读取模型配置…</p>
          <p v-else-if="error !== null" class="err config-error" role="alert">{{ error }}</p>
          <template v-else>
            <p v-if="config?.configured" class="ok config-status">
              已配置<span v-if="config.model"> · 当前模型 {{ config.model }}</span>
            </p>
            <p v-else class="warn config-status">
              还没配置，智能体对话暂时用不了。请联系管理员在设置中配置模型。
            </p>

            <dl class="readonly-list">
              <div class="readonly-row">
                <dt>当前模型</dt>
                <dd class="mono">{{ config?.model || '—' }}</dd>
              </div>
              <div v-if="config?.baseUrl" class="readonly-row">
                <dt>接口地址</dt>
                <dd class="mono">{{ config.baseUrl }}</dd>
              </div>
              <div class="readonly-row">
                <dt>API Key</dt>
                <dd>由管理员保存，不会回显到界面</dd>
              </div>
            </dl>

            <p class="readonly-note">
              如需更换模型、接口地址或 API Key，请联系管理员在设置页中调整。
              模型由管理员统一配置，修改后对所有用户生效。
            </p>
          </template>
        </div>
      </template>
    </section>

    <section class="block">
      <h3>数据备份</h3>
      <p class="hint">
        数据存在服务器上——没有云、没有同步。硬盘坏了或文件夹被删，数据就没了。
        备份是把整个库导出成一份独立文件：<b>导出来之后还要拷到别的地方</b>，留在同一块盘上不算备份。
      </p>
      <p v-if="mysqlRuntime" class="hint">
        当前是 MySQL 运行时：数据库备份由服务器上的 <code>deploy/backup.sh</code>（mysqldump，每日）完成，
        输出在 <code>deploy/backup/change-*.sql.gz</code>。下面的「立即备份」只对 SQLite 版有效。
      </p>

      <button
        type="button"
        class="primary backup-btn"
        :disabled="backingUp || mysqlRuntime"
        :title="mysqlRuntime ? 'MySQL 运行时请用 deploy/backup.sh 备份' : ''"
        @click="makeBackup"
      >
        {{ backingUp ? '正在导出…' : '立即备份' }}
      </button>

      <p v-if="backupError" class="err">{{ backupError }}</p>

      <div v-if="justMade !== null" class="made">
        <p class="ok">已导出（{{ humanSize(justMade.bytes) }}）：</p>
        <code class="path">{{ justMade.path }}</code>
        <p v-if="!justMade.inDocuments" class="warn">
          注意：没找到「文档」文件夹，备份落在了数据目录旁边。请把它拷到别处。
        </p>
      </div>

      <div v-if="backups.length > 0" class="recent">
        <p class="label">最近的备份</p>
        <ul>
          <li v-for="b in backups.slice(0, 5)" :key="b.path">
            <span class="mono">{{ humanSize(b.bytes) }}</span>
            <code>{{ b.path }}</code>
          </li>
        </ul>
      </div>

      <p v-if="info !== null" class="hint restore">{{ info.note }}</p>
    </section>
  </section>
</template>

<style scoped>
.page {
  margin-inline: auto; padding: var(--gap-xl); max-width: 960px; }
h2 { font-size: 26px; margin: var(--gap-sm) 0 var(--gap-md); }

.block { margin-top: var(--gap-lg); }
h3 { font-size: 15px; }
.hint { color: var(--text-dim); font-size: 12px; line-height: 1.7; margin: var(--gap-sm) 0 var(--gap-md); }
.hint code { font-family: var(--mono); font-size: 11px; }

.provider { font-size: 13px; }
.model-pick { display: flex; align-items: center; flex-wrap: wrap; gap: var(--gap-sm); margin: -6px 0 var(--gap-sm); }
.model-select { font-size: 12px; max-width: 320px; }
.ghost {
  font-size: 12px;
  padding: 3px 10px;
  border: 1px solid var(--line);
  border-radius: 6px;
  background: transparent;
  color: var(--text-dim);
  cursor: pointer;
}
.ghost:hover:not(:disabled) { border-color: var(--accent); color: var(--accent); }
.ghost:disabled { opacity: 0.6; cursor: wait; }
.note.bad { color: var(--danger); }

.field { display: block; margin-bottom: var(--gap-md); }
.label { display: block; font-size: 12px; color: var(--text-dim); margin-bottom: 5px; }
.note { display: block; font-size: 11px; color: var(--eyebrow); margin-top: 4px; }

input {
  width: 100%;
  font: inherit;
  padding: 8px 10px;
  color: var(--text);
  background: var(--panel);
  border: var(--line-width) solid var(--line);
  border-radius: var(--radius-sm);
}
input:focus { outline: none; border-color: var(--accent); }
select {
  font: inherit;
  color: var(--text);
  background: var(--panel);
  border: var(--line-width) solid var(--line);
  border-radius: var(--radius-sm);
  padding: 7px 9px;
}
select:focus { outline: none; border-color: var(--accent); }

.primary { border-color: var(--accent); color: var(--accent); font-weight: 600; }
.primary:hover:not(:disabled) { background: var(--accent-soft); }
.primary:disabled { border-color: var(--line); color: var(--text-dim); background: transparent; cursor: not-allowed; }

.key-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--gap-sm);
  margin: 0 0 var(--gap-md);
}
.key-actions .note { margin-top: 0; }
.clear-key-btn { color: var(--danger); border-color: var(--line); }
.clear-key-btn:hover:not(:disabled) { border-color: var(--danger); color: var(--danger); }

.ok { color: var(--ok); font-size: 12px; }
.warn { color: var(--warn); font-size: 12px; }
.err { color: var(--danger); font-size: 12px; }
.config-status { margin: var(--gap-sm) 0; }
.config-error { margin: var(--gap-sm) 0; word-break: break-word; }
.config-saved { margin: var(--gap-sm) 0; }

/* 普通用户只读说明 */
.readonly-config {
  padding: var(--gap-md) 18px;
  border: var(--line-width) solid var(--line);
  border-radius: var(--radius);
  background: var(--panel);
}
.readonly-config .hint { margin: 0 0 var(--gap-md); }
.readonly-loading { margin: 0; color: var(--text-dim); font-size: 12px; }
.readonly-list {
  margin: 0 0 var(--gap-sm);
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.readonly-row {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 4px 14px;
  padding: 6px 0;
  border-bottom: var(--line-width) solid var(--line-soft);
  font-size: 12px;
}
.readonly-row dt { flex: none; min-width: 64px; color: var(--eyebrow); font-size: 11px; }
.readonly-row dd { margin: 0; color: var(--text); word-break: break-all; }
.readonly-note {
  margin: var(--gap-sm) 0 0;
  color: var(--eyebrow);
  font-size: 11px;
  line-height: 1.75;
}

.made { margin-top: var(--gap-md); }
.path {
  display: block;
  font-family: var(--mono);
  font-size: 11px;
  color: var(--text);
  background: var(--bg);
  border: var(--line-width) solid var(--line);
  border-radius: var(--radius-sm);
  padding: 6px 8px;
  margin-top: 4px;
  word-break: break-all;
}
.recent { margin-top: var(--gap-md); }
.recent ul { list-style: none; margin: 4px 0 0; padding: 0; }
.recent li {
  display: flex;
  gap: var(--gap-sm);
  align-items: baseline;
  padding: 5px 0;
  border-bottom: var(--line-width) solid var(--line);
  font-size: 11px;
}
.recent li code { font-family: var(--mono); color: var(--text-dim); word-break: break-all; }
.restore { margin-top: var(--gap-md); }
.mono { font-family: var(--mono); font-variant-numeric: tabular-nums; }
</style>
