import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import {
  KB_MAX_FILE_BYTES,
  KbChunkUploadError,
  completeUpload,
  contentTypeForFile,
  createLibrary,
  deleteDocument,
  humanFileSize,
  initUpload,
  listDocuments,
  listLibraries,
  searchKnowledge,
  uploadDocument,
  validateKbFile,
  type UploadProgress,
} from './knowledge'
import { ApiError, setTokenReader, setTokenRefresher } from './training'

/**
 * 这个文件**不用** `__testing__/fetch-mock.ts`：分片直传是裸 `fetch`，
 * 要断言的是它**没有**带 Authorization、URL 没被改写、body 是原始 Blob 而不是 JSON 串。
 * 共用的 fetch-mock 只记录 method / path，看不到 headers 与 body 类型，所以这里自己接一个
 * 记录完整请求的 fetch 替身。
 */

interface RawCall {
  url: string
  method: string
  headers: Record<string, string>
  body: unknown
}

type RawReply = { status: number; body?: unknown }
type RawHandler = (call: RawCall) => RawReply | Promise<RawReply>

const LIBS = [
  {
    id: 1,
    name: '公共健身知识',
    visibility: 'PUBLIC',
    description: null,
    docCount: 24,
    docReady: 24,
    docFailed: 0,
  },
  {
    id: 3,
    name: '我的体检报告',
    visibility: 'PRIVATE',
    description: '2026 年体检',
    docCount: 2,
    docReady: 1,
    docFailed: 1,
  },
]

const DOC_PAGE = {
  items: [
    {
      id: 88,
      fileName: '体检报告.pdf',
      fileSize: 5242880,
      contentType: 'application/pdf',
      status: 'READY',
      chunkCount: 17,
      error: null,
      createdAt: '2026-12-11T15:00:00',
    },
  ],
  total: 1,
  page: 1,
  size: 20,
}

const SEARCH = {
  query: '深蹲 膝盖疼',
  took: 43,
  degraded: false,
  hits: [
    {
      documentId: 88,
      fileName: '体检报告.pdf',
      chunkIndex: 3,
      heading: '膝关节',
      content: '……膝关节半月板轻度磨损……',
      rrfScore: 0.0328,
      bm25Rank: 2,
      knnRank: 1,
    },
  ],
}

let calls: RawCall[] = []
let handler: RawHandler = () => {
  throw new Error('测试没有准备 fetch 应答')
}
let originalFetch: typeof fetch

function headerRecord(input: HeadersInit | undefined): Record<string, string> {
  const out: Record<string, string> = {}
  if (input === undefined) return out
  new Headers(input).forEach((value, key) => {
    out[key.toLowerCase()] = value
  })
  return out
}

function jsonBody<T = Record<string, unknown>>(call: RawCall): T {
  return JSON.parse(String(call.body)) as T
}

/** 轮询一个条件直到成立。不走 fake timers，靠 `setTimeout(0)` 让出事件循环。 */
async function until(condition: () => boolean, label: string) {
  for (let i = 0; i < 200; i++) {
    if (condition()) return
    await new Promise((resolve) => setTimeout(resolve, 0))
  }
  throw new Error(`等待超时：${label}`)
}

const putCalls = () => calls.filter((c) => c.method === 'PUT')

beforeEach(() => {
  calls = []
  handler = () => {
    throw new Error('测试没有准备 fetch 应答')
  }
  originalFetch = globalThis.fetch
  globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
    const url =
      typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url
    const call: RawCall = {
      url,
      method: (init?.method ?? 'GET').toUpperCase(),
      headers: headerRecord(init?.headers),
      body: init?.body,
    }
    calls.push(call)
    const reply = await handler(call)
    const text =
      reply.body === undefined
        ? ''
        : typeof reply.body === 'string'
          ? reply.body
          : JSON.stringify(reply.body)
    return {
      status: reply.status,
      ok: reply.status >= 200 && reply.status < 300,
      text: async () => text,
      headers: new Headers(),
    } as unknown as Response
  }) as typeof fetch
  setTokenReader(() => null)
  setTokenRefresher(async () => null)
})

afterEach(() => {
  globalThis.fetch = originalFetch
  setTokenReader(() => null)
  setTokenRefresher(async () => null)
})

describe('JSON 接口的路径与方法', () => {
  it('列表 / 文档 / 检索走契约里的 GET 路径，中文与空格正确转义', async () => {
    handler = (call) => {
      if (call.method === 'GET' && call.url === '/api/kb/libraries') {
        return { status: 200, body: LIBS }
      }
      if (call.method === 'GET' && call.url === '/api/kb/libraries/3/documents?page=1&size=20') {
        return { status: 200, body: DOC_PAGE }
      }
      if (call.method === 'GET' && call.url.startsWith('/api/kb/search?')) {
        return { status: 200, body: SEARCH }
      }
      throw new Error(`没准备：${call.method} ${call.url}`)
    }

    await listLibraries()
    await listDocuments(3)
    await searchKnowledge({ q: '深蹲 膝盖疼', libraryId: 3, topK: 5 })

    expect(calls.map((c) => `${c.method} ${c.url}`)).toEqual([
      'GET /api/kb/libraries',
      'GET /api/kb/libraries/3/documents?page=1&size=20',
      `GET /api/kb/search?q=${encodeURIComponent('深蹲 膝盖疼')}&libraryId=3&topK=5`,
    ])
  })

  it('文档列表的分页参数按契约拼成 ?page=&size=', async () => {
    handler = () => ({ status: 200, body: { items: [], total: 0, page: 2, size: 10 } })
    await listDocuments(3, 2, 10)
    expect(calls[0].url).toBe('/api/kb/libraries/3/documents?page=2&size=10')
  })

  it('检索省略 libraryId / topK 时，它们不出现在 URL 里（由后端决定默认值）', async () => {
    handler = () => ({ status: 200, body: { query: '蛋白质', took: 5, hits: [], degraded: true } })
    await searchKnowledge({ q: '蛋白质' })
    expect(calls[0].url).toBe(`/api/kb/search?q=${encodeURIComponent('蛋白质')}`)

    await searchKnowledge({ q: '蛋白质', topK: 3 })
    expect(calls[1].url).toBe(`/api/kb/search?q=${encodeURIComponent('蛋白质')}&topK=3`)
  })

  it('检索响应里的 degraded 与 heading=null 原样带回', async () => {
    handler = () => ({
      status: 200,
      body: {
        query: '半月板',
        took: 12,
        degraded: true,
        hits: [
          {
            documentId: 88,
            fileName: '体检报告.pdf',
            chunkIndex: 0,
            heading: null,
            content: '……',
            rrfScore: 0.0164,
            bm25Rank: 1,
            knnRank: null,
          },
        ],
      },
    })
    const res = await searchKnowledge({ q: '半月板' })
    expect(res.degraded).toBe(true)
    expect(res.hits[0].heading).toBeNull()
    expect(res.hits[0].knnRank).toBeNull()
  })
})

describe('新建知识库', () => {
  it('POST /api/kb/libraries，body 是 JSON，含 description 时一起发', async () => {
    handler = () => ({
      status: 201,
      body: {
        id: 9,
        name: '我的训练笔记',
        visibility: 'PRIVATE',
        docCount: 0,
        createdAt: '2026-12-16T10:00:00',
      },
    })
    const created = await createLibrary({
      name: '我的训练笔记',
      visibility: 'PRIVATE',
      description: '深蹲与硬拉的动作笔记',
    })
    expect(created.id).toBe(9)
    const [call] = calls
    expect(call.method).toBe('POST')
    expect(call.url).toBe('/api/kb/libraries')
    expect(call.headers['content-type']).toBe('application/json')
    expect(jsonBody(call)).toEqual({
      name: '我的训练笔记',
      visibility: 'PRIVATE',
      description: '深蹲与硬拉的动作笔记',
    })
  })

  it('普通用户建公共库被 403 拒绝时，把后端 {error} 带成 ApiError', async () => {
    handler = () => ({ status: 403, body: { error: '只有管理员可以创建公共知识库' } })
    const err = await createLibrary({ name: '公共库', visibility: 'PUBLIC' }).catch(
      (e: unknown) => e,
    )
    expect(err).toBeInstanceOf(ApiError)
    expect((err as ApiError).status).toBe(403)
    expect((err as Error).message).toBe('只有管理员可以创建公共知识库')
  })
})

describe('分片上传：init 与 complete 的 JSON 部分', () => {
  it('init 的请求体字段与响应字段对齐契约', async () => {
    handler = () => ({
      status: 200,
      body: {
        uploadId: 'u_1',
        objectKey: 'kb/3/2026/u_1.pdf',
        chunks: 2,
        chunkUploadUrls: ['https://oss.test/part-1?X-Amz-Signature=a', 'https://oss.test/part-2?X-Amz-Signature=b'],
      },
    })
    const init = await initUpload({
      libraryId: 3,
      fileName: '体检报告.pdf',
      fileSize: 1_500_000,
      contentType: 'application/pdf',
      chunkSize: 1_048_576,
    })
    expect(init.uploadId).toBe('u_1')
    expect(init.chunks).toBe(2)
    expect(init.chunkUploadUrls).toHaveLength(2)
    const [call] = calls
    expect(call.method).toBe('POST')
    expect(call.url).toBe('/api/kb/upload/init')
    expect(jsonBody(call)).toEqual({
      libraryId: 3,
      fileName: '体检报告.pdf',
      fileSize: 1_500_000,
      contentType: 'application/pdf',
      chunkSize: 1_048_576,
    })
  })

  it('complete 只发 uploadId；202 原样返回 documentId 与 status', async () => {
    handler = () => ({ status: 202, body: { documentId: 88, status: 'PROCESSING' } })
    const done = await completeUpload('u_1')
    expect(done).toEqual({ documentId: 88, status: 'PROCESSING' })
    expect(calls[0].method).toBe('POST')
    expect(calls[0].url).toBe('/api/kb/upload/complete')
    expect(jsonBody(calls[0])).toEqual({ uploadId: 'u_1' })
  })

  it('202 + FAILED 不是异常（合并失败的原因在文档列表里）', async () => {
    handler = () => ({ status: 202, body: { documentId: 90, status: 'FAILED' } })
    await expect(completeUpload('u_bad')).resolves.toEqual({ documentId: 90, status: 'FAILED' })
  })
})

describe('删除文档', () => {
  it('用标准 DELETE、无 body、带 Bearer；204 解析成 undefined', async () => {
    setTokenReader(() => 'tok-123')
    handler = () => ({ status: 204 })
    await expect(deleteDocument(88)).resolves.toBeUndefined()
    const [call] = calls
    expect(call.method).toBe('DELETE')
    expect(call.url).toBe('/api/kb/documents/88')
    expect(call.body).toBeUndefined()
    expect(call.headers['authorization']).toBe('Bearer tok-123')
    // DELETE 没有请求体，不该顺手带一个 Content-Type: application/json
    expect(call.headers['content-type']).toBeUndefined()
  })

  it('删除被拒绝时带出后端的 {error}', async () => {
    handler = () => ({ status: 403, body: { error: '公共知识库的文档只有管理员能删除' } })
    const err = await deleteDocument(88).catch((e: unknown) => e)
    expect(err).toBeInstanceOf(ApiError)
    expect((err as ApiError).status).toBe(403)
    expect((err as Error).message).toBe('公共知识库的文档只有管理员能删除')
  })
})

describe('401 自动刷新沿用 callApi', () => {
  it('access 过期 → refresh 换新 token → 自动重试一次', async () => {
    let token = 'old'
    setTokenReader(() => token)
    setTokenRefresher(async () => {
      token = 'fresh'
      return 'fresh'
    })
    let attempts = 0
    handler = () => {
      attempts += 1
      if (attempts === 1) return { status: 401, body: { error: '登录已过期' } }
      return { status: 200, body: LIBS }
    }

    const list = await listLibraries()

    expect(list).toEqual(LIBS)
    expect(calls).toHaveLength(2)
    expect(calls[0].headers['authorization']).toBe('Bearer old')
    expect(calls[1].headers['authorization']).toBe('Bearer fresh')
    expect(calls[1].url).toBe('/api/kb/libraries')
  })
})

describe('上传前校验（前端）', () => {
  it('允许 jpg / jpeg / png / webp / pdf / docx / txt，扩展名不区分大小写', () => {
    for (const ext of ['jpg', 'jpeg', 'png', 'webp', 'pdf', 'docx', 'txt', 'JPG', 'PDF', 'Docx']) {
      expect(validateKbFile({ name: `资料.${ext}`, size: 1024 }), ext).toBeNull()
    }
    // 多段扩展名取最后一段
    expect(validateKbFile({ name: '2026.体检.最终.PDF', size: 1024 })).toBeNull()
  })

  it('拒绝白名单之外的类型，并说清楚支持哪些', () => {
    for (const name of ['病毒.exe', '动图.gif', '表格.xlsx', '没有扩展名']) {
      const problem = validateKbFile({ name, size: 10 })
      expect(problem, name).not.toBeNull()
      expect(problem).toContain('不支持')
      expect(problem).toContain('pdf / docx / txt')
    }
  })

  it('20 MB 正好可以，多 1 字节就不行', () => {
    expect(validateKbFile({ name: '刚好.pdf', size: KB_MAX_FILE_BYTES })).toBeNull()
    const problem = validateKbFile({ name: '太大.pdf', size: KB_MAX_FILE_BYTES + 1 })
    expect(problem).not.toBeNull()
    expect(problem).toContain('20 MB')
  })

  it('空文件被拒绝（0 字节没有可解析的内容）', () => {
    const problem = validateKbFile({ name: '空.txt', size: 0 })
    expect(problem).not.toBeNull()
    expect(problem).toContain('空文件')
  })

  it('contentType 按扩展名推，不依赖浏览器报的 File.type', () => {
    expect(contentTypeForFile('a.JPG')).toBe('image/jpeg')
    expect(contentTypeForFile('a.jpeg')).toBe('image/jpeg')
    expect(contentTypeForFile('a.png')).toBe('image/png')
    expect(contentTypeForFile('a.webp')).toBe('image/webp')
    expect(contentTypeForFile('体检.PDF')).toBe('application/pdf')
    expect(contentTypeForFile('笔记.docx')).toBe(
      'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
    )
    expect(contentTypeForFile('a.txt')).toBe('text/plain')
    expect(contentTypeForFile('a.bin')).toBe('application/octet-stream')
  })

  it('文件大小显示与设置页口径一致（B / KB / 一位小数的 MB）', () => {
    expect(humanFileSize(0)).toBe('0 B')
    expect(humanFileSize(512)).toBe('512 B')
    expect(humanFileSize(2048)).toBe('2 KB')
    expect(humanFileSize(5 * 1024 * 1024)).toBe('5.0 MB')
    expect(humanFileSize(-1)).toBe('—')
  })
})

describe('分片直传', () => {
  const URLS = [
    'https://minio.test/change-kb/kb/7/part-1?X-Amz-Signature=aaa',
    'https://minio.test/change-kb/kb/7/part-2?X-Amz-Signature=bbb',
    'https://minio.test/change-kb/kb/7/part-3?X-Amz-Signature=ccc',
  ]

  it('uploadDocument：init → 3 片直传 → complete；进度 0→100，PUT 不带 Authorization', async () => {
    setTokenReader(() => 'tok-1')
    const progress: UploadProgress[] = []
    handler = (call) => {
      if (call.method === 'POST' && call.url === '/api/kb/upload/init') {
        return {
          status: 200,
          body: { uploadId: 'u_7', objectKey: 'kb/7/u_7.txt', chunks: 3, chunkUploadUrls: URLS },
        }
      }
      if (call.method === 'PUT') return { status: 200 }
      if (call.method === 'POST' && call.url === '/api/kb/upload/complete') {
        return { status: 202, body: { documentId: 88, status: 'PROCESSING' } }
      }
      throw new Error(`没准备：${call.method} ${call.url}`)
    }

    const file = new File(['abcdefghij'], '训练笔记.txt', { type: 'text/plain' }) // 10 字节
    const result = await uploadDocument(7, file, {
      chunkSize: 4,
      onProgress: (p) => progress.push(p),
    })

    expect(result).toEqual({ uploadId: 'u_7', documentId: 88, status: 'PROCESSING' })

    // init：JSON 请求，走 callApi，带 Bearer
    const initCall = calls[0]
    expect(initCall.url).toBe('/api/kb/upload/init')
    expect(initCall.headers['authorization']).toBe('Bearer tok-1')
    expect(jsonBody(initCall)).toEqual({
      libraryId: 7,
      fileName: '训练笔记.txt',
      fileSize: 10,
      contentType: 'text/plain',
      chunkSize: 4,
    })

    // 分片：裸 PUT，URL 原样、无 Authorization、body 是 Blob、Content-Type 不是 JSON
    const puts = putCalls()
    expect(puts).toHaveLength(3)
    expect(puts.map((c) => c.url).sort()).toEqual([...URLS].sort())
    for (const call of puts) {
      expect(call.headers['authorization']).toBeUndefined()
      expect(call.headers['content-type']).toBe('text/plain')
      expect(call.headers['content-type']).not.toBe('application/json')
      expect(call.body).toBeInstanceOf(Blob)
    }
    // URL 下标决定分片内容：10 字节按 4 切 = 4 / 4 / 2
    const sizeByUrl = Object.fromEntries(puts.map((c) => [c.url, (c.body as Blob).size]))
    expect(sizeByUrl).toEqual({ [URLS[0]]: 4, [URLS[1]]: 4, [URLS[2]]: 2 })

    // complete：回到 callApi，带 Bearer
    const completeCall = calls.at(-1)!
    expect(completeCall.url).toBe('/api/kb/upload/complete')
    expect(completeCall.method).toBe('POST')
    expect(completeCall.headers['authorization']).toBe('Bearer tok-1')
    expect(jsonBody(completeCall)).toEqual({ uploadId: 'u_7' })

    expect(progress).toEqual([
      { done: 0, total: 3, percent: 0 },
      { done: 1, total: 3, percent: 33 },
      { done: 2, total: 3, percent: 67 },
      { done: 3, total: 3, percent: 100 },
    ])
  })

  it('并发最多 3 片（传更大也会被夹住），传完一片才派下一片', async () => {
    const file = new File(['12345'], 'five.txt') // 5 字节、无 type；chunkSize=1 → 5 片
    const urls = Array.from(
      { length: 5 },
      (_, i) => `https://minio.test/change-kb/kb/1/part-${i + 1}?X-Amz-Signature=s${i}`,
    )
    const releases: Array<() => void> = []
    let inFlight = 0
    let peak = 0

    handler = async (call) => {
      if (call.method === 'PUT') {
        inFlight += 1
        peak = Math.max(peak, inFlight)
        await new Promise<void>((resolve) => {
          releases.push(() => {
            inFlight -= 1
            resolve()
          })
        })
        return { status: 200 }
      }
      if (call.url === '/api/kb/upload/init') {
        return {
          status: 200,
          body: { uploadId: 'u_5', objectKey: 'kb/1/u_5.txt', chunks: 5, chunkUploadUrls: urls },
        }
      }
      if (call.url === '/api/kb/upload/complete') {
        return { status: 202, body: { documentId: 5, status: 'PROCESSING' } }
      }
      throw new Error(`没准备：${call.method} ${call.url}`)
    }

    // 故意传 concurrency: 10 —— 契约要求同时最多 3 片，调用方传大了也得夹住
    const running = uploadDocument(1, file, { chunkSize: 1, concurrency: 10 })

    await until(() => releases.length === 3, '前 3 片发出')
    expect(putCalls()).toHaveLength(3)
    expect(peak).toBe(3)

    // 放行第 1 片：补上第 4 片，同时在传的仍然不超过 3 个
    releases.shift()!()
    await until(() => putCalls().length === 4, '第 4 片发出')
    expect(peak).toBe(3)

    // 把剩下的分片依次放行（每放行一片可能立刻补上下一片）
    let guard = 0
    while (guard < 100 && (putCalls().length < 5 || releases.length > 0)) {
      guard += 1
      if (releases.length === 0) {
        await new Promise((resolve) => setTimeout(resolve, 0))
        continue
      }
      releases.shift()!()
      await Promise.resolve()
    }
    const result = await running

    expect(result).toEqual({ uploadId: 'u_5', documentId: 5, status: 'PROCESSING' })
    const puts = putCalls()
    expect(puts).toHaveLength(5)
    expect(peak).toBe(3)
    expect(puts.map((c) => c.url).sort()).toEqual([...urls].sort())
    for (const call of puts) {
      // 文件没有 type → 分片退回 application/octet-stream；始终不带 Authorization
      expect(call.headers['content-type']).toBe('application/octet-stream')
      expect(call.headers['authorization']).toBeUndefined()
      expect((call.body as Blob).size).toBe(1)
    }
  })

  it('分片 PUT 失败：停止派发后续分片，best-effort 调一次 complete 收尾，再抛带收尾结果的原始错误', async () => {
    const file = new File(['0123456789'], 'ten.txt', { type: 'text/plain' }) // 10 字节 → 5 片
    const urls = Array.from(
      { length: 5 },
      (_, i) => `https://minio.test/change-kb/kb/1/part-${i + 1}?X-Amz-Signature=s${i}`,
    )
    handler = (call) => {
      if (call.url === '/api/kb/upload/init') {
        return {
          status: 200,
          body: { uploadId: 'u_1', objectKey: 'kb/1/u_1.txt', chunks: 5, chunkUploadUrls: urls },
        }
      }
      if (call.method === 'PUT') {
        return {
          status: 403,
          body: '<Error><Code>SignatureDoesNotMatch</Code><Message>签名已过期</Message></Error>',
        }
      }
      if (call.url === '/api/kb/upload/complete') {
        // 缺片 → 后端 compose 失败，把文档标 FAILED（202，不是错误状态码）
        return { status: 202, body: { documentId: 90, status: 'FAILED' } }
      }
      throw new Error(`没准备：${call.method} ${call.url}`)
    }

    const err = await uploadDocument(1, file, { chunkSize: 2 }).catch((e: unknown) => e)

    expect(err).toBeInstanceOf(KbChunkUploadError)
    const uploadErr = err as KbChunkUploadError
    // 原始分片错误的文案保留给界面展示
    expect(uploadErr.message).toContain('分片上传失败')
    expect(uploadErr.message).toContain('403')
    expect(uploadErr.message).toContain('签名已过期')
    // best-effort 收尾：调用一次 complete，把 uploadId 发出去，结果挂在错误上
    expect(uploadErr.uploadId).toBe('u_1')
    expect(uploadErr.cleanupDocumentId).toBe(90)
    expect(uploadErr.cleanupStatus).toBe('FAILED')
    // 只发出了并发的 3 片；剩下的 2 片不再派发
    expect(putCalls()).toHaveLength(3)
    const completes = calls.filter((c) => c.url === '/api/kb/upload/complete')
    expect(completes).toHaveLength(1)
    expect(completes[0].method).toBe('POST')
    expect(jsonBody(completes[0])).toEqual({ uploadId: 'u_1' })
    // 收尾必须在分片失败之后才发出
    const lastPutIndex = calls.map((c) => c.method).lastIndexOf('PUT')
    const completeIndex = calls.findIndex((c) => c.url === '/api/kb/upload/complete')
    expect(completeIndex).toBeGreaterThan(lastPutIndex)
  })

  it('分片失败且收尾 complete 也失败：忽略收尾错误，仍抛原始上传错误（cleanup 结果为空）', async () => {
    const file = new File(['0123456789'], 'ten.txt', { type: 'text/plain' })
    const urls = Array.from(
      { length: 5 },
      (_, i) => `https://minio.test/change-kb/kb/1/part-${i + 1}?X-Amz-Signature=s${i}`,
    )
    handler = (call) => {
      if (call.url === '/api/kb/upload/init') {
        return {
          status: 200,
          body: { uploadId: 'u_1', objectKey: 'kb/1/u_1.txt', chunks: 5, chunkUploadUrls: urls },
        }
      }
      if (call.method === 'PUT') return { status: 403, body: '' }
      if (call.url === '/api/kb/upload/complete') {
        return { status: 503, body: { error: '对象存储暂时不可用' } }
      }
      throw new Error(`没准备：${call.method} ${call.url}`)
    }

    const err = await uploadDocument(1, file, { chunkSize: 2 }).catch((e: unknown) => e)

    expect(err).toBeInstanceOf(KbChunkUploadError)
    const uploadErr = err as KbChunkUploadError
    // 收尾失败不能盖掉原始错误：用户最需要知道的是「分片 1 上传失败（HTTP 403）」
    expect(uploadErr.message).toContain('分片上传失败')
    expect(uploadErr.message).toContain('403')
    expect(uploadErr.message).not.toContain('对象存储暂时不可用')
    expect(uploadErr.cleanupDocumentId).toBeNull()
    expect(uploadErr.cleanupStatus).toBeNull()
    // 收尾只尝试了一次，且确实发出去了
    expect(calls.filter((c) => c.url === '/api/kb/upload/complete')).toHaveLength(1)
  })

  it('分片报错但分片其实都已落盘：收尾 complete 返回 PROCESSING，结果挂在错误上交给界面判断', async () => {
    const file = new File(['0123456789'], 'ten.txt', { type: 'text/plain' })
    const urls = Array.from(
      { length: 5 },
      (_, i) => `https://minio.test/change-kb/kb/1/part-${i + 1}?X-Amz-Signature=s${i}`,
    )
    handler = (call) => {
      if (call.url === '/api/kb/upload/init') {
        return {
          status: 200,
          body: { uploadId: 'u_1', objectKey: 'kb/1/u_1.txt', chunks: 5, chunkUploadUrls: urls },
        }
      }
      // 模拟：请求在响应途中断掉，但对象其实已经写进对象存储
      if (call.method === 'PUT') return { status: 403, body: '' }
      if (call.url === '/api/kb/upload/complete') {
        return { status: 202, body: { documentId: 88, status: 'PROCESSING' } }
      }
      throw new Error(`没准备：${call.method} ${call.url}`)
    }

    const err = await uploadDocument(1, file, { chunkSize: 2 }).catch((e: unknown) => e)

    expect(err).toBeInstanceOf(KbChunkUploadError)
    const uploadErr = err as KbChunkUploadError
    // 仍然抛原始错误，但把收尾状态带出去：界面据此按列表状态展示，不误报失败
    expect(uploadErr.message).toContain('分片上传失败')
    expect(uploadErr.cleanupDocumentId).toBe(88)
    expect(uploadErr.cleanupStatus).toBe('PROCESSING')
  })

  it('地址数量与 chunks 对不上时不上传任何分片', async () => {
    handler = (call) => {
      if (call.url === '/api/kb/upload/init') {
        return {
          status: 200,
          body: {
            uploadId: 'u_bad',
            objectKey: 'kb/1/u_bad.txt',
            chunks: 3,
            chunkUploadUrls: ['https://minio.test/part-1', 'https://minio.test/part-2'],
          },
        }
      }
      throw new Error('分片信息不一致时不应该再发请求')
    }
    const err = await uploadDocument(1, new File(['x'], 'a.txt', { type: 'text/plain' })).catch(
      (e: unknown) => e,
    )
    expect((err as Error).message).toContain('分片信息不一致')
    expect(calls).toHaveLength(1)
  })

  it('上传前校验不通过时一个请求都不发', async () => {
    const err = await uploadDocument(1, new File(['x'], 'a.exe')).catch((e: unknown) => e)
    expect((err as Error).message).toContain('不支持')
    expect(calls).toHaveLength(0)
  })

  it('init 被后端拒绝时把 {error} 原样带出来（不发分片）', async () => {
    handler = () => ({ status: 403, body: { error: '没有权限向这个知识库上传文档' } })
    const err = await uploadDocument(1, new File(['x'], 'a.pdf', { type: 'application/pdf' })).catch(
      (e: unknown) => e,
    )
    expect(err).toBeInstanceOf(ApiError)
    expect((err as Error).message).toBe('没有权限向这个知识库上传文档')
    expect(calls).toHaveLength(1)
  })
})
