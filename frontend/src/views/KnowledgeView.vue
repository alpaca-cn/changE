<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import {
  KB_ALLOWED_EXTENSIONS,
  KB_MAX_FILE_BYTES,
  KbChunkUploadError,
  createLibrary,
  deleteDocument,
  humanFileSize,
  listDocuments,
  listLibraries,
  searchKnowledge,
  uploadDocument,
  validateKbFile,
  type CreateLibraryInput,
  type KbDocument,
  type KbDocumentStatus,
  type KbLibrary,
  type KbVisibility,
  type SearchResult,
} from '../api/knowledge'

/**
 * 知识库页：选库 / 新建 / 分片上传 / 文档轮询 / 删除 / 检索预览。
 *
 * 几个不显眼但容易做错的点：
 *
 * 1. **轮询只在「当前页还有 UPLOADING / PROCESSING 文档」时跑**，每 1.8 秒一次，
 *    用递归 `setTimeout` 而不是 `setInterval`：上一次请求没回来就不派下一次，
 *    不会在慢网下堆出一串重复请求。切换知识库、卸载页面、列表里没有处理中的文档
 *    都会把定时器清掉；处理结束时顺手刷新一次知识库统计（就绪/失败数变了）。
 * 2. **切库 / 卸载时旧请求的响应必须丢掉**：`libraryEpoch` 是请求世代号，响应回来
 *    先比对世代，不一致就不写状态——否则切到库 B 后，库 A 迟到的轮询响应会把
 *    文档列表覆盖回去。文档请求与检索请求各有自己的序号，处理同一类竞态。
 * 3. **上传结束后不假设 complete 的 status 一定是 PROCESSING**：后端合并失败会直接
 *    回 202 + FAILED（错误信息在文档列表里）。所以以「文档列表里还有没有处理中的」
 *    为准决定是否继续轮询，并单独提示 FAILED。
 * 4. **删除用行内二次确认而不是 `window.confirm`**：原生弹窗在测试里要打桩、
 *    在视觉上也和这套界面不搭。第一次点「删除」变成「确认删除？[删除][取消]」，
 *    出错（比如公共库文档只有管理员能删，后端 403）把后端 `{error}` 原样显示。
 * 5. **上传校验在发请求之前**：类型 / 20 MB 上限 / 空文件都在前端先拦一道，
 *    但后端仍会再校验（前端校验不是安全边界）。
 */

/** 轮询间隔，落在任务要求的 1.5–2s 内。 */
const POLL_MS = 1800
const POLL_SECONDS = POLL_MS / 1000

/** 文档列表每页条数，与 `GET .../documents?page=1&size=20` 的契约一致。 */
const PAGE_SIZE = 20

const TOP_K_OPTIONS = [3, 5, 10] as const

/** `<input accept>` 从允许扩展名派生，避免提示与校验两处清单漂移。 */
const ACCEPT = KB_ALLOWED_EXTENSIONS.map((ext) => `.${ext}`).join(',')
const MAX_MB = KB_MAX_FILE_BYTES / (1024 * 1024)

const STATUS_LABELS: Record<KbDocumentStatus, string> = {
  UPLOADING: '上传中',
  PROCESSING: '处理中',
  READY: '已就绪',
  FAILED: '失败',
}

type SearchScope = 'library' | 'all'

function reason(e: unknown): string {
  return e instanceof Error ? e.message : String(e)
}

function isPendingStatus(status: string): boolean {
  return status === 'UPLOADING' || status === 'PROCESSING'
}

function hasPending(list: KbDocument[]): boolean {
  return list.some((d) => isPendingStatus(d.status))
}

function statusLabel(status: string): string {
  return (STATUS_LABELS as Record<string, string>)[status] ?? status
}

function statusClass(status: string): string {
  return `status-${status.toLowerCase()}`
}

function visibilityLabel(visibility: string): string {
  if (visibility === 'PUBLIC') return '公共'
  if (visibility === 'PRIVATE') return '私有'
  return visibility
}

function visibilityClass(visibility: string): string {
  return visibility === 'PUBLIC' ? 'vis-public' : 'vis-private'
}

/** 后端时间形如 `2026-12-11T15:00:00`；列表里只显示到分钟。 */
function formatTime(iso: string): string {
  if (typeof iso !== 'string' || iso === '') return '—'
  return iso.replace('T', ' ').slice(0, 16)
}

/** RRF 分数很小（示例 0.0328），固定四位小数才看得清差别。 */
function formatScore(score: number): string {
  return Number.isFinite(score) ? score.toFixed(4) : '—'
}

// ── 知识库列表 ─────────────────────────────────────────────
const libraries = ref<KbLibrary[]>([])
const librariesLoading = ref(true)
const librariesError = ref<string | null>(null)

const selectedId = ref<number | null>(null)
const selected = computed(
  () => libraries.value.find((l) => l.id === selectedId.value) ?? null,
)

// ── 当前库的文档 ───────────────────────────────────────────
const documents = ref<KbDocument[]>([])
const docsTotal = ref(0)
const docPage = ref(1)
const docsLoading = ref(false)
const docsError = ref<string | null>(null)
/** 删除等动作的失败原因。与列表加载失败分开放，否则一条错误会同时出现在两处。 */
const actionError = ref<string | null>(null)
const pageCount = computed(() => Math.max(1, Math.ceil(docsTotal.value / PAGE_SIZE)))

// ── 新建知识库 ─────────────────────────────────────────────
const newName = ref('')
const newVisibility = ref<KbVisibility>('PRIVATE')
const newDescription = ref('')
const creating = ref(false)
const createError = ref<string | null>(null)

// ── 上传 ───────────────────────────────────────────────────
const fileInput = ref<HTMLInputElement | null>(null)
const uploading = ref(false)
const progress = ref(0)
const uploadName = ref('')
const uploadDone = ref(0)
const uploadTotal = ref(0)
const uploadError = ref<string | null>(null)
const uploadNotice = ref<string | null>(null)

const uploadStageText = computed(() => {
  if (!uploading.value) return ''
  if (uploadTotal.value === 0) return '正在准备上传…'
  if (uploadDone.value >= uploadTotal.value) return '分片已传完，正在提交处理…'
  return `已上传 ${uploadDone.value} / ${uploadTotal.value} 片 · 最多 3 片并发`
})

// ── 删除（行内二次确认）────────────────────────────────────
const confirmingId = ref<number | null>(null)
const deletingId = ref<number | null>(null)

// ── 检索预览 ───────────────────────────────────────────────
const searchQuery = ref('')
const searchTopK = ref(5)
const searchScope = ref<SearchScope>('library')
const searching = ref(false)
const searchError = ref<string | null>(null)
const searchResult = ref<SearchResult | null>(null)

// ── 轮询与请求世代 ─────────────────────────────────────────
let pollTimer: number | null = null
const polling = ref(false)
/** 上一次轮询时列表里还有处理中的文档——用于判断「刚处理完」并刷新库统计。 */
let pollingWasPending = false
let libraryEpoch = 0
let docsSeq = 0
let searchSeq = 0

const placeholderTitle = computed(() => {
  if (librariesLoading.value) return '正在加载知识库…'
  if (librariesError.value !== null) return '知识库列表没有加载出来'
  if (libraries.value.length === 0) return '还没有知识库'
  return '先选一个知识库'
})

const placeholderHint = computed(() => {
  if (librariesLoading.value) return '稍等片刻，正在读取你的公共库与私有库。'
  if (librariesError.value !== null) return '看左侧的错误提示，点「重试」再拉一次。'
  if (libraries.value.length === 0) {
    return '在左侧填个名字新建一个，比如「我的训练笔记」或「体检报告」。建好之后就能上传文档、试检索。'
  }
  return '在左侧选择已有知识库，或新建一个自己的知识库。上传文档并处理完成后，就可以在这里检索，智能体对话也会用上它。'
})

// ── 轮询 ───────────────────────────────────────────────────

function stopPolling() {
  if (pollTimer !== null) {
    window.clearTimeout(pollTimer)
    pollTimer = null
  }
  polling.value = false
}

function schedulePoll() {
  stopPolling()
  if (selectedId.value === null) return
  polling.value = true
  pollTimer = window.setTimeout(() => {
    pollTimer = null
    void pollDocuments()
  }, POLL_MS)
}

/**
 * 根据当前文档列表决定继续轮询还是停下。
 * 刚从「有处理中」变成「全部结束」时刷新一次库统计（docReady / docFailed 变了）。
 */
function syncPolling() {
  if (hasPending(documents.value)) {
    pollingWasPending = true
    schedulePoll()
    return
  }
  stopPolling()
  if (pollingWasPending) {
    pollingWasPending = false
    void refreshLibraryStats()
  }
}

async function pollDocuments() {
  const libraryId = selectedId.value
  if (libraryId === null) return
  const epoch = libraryEpoch
  // 静默刷新当前页：不显示整块 loading，成功后由 loadDocumentsFor 里的 syncPolling 决定下一步。
  await loadDocumentsFor(libraryId, epoch, docPage.value, { silent: true })
}

// ── 知识库列表加载 / 统计刷新 ──────────────────────────────

async function fetchLibraries(): Promise<KbLibrary[]> {
  const list = await listLibraries()
  if (!Array.isArray(list)) {
    throw new Error('后端返回的知识库列表格式不对（期望数组）。')
  }
  return list
}

/** 只刷新列表与统计，不动当前选中的库与文档（删除后、轮询结束后、上传完成后用）。 */
async function refreshLibraryStats(): Promise<void> {
  try {
    const list = await fetchLibraries()
    libraries.value = list
    librariesError.value = null
    // 当前选中的库被删了 / 不再可见：回退到第一项，别让右侧停在一个已不存在的库上。
    if (selectedId.value !== null && !list.some((l) => l.id === selectedId.value)) {
      if (list.length > 0) {
        await selectLibrary(list[0].id)
      } else {
        resetSelection()
      }
    }
  } catch (e) {
    librariesError.value = reason(e)
  }
}

function resetSelection() {
  libraryEpoch += 1
  docsSeq += 1
  stopPolling()
  pollingWasPending = false
  selectedId.value = null
  documents.value = []
  docsTotal.value = 0
  docPage.value = 1
  docsLoading.value = false
  docsError.value = null
  actionError.value = null
  confirmingId.value = null
  deletingId.value = null
  clearSearch()
}

async function loadLibraries(): Promise<void> {
  librariesLoading.value = true
  librariesError.value = null
  try {
    const list = await fetchLibraries()
    libraries.value = list
    // 当前选中的库还在就保留（统计已刷新）；否则选第一项或清空。
    if (selectedId.value !== null && list.some((l) => l.id === selectedId.value)) {
      return
    }
    if (list.length > 0) {
      await selectLibrary(list[0].id)
    } else {
      resetSelection()
    }
  } catch (e) {
    librariesError.value = reason(e)
  } finally {
    librariesLoading.value = false
  }
}

// ── 当前库 / 文档加载 ──────────────────────────────────────

function clearSearch() {
  searchSeq += 1
  searching.value = false
  searchError.value = null
  searchResult.value = null
}

async function selectLibrary(id: number) {
  // 上传中切库会让进度条与「正在传哪个库」对不上；按钮已禁用，这里再兜一层。
  if (uploading.value) return
  const same = selectedId.value === id
  const epoch = ++libraryEpoch
  stopPolling()
  pollingWasPending = false
  selectedId.value = id
  docsSeq += 1
  actionError.value = null
  confirmingId.value = null
  deletingId.value = null
  docsError.value = null
  if (!same) {
    documents.value = []
    docsTotal.value = 0
    docPage.value = 1
    uploadError.value = null
    uploadNotice.value = null
    clearSearch()
  }
  await loadDocumentsFor(id, epoch, same ? docPage.value : 1)
}

/**
 * 拉取某一页文档。
 *
 * `silent` 用于轮询：不显示 loading、不把已有列表清空，失败时也照样把错误显示出来并停止轮询
 * （轮询坏了不该静默重试到天荒地老，让用户看到原因、点「重试」更诚实）。
 */
async function loadDocumentsFor(
  libraryId: number,
  epoch: number,
  page: number,
  opts: { silent?: boolean } = {},
): Promise<void> {
  const seq = ++docsSeq
  if (!opts.silent) {
    docsLoading.value = true
    docsError.value = null
  }
  try {
    const res = await listDocuments(libraryId, page, PAGE_SIZE)
    if (epoch !== libraryEpoch || seq !== docsSeq) return
    if (!Array.isArray(res?.items)) {
      throw new Error('后端返回的文档列表格式不对（期望 { items: [...] }）。')
    }
    documents.value = res.items
    docsTotal.value = typeof res.total === 'number' ? res.total : res.items.length
    docPage.value = page
    docsError.value = null
    syncPolling()
  } catch (e) {
    if (epoch !== libraryEpoch || seq !== docsSeq) return
    docsError.value = reason(e)
    pollingWasPending = false
    stopPolling()
  } finally {
    if (epoch === libraryEpoch && seq === docsSeq && !opts.silent) {
      docsLoading.value = false
    }
  }
}

function reloadDocuments() {
  const libraryId = selectedId.value
  if (libraryId === null) return
  void loadDocumentsFor(libraryId, libraryEpoch, docPage.value)
}

function goToPage(page: number) {
  const libraryId = selectedId.value
  if (libraryId === null) return
  if (page < 1 || page > pageCount.value || page === docPage.value) return
  void loadDocumentsFor(libraryId, libraryEpoch, page)
}

// ── 新建知识库 ─────────────────────────────────────────────

async function createNewLibrary() {
  if (creating.value || uploading.value) return
  const name = newName.value.trim()
  if (name === '') {
    createError.value = '知识库名称不能为空。'
    return
  }
  const description = newDescription.value.trim()
  createError.value = null
  creating.value = true
  try {
    const input: CreateLibraryInput = { name, visibility: newVisibility.value }
    if (description !== '') input.description = description
    const created = await createLibrary(input)
    if (typeof created?.id !== 'number') {
      throw new Error('后端返回的新建结果格式不对（缺少 id）。')
    }

    // 先把新库并进列表：即使随后的统计刷新失败，用户也能立刻看到它并开始上传。
    const optimistic: KbLibrary = {
      id: created.id,
      name: created.name,
      visibility: created.visibility,
      description: description === '' ? null : description,
      docCount: created.docCount ?? 0,
      docReady: 0,
      docFailed: 0,
    }
    libraries.value = [...libraries.value.filter((l) => l.id !== created.id), optimistic]
    newName.value = ''
    newDescription.value = ''
    newVisibility.value = 'PRIVATE'
    await refreshLibraryStats()
    // 建完立刻选中：下一步一定是上传，不该再让用户去列表里找一遍。
    await selectLibrary(created.id)
  } catch (e) {
    // **表单不清空**：服务端拒绝（比如普通用户建公共库 403）时把用户填的丢掉最气人。
    createError.value = reason(e)
  } finally {
    creating.value = false
  }
}

// ── 上传 ───────────────────────────────────────────────────

async function onFilePicked(ev: Event) {
  const input = ev.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = '' // 清掉，允许连续选同一个文件
  if (file === undefined) return
  await startUpload(file)
}

async function startUpload(file: File) {
  if (uploading.value) return
  const libraryId = selectedId.value
  if (libraryId === null) {
    uploadError.value = '先选择一个知识库，再上传文件。'
    uploadNotice.value = null
    return
  }
  const problem = validateKbFile(file)
  if (problem !== null) {
    uploadError.value = problem
    uploadNotice.value = null
    return
  }

  uploadError.value = null
  uploadNotice.value = null
  uploading.value = true
  progress.value = 0
  uploadName.value = file.name
  uploadDone.value = 0
  uploadTotal.value = 0
  const epoch = libraryEpoch
  const name = file.name

  try {
    const result = await uploadDocument(libraryId, file, {
      onProgress: (p) => {
        if (epoch !== libraryEpoch) return
        uploadDone.value = p.done
        uploadTotal.value = p.total
        progress.value = p.percent
      },
    })
    // 上传期间页面被卸载：不再写界面状态。
    if (epoch !== libraryEpoch) return

    if (result.status === 'FAILED') {
      // complete 可能直接回 FAILED（合并失败 / 处理队列不可用等），错误在文档列表里；
      // 别把它当成功，也别替后端猜具体原因。
      uploadError.value = `「${name}」已上传，但后端处理失败，原因见下方文档列表。`
    } else if (result.status === 'READY') {
      uploadNotice.value = `「${name}」已上传并处理完成。`
    } else {
      uploadNotice.value = `「${name}」已上传，正在后台处理，文档列表会自动刷新。`
    }

    // 完成后刷新列表与统计；新文档通常在第一页，回到第 1 页显示。
    await loadDocumentsFor(libraryId, epoch, 1)
    if (epoch !== libraryEpoch) return
    const settled = result.status === 'READY' || result.status === 'FAILED'
    if (!settled || hasPending(documents.value)) {
      // 不假设 complete 的 status 一定是 PROCESSING；列表里还有处理中的就继续轮询。
      // 即使这次刷新暂时没带上新文档，也先排一次轮询兜底（poll 会重新判断）。
      pollingWasPending = true
      schedulePoll()
    } else {
      syncPolling()
    }
    void refreshLibraryStats()
  } catch (e) {
    if (epoch !== libraryEpoch) return
    const cleanup = e instanceof KbChunkUploadError ? e : null
    // 失败时后端可能已经留下一条记录（init 时插入的 UPLOADING；分片失败时 uploadDocument
    // 已 best-effort 调过 complete，它可能是 FAILED，也可能其实已完整到达变成 PROCESSING/READY）。
    // 刷新一次列表，把这条记录的真实状态摆出来：失败可删、成功/处理中则按列表状态展示。
    await loadDocumentsFor(libraryId, epoch, 1)
    if (epoch !== libraryEpoch) return
    const cleanupId = cleanup?.cleanupDocumentId ?? null
    const record =
      cleanupId !== null ? documents.value.find((d) => d.id === cleanupId) ?? null : null
    const state = record?.status ?? cleanup?.cleanupStatus ?? null
    if (state === 'PROCESSING' || state === 'READY') {
      // 分片报错，但文件其实已完整到达后端：以列表状态为准，不再显示红色失败。
      uploadError.value = null
      uploadNotice.value = `「${name}」上传时出现错误（${reason(e)}），但文档已完整到达后端，当前状态：${statusLabel(state)}。以文档列表为准。`
    } else if (state === 'FAILED') {
      uploadError.value = `上传失败：${reason(e)}（这条记录已标记为失败，可在列表中删除）`
    } else {
      uploadNotice.value = null
      uploadError.value = `上传失败：${reason(e)}`
    }
    // 列表刷新失败（docsError）时没排上轮询：仍处在处理中/上传中就让轮询兜底重试。
    if ((state === 'PROCESSING' || state === 'UPLOADING') && !polling.value) {
      pollingWasPending = true
      schedulePoll()
    }
    void refreshLibraryStats()
  } finally {
    if (epoch === libraryEpoch) {
      uploading.value = false
      uploadName.value = ''
    }
  }
}

// ── 删除 ───────────────────────────────────────────────────

function askDelete(id: number) {
  if (deletingId.value !== null) return
  confirmingId.value = id
  actionError.value = null
}

function cancelDelete() {
  if (deletingId.value !== null) return
  confirmingId.value = null
}

async function confirmDelete(doc: KbDocument) {
  if (deletingId.value !== null) return
  const libraryId = selectedId.value
  if (libraryId === null) return
  const epoch = libraryEpoch
  const page = docPage.value
  deletingId.value = doc.id
  actionError.value = null
  try {
    await deleteDocument(doc.id)
    if (epoch !== libraryEpoch) return
    confirmingId.value = null
    // 命中的片段可能指向刚删掉的文档，旧结果不能再留在屏幕上。
    clearSearch()
    // 删的是当前页最后一条且不在第一页：退回上一页，别停在空页上。
    const nextPage = documents.value.length === 1 && page > 1 ? page - 1 : page
    await loadDocumentsFor(libraryId, epoch, nextPage)
    if (epoch === libraryEpoch) void refreshLibraryStats()
  } catch (e) {
    if (epoch === libraryEpoch) actionError.value = reason(e)
  } finally {
    if (epoch === libraryEpoch) deletingId.value = null
  }
}

// ── 检索 ───────────────────────────────────────────────────

async function runSearch() {
  if (searching.value) return
  const q = searchQuery.value.trim()
  if (q === '') {
    searchError.value = '先输入要检索的问题。'
    searchResult.value = null
    return
  }
  const libraryId = selectedId.value
  if (libraryId === null) {
    searchError.value = '先选择一个知识库。'
    return
  }
  const scope = searchScope.value
  const topK = searchTopK.value
  const seq = ++searchSeq
  searching.value = true
  searchError.value = null
  searchResult.value = null
  try {
    const res = await searchKnowledge({
      q,
      topK,
      ...(scope === 'library' ? { libraryId } : {}),
    })
    if (seq !== searchSeq) return
    if (!Array.isArray(res?.hits)) {
      throw new Error('后端返回的检索结果格式不对（期望 { hits: [...] }）。')
    }
    searchResult.value = {
      ...res,
      query: typeof res.query === 'string' && res.query !== '' ? res.query : q,
      took: typeof res.took === 'number' ? res.took : 0,
    }
  } catch (e) {
    if (seq !== searchSeq) return
    searchError.value = reason(e)
  } finally {
    if (seq === searchSeq) searching.value = false
  }
}

onMounted(() => {
  void loadLibraries()
})

onUnmounted(() => {
  // 卸载 = 让所有在途响应失效，并停掉轮询定时器（不然后台还会每 1.8 秒打一次接口）。
  libraryEpoch += 1
  docsSeq += 1
  stopPolling()
  clearSearch()
})
</script>

<template>
  <section class="page">
    <header class="page-head">
      <div>
        <p class="eyebrow">助手</p>
        <h2>知识库</h2>
      </div>
      <p class="lead">
        把体检报告、训练笔记或食物照片传进来。处理完成后可以在这里试检索，智能体对话也会用上它。
        公共库所有人可见，私有库只有你自己能看到。
      </p>
    </header>

    <div class="layout">
      <!-- 左：知识库列表 + 新建 -->
      <aside class="rail">
        <section class="rail-card glass">
          <div class="rail-head">
            <p class="eyebrow">知识库</p>
            <span class="count mono">{{ libraries.length }}</span>
          </div>

          <p v-if="librariesError" class="err libs-error">
            {{ librariesError }}
            <button
              type="button"
              class="retry-link"
              :disabled="librariesLoading"
              @click="loadLibraries"
            >
              {{ librariesLoading ? '重试中…' : '重试' }}
            </button>
          </p>

          <p v-if="librariesLoading && libraries.length === 0" class="rail-note">正在加载知识库…</p>
          <p v-else-if="libraries.length === 0 && !librariesError" class="rail-note">
            还没有知识库。在下面填个名字新建一个。
          </p>

          <ul v-if="libraries.length > 0" class="lib-list">
            <li v-for="lib in libraries" :key="lib.id">
              <button
                type="button"
                class="lib"
                :class="{ active: lib.id === selectedId }"
                :disabled="uploading"
                :aria-pressed="lib.id === selectedId"
                @click="selectLibrary(lib.id)"
              >
                <span class="lib-top">
                  <span class="lib-name">{{ lib.name }}</span>
                  <span class="vis-badge" :class="visibilityClass(lib.visibility)">
                    {{ visibilityLabel(lib.visibility) }}
                  </span>
                </span>
                <span class="lib-stats">
                  <span>{{ lib.docCount }} 个文档</span>
                  <span class="stat-ready">就绪 {{ lib.docReady }}</span>
                  <span :class="{ 'stat-failed': lib.docFailed > 0 }">失败 {{ lib.docFailed }}</span>
                </span>
                <span v-if="lib.description" class="lib-desc">{{ lib.description }}</span>
              </button>
            </li>
          </ul>
        </section>

        <section class="rail-card glass new-lib">
          <p class="eyebrow">新建知识库</p>
          <form class="new-lib-form" @submit.prevent="createNewLibrary">
            <label class="form-field">
              <span class="form-label">名称</span>
              <input
                v-model="newName"
                class="new-name"
                type="text"
                maxlength="60"
                placeholder="例如：我的训练笔记"
                :disabled="creating"
              />
            </label>
            <label class="form-field">
              <span class="form-label">可见性</span>
              <select v-model="newVisibility" class="new-visibility" :disabled="creating">
                <option value="PRIVATE">私有（只有自己可见）</option>
                <option value="PUBLIC">公共（仅管理员可建）</option>
              </select>
            </label>
            <label class="form-field">
              <span class="form-label">描述（可选）</span>
              <input
                v-model="newDescription"
                class="new-description"
                type="text"
                maxlength="120"
                placeholder="这份资料大概是什么"
                :disabled="creating"
              />
            </label>
            <p class="form-note">
              公共库所有人可检索；普通用户选公共会被服务端拒绝，原因显示在下面。
            </p>
            <p v-if="createError" class="err create-error">{{ createError }}</p>
            <button
              type="submit"
              class="primary create-btn"
              :disabled="creating || uploading"
            >
              {{ creating ? '正在创建…' : '新建知识库' }}
            </button>
          </form>
        </section>
      </aside>

      <!-- 右：当前知识库 -->
      <div class="content">
        <div v-if="selected === null" class="placeholder glass">
          <p class="eyebrow">开始使用</p>
          <p class="ph-title">{{ placeholderTitle }}</p>
          <p class="hint">{{ placeholderHint }}</p>
        </div>

        <template v-else>
          <header class="lib-head glass">
            <div class="lib-title-row">
              <h3>{{ selected.name }}</h3>
              <span class="vis-badge" :class="visibilityClass(selected.visibility)">
                {{ visibilityLabel(selected.visibility) }}
              </span>
            </div>
            <p v-if="selected.description" class="lib-desc">{{ selected.description }}</p>
            <p class="lib-meta">
              <span>{{ selected.docCount }} 个文档</span>
              <span class="stat-ready">就绪 {{ selected.docReady }}</span>
              <span :class="{ 'stat-failed': selected.docFailed > 0 }">
                失败 {{ selected.docFailed }}
              </span>
            </p>
          </header>

          <!-- 上传 -->
          <section class="card upload-card glass">
            <div class="card-head">
              <div class="card-head-text">
                <p class="eyebrow">上传文档</p>
                <p class="hint">
                  支持 JPG / JPEG / PNG / WebP / PDF / DOCX / TXT，单个文件不超过 {{ MAX_MB }} MB。
                  分片直传对象存储，不经过应用服务器。
                </p>
              </div>
              <button
                type="button"
                class="primary upload-btn"
                :disabled="uploading"
                @click="fileInput?.click()"
              >
                {{ uploading ? '正在上传…' : '选择文件' }}
              </button>
              <input
                ref="fileInput"
                class="file-input"
                type="file"
                :accept="ACCEPT"
                :disabled="uploading"
                @change="onFilePicked"
              />
            </div>

            <div v-if="uploading" class="upload-progress">
              <div class="up-head">
                <span class="up-name">{{ uploadName }}</span>
                <span class="up-pct mono">{{ progress }}%</span>
              </div>
              <div
                class="progress-track"
                role="progressbar"
                aria-label="上传进度"
                aria-valuemin="0"
                aria-valuemax="100"
                :aria-valuenow="progress"
              >
                <div class="progress-bar" :style="{ width: `${progress}%` }" />
              </div>
              <p class="up-stage">{{ uploadStageText }}</p>
            </div>

            <p v-if="uploadError" class="err upload-error">{{ uploadError }}</p>
            <p v-if="uploadNotice" class="ok upload-notice">{{ uploadNotice }}</p>
          </section>

          <!-- 文档列表 -->
          <section class="card docs-card glass">
            <div class="docs-head">
              <div class="docs-head-text">
                <div class="docs-title">
                  <p class="eyebrow">文档</p>
                  <span class="docs-count">共 {{ docsTotal }} 个</span>
                  <span v-if="polling" class="polling">
                    <i class="dot" aria-hidden="true" />自动刷新中
                  </span>
                </div>
                <p class="hint">
                  处理中的文档每 {{ POLL_SECONDS }} 秒自动刷新；离开页面或切换知识库即停止。
                </p>
              </div>
              <button
                type="button"
                class="ghost refresh-btn"
                :disabled="docsLoading"
                @click="reloadDocuments"
              >
                {{ docsLoading ? '刷新中…' : '刷新' }}
              </button>
            </div>

            <p v-if="docsError" class="err docs-error">
              {{ docsError }}
              <button type="button" class="retry-link docs-retry" @click="reloadDocuments">
                重试
              </button>
            </p>
            <p v-if="actionError" class="err action-error">{{ actionError }}</p>

            <p v-if="docsLoading && documents.length === 0" class="docs-loading">正在加载文档…</p>
            <p v-else-if="documents.length === 0 && !docsError" class="docs-empty">
              这个知识库还没有文档。点上面的「选择文件」上传第一份；上传完成后会在这里显示解析状态。
            </p>

            <div v-if="documents.length > 0" class="table-wrap">
              <table class="docs-table">
                <thead>
                  <tr>
                    <th>文件</th>
                    <th>状态</th>
                    <th>分片</th>
                    <th>上传时间</th>
                    <th>操作</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="doc in documents" :key="doc.id" class="doc-row">
                    <td class="doc-file">
                      <span class="doc-name">{{ doc.fileName }}</span>
                      <span class="doc-meta">
                        {{ humanFileSize(doc.fileSize) }} · {{ doc.contentType }}
                      </span>
                    </td>
                    <td class="doc-status">
                      <span class="status" :class="statusClass(doc.status)">
                        {{ statusLabel(doc.status) }}
                      </span>
                      <span v-if="doc.error" class="doc-error">{{ doc.error }}</span>
                    </td>
                    <td class="doc-chunks mono">{{ doc.chunkCount }}</td>
                    <td class="doc-time mono">{{ formatTime(doc.createdAt) }}</td>
                    <td class="doc-ops">
                      <template v-if="confirmingId === doc.id">
                        <span class="confirm-q">确认删除？</span>
                        <button
                          type="button"
                          class="confirm-delete"
                          :disabled="deletingId === doc.id"
                          @click="confirmDelete(doc)"
                        >
                          {{ deletingId === doc.id ? '删除中…' : '删除' }}
                        </button>
                        <button
                          type="button"
                          class="cancel-delete"
                          :disabled="deletingId === doc.id"
                          @click="cancelDelete"
                        >
                          取消
                        </button>
                      </template>
                      <button
                        v-else
                        type="button"
                        class="doc-delete"
                        :disabled="deletingId !== null"
                        @click="askDelete(doc.id)"
                      >
                        删除
                      </button>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>

            <div v-if="pageCount > 1" class="pager">
              <button
                type="button"
                class="ghost pager-prev"
                :disabled="docPage <= 1 || docsLoading"
                @click="goToPage(docPage - 1)"
              >
                上一页
              </button>
              <span class="pager-info mono">第 {{ docPage }} / {{ pageCount }} 页</span>
              <button
                type="button"
                class="ghost pager-next"
                :disabled="docPage >= pageCount || docsLoading"
                @click="goToPage(docPage + 1)"
              >
                下一页
              </button>
            </div>
          </section>

          <!-- 检索预览 -->
          <section class="card search-card glass">
            <div class="card-head">
              <div class="card-head-text">
                <p class="eyebrow">检索预览</p>
                <p class="hint">
                  不接大模型，直接看召回片段与排名，用来确认上传的内容真的能被搜到。
                </p>
              </div>
            </div>

            <form class="search-form" @submit.prevent="runSearch">
              <input
                v-model="searchQuery"
                class="search-q"
                type="search"
                placeholder="输入一个问题，例如：深蹲膝盖疼怎么办"
                aria-label="检索问题"
                :disabled="searching"
              />
              <select
                v-model="searchScope"
                class="search-scope"
                aria-label="检索范围"
                :disabled="searching"
              >
                <option value="library">当前知识库</option>
                <option value="all">全部知识库</option>
              </select>
              <select
                v-model.number="searchTopK"
                class="search-topk"
                aria-label="返回条数"
                :disabled="searching"
              >
                <option v-for="k in TOP_K_OPTIONS" :key="k" :value="k">Top {{ k }}</option>
              </select>
              <button type="submit" class="primary search-btn" :disabled="searching">
                {{ searching ? '检索中…' : '检索' }}
              </button>
            </form>

            <p v-if="searchError" class="err search-error">{{ searchError }}</p>

            <template v-else-if="searchResult !== null">
              <p class="search-summary">
                <span>
                  「{{ searchResult.query }}」命中 <b>{{ searchResult.hits.length }}</b> 条
                </span>
                <span class="mono">用时 {{ searchResult.took }} ms</span>
              </p>
              <p v-if="searchResult.degraded" class="degraded">
                向量检索已降级：这次只用了关键词检索，结果可能不完整。
              </p>
              <p v-if="searchResult.hits.length === 0" class="empty-hits">
                没有命中任何片段。换个说法、少写几个限定词，或者确认文档已经「已就绪」。
              </p>
              <ol v-else class="hits">
                <li
                  v-for="(hit, i) in searchResult.hits"
                  :key="`${hit.documentId}-${hit.chunkIndex}-${i}`"
                  class="hit"
                >
                  <div class="hit-head">
                    <span class="hit-rank mono">#{{ i + 1 }}</span>
                    <span class="hit-file">{{ hit.fileName }}</span>
                    <span v-if="hit.heading" class="hit-heading">{{ hit.heading }}</span>
                    <span class="hit-chunk mono">分片 {{ hit.chunkIndex }}</span>
                  </div>
                  <p class="hit-content">{{ hit.content }}</p>
                  <div class="hit-scores mono">
                    <span>RRF {{ formatScore(hit.rrfScore) }}</span>
                    <span>BM25 排名 {{ hit.bm25Rank ?? '—' }}</span>
                    <span>kNN 排名 {{ hit.knnRank ?? '—' }}</span>
                  </div>
                </li>
              </ol>
            </template>

            <p v-else-if="!searching" class="hint search-idle">
              检索会返回命中片段、所在文件与分片序号，以及 RRF 分数、BM25 / kNN 排名。
            </p>
          </section>
        </template>
      </div>
    </div>
  </section>
</template>

<style scoped>
.page {
  margin-inline: auto;
  padding: var(--gap-xl);
  max-width: 1440px;
}

h2 { font-size: 26px; margin: 6px 0 0; }
.eyebrow { margin: 0; }

.page-head {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: var(--gap-md) var(--gap-lg);
  flex-wrap: wrap;
  margin-bottom: var(--gap-lg);
}
.lead {
  margin: 0 0 4px;
  max-width: 520px;
  color: var(--text-dim);
  font-size: 12px;
  line-height: 1.85;
}

.layout {
  display: grid;
  grid-template-columns: 300px minmax(0, 1fr);
  gap: var(--gap-lg);
  align-items: start;
}

.hint {
  margin: 0;
  color: var(--text-dim);
  font-size: 12px;
  line-height: 1.8;
}
.err {
  margin: 0;
  color: var(--danger);
  font-size: 12px;
  line-height: 1.7;
  word-break: break-word;
}
.ok {
  margin: 0;
  color: var(--ok);
  font-size: 12px;
  line-height: 1.7;
  word-break: break-word;
}
.mono { font-family: var(--mono); font-variant-numeric: tabular-nums; }

.primary {
  border-color: var(--accent);
  color: var(--accent);
  font-weight: 600;
}
.primary:hover { border-color: var(--accent); background: var(--accent-soft); }
.primary:disabled {
  border-color: var(--line);
  color: var(--text-dim);
  background: var(--panel);
  cursor: not-allowed;
}

.ghost {
  flex: none;
  font-size: 11px;
  padding: 3px 10px;
  border: 1px solid var(--line);
  border-radius: 6px;
  background: transparent;
  color: var(--text-dim);
  cursor: pointer;
}
.ghost:hover { border-color: var(--accent); color: var(--accent); }
.ghost:disabled { opacity: 0.55; cursor: default; }

/* 输入框在本页统一成暖米色面板 + 发丝线；聚焦时只换描边色。 */
.page input,
.page select {
  font: inherit;
  font-size: 12px;
  color: var(--text);
  background: var(--panel);
  border: var(--line-width) solid var(--line);
  border-radius: var(--radius-sm);
  padding: 7px 9px;
}
.page input:focus,
.page select:focus { outline: none; border-color: var(--accent); }
.page input:disabled,
.page select:disabled { opacity: 0.62; cursor: wait; }

/* ── 左侧：知识库列表 ─────────────────────────────────── */
.rail {
  display: flex;
  flex-direction: column;
  gap: var(--gap-md);
  min-width: 0;
}
.rail-card { border-radius: var(--radius); padding: var(--gap-md); }
.rail-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: var(--gap-sm);
}
.count { font-size: 11px; color: var(--eyebrow); }
.rail-note {
  margin: 4px 0 0;
  color: var(--text-dim);
  font-size: 12px;
  line-height: 1.75;
}
.libs-error { margin-bottom: var(--gap-sm); }
.retry-link {
  margin-left: 6px;
  padding: 0;
  border: none;
  background: none;
  color: var(--accent);
  font-size: 12px;
  text-decoration: underline dotted;
}
.retry-link:disabled { color: var(--text-dim); cursor: wait; }

.lib-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.lib {
  display: flex;
  flex-direction: column;
  gap: 4px;
  width: 100%;
  padding: 9px 10px;
  text-align: left;
  border: 1px solid transparent;
  border-radius: var(--radius-sm);
  background: transparent;
  color: var(--text);
  cursor: pointer;
}
.lib:hover { background: var(--bg); border-color: transparent; }
/* 选中态：抬起的浅色面板 + 左侧铜条，与侧边栏的深色药丸呼应但不抢内容 */
.lib.active {
  background: var(--panel);
  border-color: var(--line);
  box-shadow: inset 3px 0 0 var(--accent);
}
.lib:focus-visible { outline: 2px solid var(--accent); outline-offset: 1px; }
.lib:disabled { cursor: wait; opacity: 0.72; }
.lib-top { display: flex; align-items: center; gap: 6px; min-width: 0; }
.lib-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 13px;
  font-weight: 600;
}
.vis-badge {
  flex: none;
  padding: 1px 6px;
  border: 1px solid currentColor;
  border-radius: 999px;
  font-size: 10px;
  line-height: 1.5;
  letter-spacing: 0.06em;
  white-space: nowrap;
}
.vis-public { color: var(--accent); }
.vis-private { color: var(--text-dim); }
.lib-stats,
.lib-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 2px 10px;
  margin: 0;
  color: var(--text-dim);
  font-size: 11px;
  font-variant-numeric: tabular-nums;
}
.stat-ready { color: var(--ok); }
.stat-failed { color: var(--danger); }
.lib-desc {
  margin: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--eyebrow);
  font-size: 11px;
}

/* 新建知识库 */
.new-lib-form {
  display: flex;
  flex-direction: column;
  gap: 10px;
  margin-top: var(--gap-sm);
}
.form-field { display: flex; flex-direction: column; gap: 4px; }
.form-label { font-size: 11px; color: var(--eyebrow); letter-spacing: 0.04em; }
.form-note { margin: 0; color: var(--eyebrow); font-size: 11px; line-height: 1.7; }
.create-error { margin: 0; }
.create-btn { padding: 8px 12px; }

/* ── 右侧：当前知识库 ─────────────────────────────────── */
.content {
  display: flex;
  flex-direction: column;
  gap: var(--gap-md);
  min-width: 0;
}

.placeholder { border-radius: var(--radius); padding: var(--gap-lg); }
.ph-title {
  margin: 10px 0 0;
  font-size: 20px;
  font-weight: 600;
  letter-spacing: var(--title-tracking);
}
.placeholder .hint { max-width: 520px; margin-top: var(--gap-sm); }

.lib-head { border-radius: var(--radius); padding: 16px 18px; }
.lib-title-row { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.lib-title-row h3 { font-size: 18px; }
.lib-head .lib-desc {
  margin-top: 4px;
  overflow: visible;
  white-space: normal;
  text-overflow: clip;
  color: var(--text-dim);
  font-size: 12px;
  line-height: 1.7;
}
.lib-head .lib-meta { margin-top: 8px; }

.card { border-radius: var(--radius); padding: var(--gap-md) 18px; }
.card-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--gap-md);
  flex-wrap: wrap;
}
.card-head-text { min-width: 0; }
.card .hint { margin-top: 4px; }

/* 上传 */
.upload-btn { flex: none; padding: 8px 16px; white-space: nowrap; }
.file-input { display: none; }
.upload-progress { margin-top: var(--gap-md); }
.up-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: var(--gap-sm);
  font-size: 12px;
}
.up-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-weight: 600;
}
.up-pct { flex: none; color: var(--accent); font-size: 12px; }
.progress-track {
  height: 6px;
  margin-top: 6px;
  border-radius: 999px;
  background: var(--line);
  overflow: hidden;
}
.progress-bar {
  height: 100%;
  border-radius: 999px;
  background: var(--accent);
  transition: width 0.18s ease;
}
.up-stage { margin: 6px 0 0; color: var(--text-dim); font-size: 11px; line-height: 1.6; }
.upload-error,
.upload-notice { margin-top: var(--gap-sm); }

/* 文档列表 */
.docs-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--gap-sm) var(--gap-md);
  flex-wrap: wrap;
}
.docs-head-text { min-width: 0; }
.docs-title { display: flex; align-items: baseline; flex-wrap: wrap; gap: 6px 10px; }
.docs-count { color: var(--text-dim); font-size: 11px; font-variant-numeric: tabular-nums; }
.polling {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  color: var(--accent);
  font-size: 11px;
}
.polling .dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--accent);
  animation: kb-pulse 1.4s ease-in-out infinite;
}
@keyframes kb-pulse {
  0%, 100% { opacity: 0.35; }
  50% { opacity: 1; }
}
@media (prefers-reduced-motion: reduce) {
  .polling .dot { animation: none; }
  .progress-bar { transition: none; }
}

.docs-error,
.action-error { margin-top: var(--gap-sm); }
.docs-loading { margin: var(--gap-sm) 0 0; color: var(--text-dim); font-size: 12px; }
.docs-empty {
  margin-top: var(--gap-sm);
  padding: var(--gap-md);
  border: var(--line-width) dashed var(--line);
  border-radius: var(--radius-sm);
  color: var(--text-dim);
  font-size: 12px;
  line-height: 1.8;
}

.table-wrap { margin-top: var(--gap-sm); overflow-x: auto; }
.docs-table { width: 100%; border-collapse: collapse; font-size: 12px; }
.docs-table th {
  padding: 0 12px 6px 0;
  color: var(--eyebrow);
  font-size: 10px;
  font-weight: 600;
  letter-spacing: var(--eyebrow-tracking);
  text-align: left;
  text-transform: uppercase;
  white-space: nowrap;
}
.docs-table td {
  padding: 9px 12px 9px 0;
  border-top: var(--line-width) solid var(--line-soft);
  vertical-align: top;
}
.docs-table th:last-child,
.docs-table td:last-child { padding-right: 0; text-align: right; }
.doc-file { min-width: 180px; }
.doc-name { display: block; font-weight: 600; word-break: break-all; }
.doc-meta { display: block; margin-top: 2px; color: var(--eyebrow); font-size: 10px; }
.doc-status { min-width: 130px; }
.status {
  display: inline-block;
  padding: 1px 7px;
  border: 1px solid currentColor;
  border-radius: 999px;
  font-size: 10px;
  line-height: 1.6;
  white-space: nowrap;
}
.status-ready { color: var(--ok); }
.status-failed { color: var(--danger); }
.status-processing { color: var(--warn); }
.status-uploading { color: var(--accent); }
.doc-error {
  display: block;
  margin-top: 4px;
  color: var(--danger);
  font-size: 11px;
  line-height: 1.6;
  word-break: break-word;
}
.doc-chunks,
.doc-time {
  color: var(--text-dim);
  font-size: 11px;
  white-space: nowrap;
}
.doc-ops { white-space: nowrap; }
.doc-delete {
  padding: 2px 8px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--text-dim);
  font-size: 11px;
  cursor: pointer;
}
.doc-delete:hover { border-color: var(--danger); color: var(--danger); }
.doc-delete:disabled { opacity: 0.5; cursor: default; }
.confirm-q { margin-right: 4px; color: var(--danger); font-size: 11px; }
.confirm-delete {
  padding: 2px 8px;
  border: 1px solid var(--danger);
  background: transparent;
  color: var(--danger);
  font-size: 11px;
  cursor: pointer;
}
.confirm-delete:disabled { opacity: 0.6; cursor: wait; }
.cancel-delete {
  margin-left: 4px;
  padding: 2px 8px;
  border: 1px solid var(--line);
  background: transparent;
  color: var(--text-dim);
  font-size: 11px;
  cursor: pointer;
}
.cancel-delete:disabled { opacity: 0.6; cursor: default; }

.pager {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: var(--gap-sm);
  margin-top: var(--gap-sm);
  padding-top: var(--gap-sm);
  border-top: var(--line-width) solid var(--line-soft);
}
.pager-info { color: var(--text-dim); font-size: 11px; }

/* 检索预览 */
.search-form {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--gap-sm);
  margin-top: 10px;
}
.search-q { flex: 1 1 260px; min-width: 0; padding: 8px 10px; }
.search-scope,
.search-topk { flex: none; padding: 7px 8px; }
.search-btn { flex: none; padding: 8px 18px; }
.search-error { margin-top: var(--gap-sm); }
.search-summary {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 4px 12px;
  margin: var(--gap-md) 0 0;
  color: var(--text-dim);
  font-size: 11px;
}
.search-summary b { margin: 0 1px; color: var(--text); font-size: 13px; }
.degraded {
  margin: var(--gap-sm) 0 0;
  padding: 7px 10px;
  border-left: 2px solid var(--warn);
  border-radius: 0 var(--radius-sm) var(--radius-sm) 0;
  background: var(--bg);
  color: var(--warn);
  font-size: 11px;
  line-height: 1.7;
}
.empty-hits {
  margin: var(--gap-sm) 0 0;
  padding: var(--gap-md);
  border: var(--line-width) dashed var(--line);
  border-radius: var(--radius-sm);
  color: var(--text-dim);
  font-size: 12px;
  line-height: 1.8;
}
.hits {
  list-style: none;
  margin: var(--gap-md) 0 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: var(--gap-sm);
}
.hit {
  padding: 10px 12px;
  border: var(--line-width) solid var(--line);
  border-radius: var(--radius-sm);
  background: var(--panel);
}
.hit-head {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 4px 8px;
  font-size: 11px;
}
.hit-rank { color: var(--accent); font-weight: 600; }
.hit-file { color: var(--text); font-size: 12px; font-weight: 600; word-break: break-all; }
.hit-heading { color: var(--text-dim); font-size: 11px; }
.hit-chunk { margin-left: auto; color: var(--eyebrow); font-size: 10px; }
.hit-content {
  margin: 8px 0 0;
  color: var(--text);
  font-size: 12px;
  line-height: 1.9;
  white-space: pre-wrap;
  word-break: break-word;
}
.hit-scores {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 12px;
  margin-top: 8px;
  color: var(--eyebrow);
  font-family: var(--mono);
  font-size: 10px;
  font-variant-numeric: tabular-nums;
}
.search-idle { margin-top: var(--gap-sm); }

@media (max-width: 1080px) {
  .layout { grid-template-columns: 1fr; }
  .lead { max-width: none; }
  .rail { display: grid; grid-template-columns: 1fr 1fr; align-items: start; }
}
@media (max-width: 720px) {
  .page { padding: var(--gap-lg) var(--gap-md); }
  .rail { grid-template-columns: 1fr; }
  .card { padding: var(--gap-md) 14px; }
}
</style>
