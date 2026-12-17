import { callApi } from './training'

/**
 * 知识库域 API 客户端。
 *
 * 普通 JSON 请求全部走 `callApi`：token 注入、401 自动刷新、`{error}` 错误文案
 * 都在那里，这里不重复造一套。
 *
 * **唯一的例外是分片直传**（{@link uploadChunks}）。`chunkUploadUrls` 是对象存储的
 * 预签名地址，PUT 必须满足三条，错任何一条都会表现为「上传失败」且界面上看不出原因：
 *
 *   1. 直接 `fetch`，不走 `callApi` —— 不能带 `Authorization`，预签名地址自带鉴权，
 *      多一个 Authorization 头会被对象存储当成另一种鉴权方式拒绝；
 *   2. URL 原样使用 —— 签名覆盖了完整路径与查询串，追加 `?partNumber=…` 之类的参数
 *      会让签名立刻失效；
 *   3. 请求体是原始 `Blob`（分片），不是 JSON 字符串，也不带 `Content-Type: application/json`。
 */

export type KbVisibility = 'PUBLIC' | 'PRIVATE'

export interface KbLibrary {
  id: number
  name: string
  visibility: KbVisibility
  /** 后端可能省略或回 null。 */
  description?: string | null
  docCount: number
  docReady: number
  docFailed: number
}

export interface CreateLibraryInput {
  name: string
  visibility?: KbVisibility
  description?: string
}

/** `POST /api/kb/libraries` 的 201 响应。列表里的就绪/失败数要再拉一次列表才有。 */
export interface CreatedLibrary {
  id: number
  name: string
  visibility: KbVisibility
  docCount: number
  createdAt: string
}

export interface UploadInitInput {
  libraryId: number
  fileName: string
  fileSize: number
  contentType: string
  chunkSize: number
}

export interface UploadInit {
  uploadId: string
  objectKey: string
  chunks: number
  chunkUploadUrls: string[]
}

export type KbDocumentStatus = 'UPLOADING' | 'PROCESSING' | 'READY' | 'FAILED'

export interface KbDocument {
  id: number
  fileName: string
  fileSize: number
  contentType: string
  status: KbDocumentStatus
  chunkCount: number
  /** 处理失败时的中文原因；其它状态通常为 null。 */
  error: string | null
  createdAt: string
}

export interface DocumentPage {
  items: KbDocument[]
  total: number
  page: number
  size: number
}

export interface UploadCompleteResult {
  documentId: number
  status: KbDocumentStatus
}

export interface SearchHit {
  documentId: number
  fileName: string
  chunkIndex: number
  heading?: string | null
  content: string
  rrfScore: number
  bm25Rank: number | null
  knnRank: number | null
}

export interface SearchResult {
  query: string
  took: number
  hits: SearchHit[]
  /** true = 查询向量没算出来，这次只跑了关键词检索。 */
  degraded?: boolean
}

export interface SearchParams {
  q: string
  /** 省略 = 在全部可访问的知识库里检索（公共库 + 自己的私有库）。 */
  libraryId?: number
  topK?: number
}

/** 检索要先算查询向量（外部模型），默认 10 秒不够，和对话一样放宽到 30 秒。 */
const SEARCH_TIMEOUT_MS = 30_000

/** complete 会在服务端合并分片并投递处理任务，给 30 秒余量。 */
const UPLOAD_COMPLETE_TIMEOUT_MS = 30_000

// ── 上传前校验（界面与测试共用同一份规则）──────────────────

/** 单个文件上限：20 MB（与后端 / Nginx 的约定一致）。 */
export const KB_MAX_FILE_BYTES = 20 * 1024 * 1024

/** 允许的扩展名（小写、不带点）。 */
export const KB_ALLOWED_EXTENSIONS = ['jpg', 'jpeg', 'png', 'webp', 'pdf', 'docx', 'txt'] as const

/**
 * 分片大小：**5 MiB**。不是随便挑的数——MinIO 服务端 `composeObject` 要求除最后一片外
 * 每个分片 **≥ 5 MiB**（S3 multipart 的规则），小于它的分片合并会直接失败：
 * `size ... must be greater than 5242880`（2026-12-17 真机验证踩到）。
 * 20 MB 的文件最多 4 片；≤5 MB 的文件只有 1 片（后端走 copyObject，不触发合并）。
 */
export const KB_CHUNK_SIZE = 5 * 1024 * 1024

/** 分片并发上限。不是越大越快：3 条并发在慢网下已经能跑满带宽，也不会把浏览器连接池占死。 */
export const KB_UPLOAD_CONCURRENCY = 3

const CONTENT_TYPE_BY_EXTENSION: Record<string, string> = {
  jpg: 'image/jpeg',
  jpeg: 'image/jpeg',
  png: 'image/png',
  webp: 'image/webp',
  pdf: 'application/pdf',
  docx: 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
  txt: 'text/plain',
}

/** 取扩展名（小写、不带点）。没有扩展名时返回空串。 */
export function fileExtension(fileName: string): string {
  const at = fileName.lastIndexOf('.')
  return at < 0 ? '' : fileName.slice(at + 1).toLowerCase()
}

/**
 * 传给 `upload/init` 的 `contentType`。
 *
 * **按扩展名推，不信 `File.type`**：Windows 上 `.docx` 经常被浏览器报成
 * `application/zip` 或空串；后端要靠 contentType 决定走 PDF/Word/OCR 哪条解析路径，
 * 报错了文件会被送进错误的解析器。扩展名是用户看得见的，也更可靠。
 */
export function contentTypeForFile(fileName: string): string {
  return CONTENT_TYPE_BY_EXTENSION[fileExtension(fileName)] ?? 'application/octet-stream'
}

/** 人类可读的大小。与设置页备份大小的口径一致（B / KB / 一位小数的 MB）。 */
export function humanFileSize(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes < 0) return '—'
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(0)} KB`
  return `${(bytes / 1024 / 1024).toFixed(1)} MB`
}

/**
 * 上传前校验。返回中文错误原因，`null` = 通过。
 *
 * 前端拦一道不是不信任后端：20 MB 的文件传完再被 400 拒绝，用户白等几分钟。
 * 但前端校验**不能替代**后端校验（后端仍然必须检查类型与大小）。
 */
export function validateKbFile(file: { name: string; size: number }): string | null {
  const extension = fileExtension(file.name)
  if (!(KB_ALLOWED_EXTENSIONS as readonly string[]).includes(extension)) {
    const label = extension === '' ? '没有扩展名' : `.${extension}`
    return `不支持的文件类型（${label}）。支持 ${KB_ALLOWED_EXTENSIONS.join(' / ')}。`
  }
  if (file.size === 0) {
    return '这是一个空文件（0 字节），没有可上传的内容。'
  }
  if (file.size > KB_MAX_FILE_BYTES) {
    return `文件太大了（${humanFileSize(file.size)}），单个文件不能超过 20 MB。`
  }
  return null
}

// ── JSON 接口 ─────────────────────────────────────────────

/**
 * 当前用户可见的知识库：**自己的私有库 + 所有公共库**。
 * 管理员也一样（个人库仅本人可检索），没有「管理员看到全部私有库」这回事。
 */
export function listLibraries(): Promise<KbLibrary[]> {
  return callApi('GET', '/api/kb/libraries') as Promise<KbLibrary[]>
}

/** 新建知识库。可见性选 PUBLIC 而当前用户不是管理员时，后端回 403，`message` 是它的中文说明。 */
export function createLibrary(input: CreateLibraryInput): Promise<CreatedLibrary> {
  return callApi('POST', '/api/kb/libraries', input) as Promise<CreatedLibrary>
}

/** 分片上传第一步：换预签名上传地址。 */
export function initUpload(input: UploadInitInput): Promise<UploadInit> {
  return callApi('POST', '/api/kb/upload/init', input) as Promise<UploadInit>
}

/** 分片上传第三步：服务端合并并投递解析任务（202）。 */
export function completeUpload(uploadId: string): Promise<UploadCompleteResult> {
  return callApi(
    'POST',
    '/api/kb/upload/complete',
    { uploadId },
    UPLOAD_COMPLETE_TIMEOUT_MS,
  ) as Promise<UploadCompleteResult>
}

/** 某个知识库的文档列表（分页）。`page` 从 1 开始。 */
export function listDocuments(libraryId: number, page = 1, size = 20): Promise<DocumentPage> {
  return callApi(
    'GET',
    `/api/kb/libraries/${libraryId}/documents?page=${page}&size=${size}`,
  ) as Promise<DocumentPage>
}

/** 删除文档（MySQL 记录 + MinIO 对象 + ES chunk），后端回 204。 */
export async function deleteDocument(id: number): Promise<void> {
  await callApi('DELETE', `/api/kb/documents/${id}`)
}

/**
 * 检索预览（调试用，不接大模型）。
 *
 * `q` 必传；`libraryId` 省略 = 全部可访问的知识库；`topK` 省略 = 后端默认值。
 * 查询串里的中文由这里转义；`undefined` 的字段不出现在 URL 里。
 */
export function searchKnowledge(params: SearchParams): Promise<SearchResult> {
  const parts = [`q=${encodeURIComponent(params.q)}`]
  if (params.libraryId !== undefined) parts.push(`libraryId=${params.libraryId}`)
  if (params.topK !== undefined) parts.push(`topK=${params.topK}`)
  return callApi('GET', `/api/kb/search?${parts.join('&')}`, undefined, SEARCH_TIMEOUT_MS) as Promise<SearchResult>
}

// ── 分片直传 ───────────────────────────────────────────────

export interface UploadProgress {
  /** 已成功传完的分片数。 */
  done: number
  total: number
  /** 0–100 的整数。 */
  percent: number
}

export type UploadProgressHandler = (progress: UploadProgress) => void

export interface UploadChunksOptions {
  /** 并发数；默认 3，传更大也会被夹到 {@link KB_UPLOAD_CONCURRENCY}。 */
  concurrency?: number
  /** 覆盖 PUT 的 Content-Type；默认用分片 Blob 的类型，再退回 application/octet-stream。 */
  contentType?: string
  onProgress?: UploadProgressHandler
}

/** 对象存储的错误正文可能是 XML（MinIO/S3 错误）或 JSON；尽量取一句人能看懂的话。 */
function storageErrorText(status: number, body: string): string {
  let detail = ''
  try {
    const parsed = JSON.parse(body) as { error?: unknown }
    if (typeof parsed?.error === 'string') detail = parsed.error
  } catch {
    const message = /<Message>([\s\S]*?)<\/Message>/.exec(body)?.[1]?.trim()
    const code = /<Code>([\s\S]*?)<\/Code>/.exec(body)?.[1]?.trim()
    detail = message ?? code ?? ''
  }
  detail = detail.replace(/\s+/g, ' ').slice(0, 160)
  return `分片上传失败（HTTP ${status}）${detail === '' ? '' : `：${detail}`}`
}

/**
 * 把文件按 `chunkSize` 切片，并发 PUT 到 `urls`（≤ 3 条并发）。
 *
 * **URL 原样使用**，见文件头注释。分片按 URL 下标对应文件偏移：第 i 个地址
 * 收到的是 `[i * chunkSize, (i + 1) * chunkSize)` 这一段。
 *
 * 任意一片失败就停止派发新分片、不再继续；已经发出去的请求无法撤回，但不会再
 * 多传后面的片。抛出的错误带分片序号 / HTTP 状态，界面原样展示。
 */
export async function uploadChunks(
  file: Blob,
  urls: string[],
  chunkSize: number,
  opts: UploadChunksOptions = {},
): Promise<void> {
  const total = urls.length
  const limit = Math.max(
    1,
    Math.min(opts.concurrency ?? KB_UPLOAD_CONCURRENCY, KB_UPLOAD_CONCURRENCY, total),
  )
  let next = 0
  let done = 0
  const failures: Error[] = []
  opts.onProgress?.({ done: 0, total, percent: 0 })

  const worker = async () => {
    while (failures.length === 0) {
      const index = next
      next += 1
      if (index >= total) return

      const start = index * chunkSize
      const blob = file.slice(start, Math.min(start + chunkSize, file.size))
      // 用分片 Blob 自己的类型；个别环境 slice 后 type 会丢，退回文件类型，再退回 octet-stream。
      // **绝不带 Authorization**：预签名地址自带签名，多一个鉴权头会被 MinIO 拒绝。
      const contentType =
        opts.contentType ?? (blob.type || file.type || 'application/octet-stream')

      let res: Response
      try {
        res = await fetch(urls[index], {
          method: 'PUT',
          headers: { 'Content-Type': contentType },
          body: blob,
          // 预签名地址不需要 cookie；跨域传到对象存储时也不该把本站凭据带上。
          credentials: 'omit',
        })
      } catch (e) {
        failures.push(
          new Error(`分片 ${index + 1} 上传失败：${e instanceof Error ? e.message : String(e)}`),
        )
        return
      }

      if (!res.ok) {
        let body = ''
        try {
          body = await res.text()
        } catch {
          // 读不到错误正文不影响「这一片失败了」的判定
        }
        failures.push(new Error(storageErrorText(res.status, body)))
        return
      }

      done += 1
      opts.onProgress?.({
        done,
        total,
        percent: total === 0 ? 100 : Math.round((done / total) * 100),
      })
    }
  }

  await Promise.all(Array.from({ length: limit }, () => worker()))
  if (failures.length > 0) throw failures[0]
}

export interface UploadedDocument {
  uploadId: string
  documentId: number
  status: KbDocumentStatus
}

/**
 * 分片 PUT 失败时抛出的错误。
 *
 * 失败后 {@link uploadDocument} 会 **best-effort 调一次 complete**，让后端把 init 时插入的
 * `UPLOADING` 行收尾：分片缺失 → compose 失败 → 该行变 `FAILED` 并写可读 error。
 * 这样用户刷新列表就能看到失败原因并删除，而不是留下一行永远「上传中」的记录。
 *
 * `cleanup*` 是那次收尾的结果，界面据此决定怎么展示：
 * - `cleanupStatus === 'FAILED'`：记录已标失败，可在列表里看到原因并删除；
 * - `'PROCESSING' / 'READY'`：分片其实都落盘了（例如请求在响应途中断掉），后端正常处理，
 *   数据无损——界面应按列表状态展示，不要再报红；
 * - 两者皆 `null`：收尾请求本身也失败了；后端有超时兜底，僵尸 UPLOADING 会自动变 FAILED。
 *
 * `message` 保留原始分片错误的文案（HTTP 状态 / 存储返回的原因），界面先展示它。
 */
export class KbChunkUploadError extends Error {
  readonly uploadId: string
  readonly cleanupDocumentId: number | null
  readonly cleanupStatus: KbDocumentStatus | null

  constructor(
    message: string,
    info: {
      uploadId: string
      cleanupDocumentId: number | null
      cleanupStatus: KbDocumentStatus | null
    },
  ) {
    super(message)
    this.name = 'KbChunkUploadError'
    this.uploadId = info.uploadId
    this.cleanupDocumentId = info.cleanupDocumentId
    this.cleanupStatus = info.cleanupStatus
  }
}

export interface UploadDocumentOptions {
  /** 默认 {@link KB_CHUNK_SIZE}；测试会传小值来覆盖多片场景。 */
  chunkSize?: number
  concurrency?: number
  onProgress?: UploadProgressHandler
}

/**
 * 完整上传一个文件：校验 → init → 并发 PUT 分片 → complete。
 *
 * 把三步串在一个函数里，界面就不用知道「init 的地址数量必须和 chunks 对得上」
 * 这类细节；测试也能在一处覆盖完整时序。complete 返回 202 只代表**进入处理队列**，
 * 文档之后是 UPLOADING / PROCESSING / READY / FAILED，由界面轮询文档列表确认。
 */
export async function uploadDocument(
  libraryId: number,
  file: File,
  opts: UploadDocumentOptions = {},
): Promise<UploadedDocument> {
  const problem = validateKbFile(file)
  if (problem !== null) throw new Error(problem)

  const chunkSize = opts.chunkSize ?? KB_CHUNK_SIZE
  const init = await initUpload({
    libraryId,
    fileName: file.name,
    fileSize: file.size,
    contentType: contentTypeForFile(file.name),
    chunkSize,
  })

  // 地址数量对不上就停：继续传会把文件拼错，而错误要等后端解析完才暴露。
  if (!Array.isArray(init.chunkUploadUrls) || init.chunkUploadUrls.length === 0) {
    throw new Error('服务端没有返回分片上传地址，无法上传。')
  }
  if (init.chunks !== init.chunkUploadUrls.length) {
    throw new Error(
      `服务端返回的分片信息不一致（声明 ${init.chunks} 片，只给了 ${init.chunkUploadUrls.length} 个上传地址）。`,
    )
  }

  try {
    await uploadChunks(file, init.chunkUploadUrls, chunkSize, {
      concurrency: opts.concurrency,
      onProgress: opts.onProgress,
    })
  } catch (e) {
    // 分片失败：**best-effort** 调一次 complete 给后端收尾。
    // 缺片时后端 compose 失败 → 文档标 FAILED + 可读 error（列表里看得到、删得掉）；
    // 若分片其实都已落盘（比如响应在途中丢了），后端会照常处理，数据无损。
    // 收尾本身失败就忽略：原始上传错误更能说明用户该重试什么，后端还有超时兜底。
    let cleanupDocumentId: number | null = null
    let cleanupStatus: KbDocumentStatus | null = null
    try {
      const closed = await completeUpload(init.uploadId)
      cleanupDocumentId = closed.documentId
      cleanupStatus = closed.status
    } catch {
      // 忽略收尾错误
    }
    throw new KbChunkUploadError(e instanceof Error ? e.message : String(e), {
      uploadId: init.uploadId,
      cleanupDocumentId,
      cleanupStatus,
    })
  }

  const completed = await completeUpload(init.uploadId)
  return { uploadId: init.uploadId, documentId: completed.documentId, status: completed.status }
}
