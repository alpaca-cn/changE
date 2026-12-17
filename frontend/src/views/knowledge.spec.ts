import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { installFetchMock } from '../api/__testing__/fetch-mock'
import { KB_MAX_FILE_BYTES, type KbDocument, type KbLibrary } from '../api/knowledge'
import KnowledgeView from './KnowledgeView.vue'

/**
 * 知识库页的交互测试。
 *
 * 与其它 view spec 同一套替身：`installFetchMock` 把裸 `fetch` 换成一个按「方法 + 路径」
 * 分派的假后端。它不记录 headers（分片直传「不带 Authorization」那条契约由
 * `api/knowledge.spec.ts` 的原始 fetch 替身钉住），这里只验页面行为：
 * 列表、新建、校验、上传进度、轮询、删除确认、检索。
 */
const invokeMock = installFetchMock()

interface Req {
  method: string
  path: string
  body?: string
}

type Payload = { status: number; body: unknown }
type Reply = Payload | 'reject' | (() => Payload | Promise<Payload>)
type Matcher = string | ((r: Req) => boolean)
type Rule = [Matcher, Reply]

interface Deferred<T> {
  promise: Promise<T>
  resolve: (value: T) => void
}

function deferred<T>(): Deferred<T> {
  let resolve!: (value: T) => void
  const promise = new Promise<T>((res) => {
    resolve = res
  })
  return { promise, resolve }
}

/** 「方法 + 路径」精确匹配；path 后允许带查询串。 */
const on = (method: string, path: string) => (r: Req) =>
  r.method === method && (r.path === path || r.path.startsWith(`${path}?`))

const isChunkPut = (r: Req) => r.method === 'PUT' && r.path.startsWith('https://upload.example/')

function dispatch(rules: Rule[]) {
  invokeMock.mockReset()
  invokeMock.mockImplementation(async (_cmd: unknown, args: unknown) => {
    const req = args as Req
    for (const [matcher, reply] of rules) {
      const hit =
        typeof matcher === 'function'
          ? matcher(req)
          : req.path === matcher || req.path.startsWith(`${matcher}?`)
      if (!hit) continue
      if (reply === 'reject') throw new Error('连不上后端 127.0.0.1:1：拒绝连接')
      const resolved = typeof reply === 'function' ? await reply() : reply
      return {
        status: resolved.status,
        body: typeof resolved.body === 'string' ? resolved.body : JSON.stringify(resolved.body),
      }
    }
    throw new Error(`测试没有为 ${req.method} ${req.path} 准备应答`)
  })
}

const PUBLIC_LIB: KbLibrary = {
  id: 1,
  name: '公共健身知识',
  visibility: 'PUBLIC',
  description: '管理员整理的训练与营养常识',
  docCount: 24,
  docReady: 24,
  docFailed: 0,
}

const PRIVATE_LIB: KbLibrary = {
  id: 3,
  name: '我的体检报告',
  visibility: 'PRIVATE',
  description: '2026 年体检',
  docCount: 2,
  docReady: 1,
  docFailed: 1,
}

const READY_DOC: KbDocument = {
  id: 88,
  fileName: '体检报告.pdf',
  fileSize: 5242880,
  contentType: 'application/pdf',
  status: 'READY',
  chunkCount: 17,
  error: null,
  createdAt: '2026-12-11T15:00:00',
}

const FAILED_DOC: KbDocument = {
  id: 89,
  fileName: '午餐.jpg',
  fileSize: 1048576,
  contentType: 'image/jpeg',
  status: 'FAILED',
  chunkCount: 0,
  error: 'OCR 超时，请重试',
  createdAt: '2026-12-11T15:05:00',
}

const PROCESSING_DOC: KbDocument = {
  id: 90,
  fileName: '训练笔记.txt',
  fileSize: 2597152,
  contentType: 'text/plain',
  status: 'PROCESSING',
  chunkCount: 0,
  error: null,
  createdAt: '2026-12-16T10:00:00',
}

function docPage(items: KbDocument[], total = items.length, page = 1) {
  return { items, total, page, size: 20 }
}

function baseRules(overrides: Rule[] = []): Rule[] {
  return [
    ...overrides,
    [on('GET', '/api/kb/libraries'), { status: 200, body: [PUBLIC_LIB, PRIVATE_LIB] }],
    [on('GET', '/api/kb/libraries/1/documents'), { status: 200, body: docPage([READY_DOC, FAILED_DOC]) }],
    [on('GET', '/api/kb/libraries/3/documents'), { status: 200, body: docPage([FAILED_DOC]) }],
  ]
}

function reqs(): Req[] {
  return invokeMock.mock.calls.map((c) => c[1] as unknown as Req)
}

function paths(): string[] {
  return reqs().map((r) => r.path)
}

function jsonBody(r: Req): Record<string, unknown> {
  return JSON.parse(r.body ?? '{}') as Record<string, unknown>
}

let active: { unmount(): void } | null = null

async function mountKb(rules: Rule[] = baseRules()) {
  dispatch(rules)
  const wrapper = mount(KnowledgeView)
  active = wrapper
  await flushPromises()
  return wrapper
}

/** 实时等待一个条件成立（只用于不启用 fake timers 的用例）。 */
async function until(condition: () => boolean, label: string) {
  for (let i = 0; i < 200; i++) {
    if (condition()) return
    await new Promise((resolve) => setTimeout(resolve, 0))
  }
  throw new Error(`等待超时：${label}`)
}

/** 模拟用户在隐藏的 file input 里选了一个文件。jsdom 的 input.files 是只读的，只能重定义。 */
async function pick(w: Awaited<ReturnType<typeof mountKb>>, file: File) {
  const input = w.find('.file-input')
  Object.defineProperty(input.element, 'files', { value: [file], configurable: true })
  await input.trigger('change')
  await flushPromises()
}

beforeEach(() => {
  invokeMock.reset()
  invokeMock.mockReset()
})

afterEach(() => {
  // 卸载会停掉轮询定时器；不卸载的话，一个用例留下的 1.8s 定时器会漏进下一个用例。
  active?.unmount()
  active = null
  vi.useRealTimers()
  vi.restoreAllMocks()
  invokeMock.reset()
  invokeMock.mockReset()
})

describe('知识库页 · 列表与加载', () => {
  it('显示公共/私有标识与文档/就绪/失败统计，默认选中第一个库并拉文档', async () => {
    const w = await mountKb()

    const libs = w.findAll('.lib')
    expect(libs).toHaveLength(2)
    expect(libs[0].text()).toContain('公共健身知识')
    expect(libs[0].text()).toContain('公共')
    expect(libs[0].text()).toContain('24 个文档')
    expect(libs[0].text()).toContain('就绪 24')
    expect(libs[0].text()).toContain('失败 0')
    expect(libs[1].text()).toContain('我的体检报告')
    expect(libs[1].text()).toContain('私有')
    expect(libs[1].text()).toContain('2 个文档')
    expect(libs[1].text()).toContain('就绪 1')
    expect(libs[1].text()).toContain('失败 1')
    expect(libs[0].classes()).toContain('active')

    // 主区是选中的第一个库
    const head = w.find('.lib-head').text()
    expect(head).toContain('公共健身知识')
    expect(head).toContain('管理员整理的训练与营养常识')
    expect(head).toContain('就绪 24')
    expect(paths()).toContain('/api/kb/libraries/1/documents?page=1&size=20')

    const rows = w.findAll('.doc-row')
    expect(rows).toHaveLength(2)
    // 状态中文标签 + 分片数 + 时间 + 大小
    expect(rows[0].text()).toContain('体检报告.pdf')
    expect(rows[0].text()).toContain('已就绪')
    expect(rows[0].find('.doc-chunks').text()).toBe('17')
    expect(rows[0].find('.doc-time').text()).toBe('2026-12-11 15:00')
    expect(rows[0].text()).toContain('5.0 MB')
    // 失败文档必须把原因显示出来，而不是只有一个「失败」标签
    expect(rows[1].text()).toContain('午餐.jpg')
    expect(rows[1].text()).toContain('失败')
    expect(rows[1].find('.doc-error').text()).toBe('OCR 超时，请重试')
  })

  it('没有任何知识库时显示引导文案，不拉文档列表', async () => {
    const w = await mountKb([[on('GET', '/api/kb/libraries'), { status: 200, body: [] }]])
    expect(w.find('.placeholder').text()).toContain('还没有知识库')
    expect(w.findAll('.lib')).toHaveLength(0)
    // 新建表单照样在，用户的第一条路就是建一个
    expect(w.find('.new-lib-form').exists()).toBe(true)
    expect(paths().some((p) => p.includes('/documents'))).toBe(false)
  })

  it('列表加载失败显示后端 {error}，点重试恢复', async () => {
    let attempt = 0
    const w = await mountKb([
      [
        on('GET', '/api/kb/libraries'),
        () => {
          attempt += 1
          if (attempt === 1) return { status: 500, body: { error: '知识库服务暂时不可用' } }
          return { status: 200, body: [PUBLIC_LIB] }
        },
      ],
      [on('GET', '/api/kb/libraries/1/documents'), { status: 200, body: docPage([READY_DOC]) }],
    ])

    expect(w.find('.libs-error').text()).toContain('知识库服务暂时不可用')
    expect(w.find('.placeholder').text()).toContain('知识库列表没有加载出来')

    await w.find('.retry-link').trigger('click')
    await flushPromises()

    expect(w.find('.libs-error').exists()).toBe(false)
    expect(w.findAll('.lib')).toHaveLength(1)
    expect(w.find('.lib-head').text()).toContain('公共健身知识')
    expect(w.findAll('.doc-row')).toHaveLength(1)
  })

  it('文档列表加载失败显示后端 {error}，点重试恢复', async () => {
    let attempt = 0
    const w = await mountKb([
      [on('GET', '/api/kb/libraries'), { status: 200, body: [PUBLIC_LIB] }],
      [
        on('GET', '/api/kb/libraries/1/documents'),
        () => {
          attempt += 1
          if (attempt === 1) return { status: 500, body: { error: '文档表读取失败' } }
          return { status: 200, body: docPage([READY_DOC]) }
        },
      ],
    ])

    expect(w.find('.docs-error').text()).toContain('文档表读取失败')
    // 出错时不能同时显示「还没有文档」——那是在骗用户
    expect(w.find('.docs-empty').exists()).toBe(false)
    expect(w.find('.doc-row').exists()).toBe(false)

    await w.find('.docs-retry').trigger('click')
    await flushPromises()

    expect(w.find('.docs-error').exists()).toBe(false)
    expect(w.findAll('.doc-row')).toHaveLength(1)
  })

  it('文档超过一页时显示翻页控件，上一页/下一页请求带对应页码', async () => {
    const firstPage: KbDocument[] = Array.from({ length: 20 }, (_, i) => ({
      ...READY_DOC,
      id: 100 + i,
      fileName: `笔记-${i + 1}.txt`,
      chunkCount: i,
    }))
    const lastDoc: KbDocument = { ...READY_DOC, id: 200, fileName: '最后一篇.txt', chunkCount: 3 }
    const w = await mountKb([
      [on('GET', '/api/kb/libraries'), { status: 200, body: [PUBLIC_LIB] }],
      [
        (r) => r.method === 'GET' && r.path === '/api/kb/libraries/1/documents?page=1&size=20',
        { status: 200, body: docPage(firstPage, 21, 1) },
      ],
      [
        (r) => r.method === 'GET' && r.path === '/api/kb/libraries/1/documents?page=2&size=20',
        { status: 200, body: docPage([lastDoc], 21, 2) },
      ],
    ])

    expect(w.find('.pager-info').text()).toBe('第 1 / 2 页')
    expect(w.find('.pager-prev').attributes('disabled')).toBeDefined()
    expect(w.find('.doc-row').text()).toContain('笔记-1.txt')

    await w.find('.pager-next').trigger('click')
    await flushPromises()
    expect(w.find('.pager-info').text()).toBe('第 2 / 2 页')
    expect(w.findAll('.doc-row')).toHaveLength(1)
    expect(w.find('.doc-row').text()).toContain('最后一篇.txt')
    expect(w.find('.pager-next').attributes('disabled')).toBeDefined()

    await w.find('.pager-prev').trigger('click')
    await flushPromises()
    expect(w.find('.pager-info').text()).toBe('第 1 / 2 页')
    expect(w.findAll('.doc-row')).toHaveLength(20)
  })
})

describe('知识库页 · 轮询与切库', () => {
  it('有处理中的文档时每 2 秒刷新一次；全部就绪后停止并刷新库统计', async () => {
    vi.useFakeTimers()
    let docs = docPage([{ ...PROCESSING_DOC, chunkCount: 0 }])
    let libs: KbLibrary[] = [
      { ...PUBLIC_LIB, description: null, docCount: 1, docReady: 0, docFailed: 0 },
    ]
    const w = await mountKb([
      [on('GET', '/api/kb/libraries'), () => ({ status: 200, body: libs })],
      [on('GET', '/api/kb/libraries/1/documents'), () => ({ status: 200, body: docs })],
    ])

    expect(w.find('.doc-row').text()).toContain('处理中')
    expect(w.find('.polling').exists()).toBe(true)
    expect(w.find('.polling').text()).toContain('自动刷新')
    expect(paths().filter((p) => p.startsWith('/api/kb/libraries/1/documents'))).toHaveLength(1)

    // 第一次轮询：文档处理完，库统计也跟着变
    docs = docPage([{ ...PROCESSING_DOC, status: 'READY', chunkCount: 12 }])
    libs = [{ ...libs[0], docReady: 1 }]
    await vi.advanceTimersByTimeAsync(2000)
    await flushPromises()

    expect(w.find('.doc-row').text()).toContain('已就绪')
    expect(w.find('.doc-row').find('.doc-chunks').text()).toBe('12')
    expect(w.find('.polling').exists()).toBe(false)
    expect(w.find('.lib').text()).toContain('就绪 1')
    // 文档：初始 1 次 + 轮询 1 次；库：初始 1 次 + 处理结束后的统计刷新 1 次
    expect(paths().filter((p) => p.startsWith('/api/kb/libraries/1/documents'))).toHaveLength(2)
    expect(paths().filter((p) => p === '/api/kb/libraries')).toHaveLength(2)

    // 再等两个周期：已经没有任何处理中的文档，不能再打接口
    await vi.advanceTimersByTimeAsync(5000)
    await flushPromises()
    expect(paths().filter((p) => p.startsWith('/api/kb/libraries/1/documents'))).toHaveLength(2)
    expect(paths().filter((p) => p === '/api/kb/libraries')).toHaveLength(2)
  })

  it('处理中的文档持续存在时会继续轮询（不是只刷一次）', async () => {
    vi.useFakeTimers()
    const docsState = docPage([PROCESSING_DOC])
    const w = await mountKb([
      [on('GET', '/api/kb/libraries'), { status: 200, body: [{ ...PUBLIC_LIB, docCount: 1, docReady: 0, docFailed: 0 }] }],
      [on('GET', '/api/kb/libraries/1/documents'), { status: 200, body: docsState }],
    ])

    await vi.advanceTimersByTimeAsync(2000)
    await flushPromises()
    await vi.advanceTimersByTimeAsync(2000)
    await flushPromises()
    await vi.advanceTimersByTimeAsync(2000)
    await flushPromises()

    expect(paths().filter((p) => p.startsWith('/api/kb/libraries/1/documents'))).toHaveLength(4)
    expect(w.find('.polling').exists()).toBe(true)
  })

  it('切到另一个知识库后停掉上一个库的轮询', async () => {
    vi.useFakeTimers()
    const w = await mountKb([
      [
        on('GET', '/api/kb/libraries'),
        { status: 200, body: [{ ...PUBLIC_LIB, docCount: 1, docReady: 0, docFailed: 0 }, PRIVATE_LIB] },
      ],
      [on('GET', '/api/kb/libraries/1/documents'), { status: 200, body: docPage([PROCESSING_DOC]) }],
      [on('GET', '/api/kb/libraries/3/documents'), { status: 200, body: docPage([FAILED_DOC]) }],
    ])

    // 先确认库 1 的定时器真的在跑
    await vi.advanceTimersByTimeAsync(2000)
    await flushPromises()
    expect(paths().filter((p) => p.startsWith('/api/kb/libraries/1/documents'))).toHaveLength(2)

    // 切到库 2（文档都处于终态）
    await w.findAll('.lib')[1].trigger('click')
    await flushPromises()

    expect(w.find('.lib-head').text()).toContain('我的体检报告')
    expect(w.find('.doc-row').text()).toContain('午餐.jpg')
    expect(w.find('.polling').exists()).toBe(false)
    expect(w.findAll('.lib')[1].classes()).toContain('active')
    expect(w.findAll('.lib')[0].classes()).not.toContain('active')

    const lib1Before = paths().filter((p) => p.startsWith('/api/kb/libraries/1/documents')).length
    await vi.advanceTimersByTimeAsync(5000)
    await flushPromises()
    // 旧库的轮询必须停；新库没有处理中的文档，也不该轮询
    expect(paths().filter((p) => p.startsWith('/api/kb/libraries/1/documents'))).toHaveLength(lib1Before)
    expect(paths().filter((p) => p.startsWith('/api/kb/libraries/3/documents'))).toHaveLength(1)
  })

  it('卸载页面后轮询停止（不留在后台继续打接口）', async () => {
    vi.useFakeTimers()
    const w = await mountKb([
      [on('GET', '/api/kb/libraries'), { status: 200, body: [PUBLIC_LIB] }],
      [on('GET', '/api/kb/libraries/1/documents'), { status: 200, body: docPage([PROCESSING_DOC]) }],
    ])

    await vi.advanceTimersByTimeAsync(2000)
    await flushPromises()
    expect(paths().filter((p) => p.startsWith('/api/kb/libraries/1/documents'))).toHaveLength(2)

    w.unmount()
    active = null
    await vi.advanceTimersByTimeAsync(6000)
    await flushPromises()

    expect(paths().filter((p) => p.startsWith('/api/kb/libraries/1/documents'))).toHaveLength(2)
    expect(paths().filter((p) => p === '/api/kb/libraries')).toHaveLength(1)
  })

  it('切库后上一个库迟到的轮询响应不会覆盖当前库的文档', async () => {
    vi.useFakeTimers()
    const latePoll = deferred<Payload>()
    let lib1DocsCalls = 0
    const otherDoc: KbDocument = {
      id: 77,
      fileName: '另一份笔记.txt',
      fileSize: 100,
      contentType: 'text/plain',
      status: 'READY',
      chunkCount: 3,
      error: null,
      createdAt: '2026-12-15T09:00:00',
    }
    const w = await mountKb([
      [
        on('GET', '/api/kb/libraries'),
        { status: 200, body: [{ ...PUBLIC_LIB, docCount: 1, docReady: 0, docFailed: 0 }, PRIVATE_LIB] },
      ],
      [
        on('GET', '/api/kb/libraries/1/documents'),
        () => {
          lib1DocsCalls += 1
          if (lib1DocsCalls === 1) return { status: 200, body: docPage([PROCESSING_DOC]) }
          // 第二次（轮询）先挂住，等切库之后再回来
          return latePoll.promise
        },
      ],
      [on('GET', '/api/kb/libraries/3/documents'), { status: 200, body: docPage([otherDoc]) }],
    ])

    expect(w.find('.doc-row').text()).toContain('训练笔记.txt')

    // 第一次轮询发出去，响应挂住
    await vi.advanceTimersByTimeAsync(2000)
    await flushPromises()
    expect(lib1DocsCalls).toBe(2)

    // 轮询还在路上时切到库 2
    await w.findAll('.lib')[1].trigger('click')
    await flushPromises()
    expect(w.find('.doc-row').text()).toContain('另一份笔记.txt')
    expect(w.find('.doc-row').text()).not.toContain('训练笔记')

    // 旧响应这时才回来：不能把库 2 的列表冲掉
    latePoll.resolve({
      status: 200,
      body: docPage([{ ...PROCESSING_DOC, status: 'READY', chunkCount: 99 }]),
    })
    await flushPromises()

    expect(w.find('.lib-head').text()).toContain('我的体检报告')
    expect(w.find('.doc-row').text()).toContain('另一份笔记.txt')
    expect(w.find('.doc-row').text()).not.toContain('训练笔记')
    expect(w.find('.polling').exists()).toBe(false)
  })
})

describe('知识库页 · 新建知识库', () => {
  it('填名称/可见性/描述后提交：POST 正确、自动选中新库、表单清空', async () => {
    let libs: KbLibrary[] = [PUBLIC_LIB]
    const created: KbLibrary = {
      id: 9,
      name: '我的训练笔记',
      visibility: 'PRIVATE',
      description: '深蹲与硬拉的动作要点',
      docCount: 0,
      docReady: 0,
      docFailed: 0,
    }
    const w = await mountKb([
      [on('GET', '/api/kb/libraries'), () => ({ status: 200, body: libs })],
      [
        on('POST', '/api/kb/libraries'),
        () => {
          libs = [...libs, created]
          return {
            status: 201,
            body: {
              id: 9,
              name: '我的训练笔记',
              visibility: 'PRIVATE',
              docCount: 0,
              createdAt: '2026-12-16T10:00:00',
            },
          }
        },
      ],
      [on('GET', '/api/kb/libraries/1/documents'), { status: 200, body: docPage([READY_DOC]) }],
      [on('GET', '/api/kb/libraries/9/documents'), { status: 200, body: docPage([]) }],
    ])

    await w.find('.new-name').setValue('  我的训练笔记  ')
    await w.find('.new-visibility').setValue('PRIVATE')
    await w.find('.new-description').setValue('深蹲与硬拉的动作要点')
    await w.find('.new-lib-form').trigger('submit')
    await flushPromises()

    const post = reqs().find((r) => r.method === 'POST' && r.path === '/api/kb/libraries')!
    expect(jsonBody(post)).toEqual({
      name: '我的训练笔记',
      visibility: 'PRIVATE',
      description: '深蹲与硬拉的动作要点',
    })

    // 建完自动选中并加载文档（空状态）
    const libsShown = w.findAll('.lib')
    expect(libsShown).toHaveLength(2)
    expect(libsShown[1].classes()).toContain('active')
    expect(w.find('.lib-head').text()).toContain('我的训练笔记')
    expect(w.find('.docs-empty').text()).toContain('还没有文档')
    expect(paths()).toContain('/api/kb/libraries/9/documents?page=1&size=20')

    // 表单清空，下一步可以直接传文件
    expect((w.find('.new-name').element as HTMLInputElement).value).toBe('')
    expect((w.find('.new-description').element as HTMLInputElement).value).toBe('')
  })

  it('普通用户选 PUBLIC 被后端 403：显示 {error}、保留表单、不虚构新库', async () => {
    const w = await mountKb(
      baseRules([[on('POST', '/api/kb/libraries'), { status: 403, body: { error: '只有管理员可以创建公共知识库' } }]]),
    )

    await w.find('.new-name').setValue('公共营养库')
    await w.find('.new-visibility').setValue('PUBLIC')
    await w.find('.new-lib-form').trigger('submit')
    await flushPromises()

    expect(w.find('.create-error').text()).toContain('只有管理员可以创建公共知识库')
    // 表单保留，改一下可见性就能重试，不用重填
    expect((w.find('.new-name').element as HTMLInputElement).value).toBe('公共营养库')
    expect((w.find('.new-visibility').element as HTMLSelectElement).value).toBe('PUBLIC')
    expect(w.findAll('.lib')).toHaveLength(2)
    // 失败时不应刷新列表、也不应去拉不存在的库的文档
    // 只数 GET 列表；POST 的路径也是 /api/kb/libraries
    expect(reqs().filter((r) => r.method === 'GET' && r.path === '/api/kb/libraries')).toHaveLength(1)
  })

  it('名称为空时本地拦下，不发 POST', async () => {
    const w = await mountKb()
    await w.find('.new-lib-form').trigger('submit')
    await flushPromises()
    expect(w.find('.create-error').text()).toContain('名称不能为空')
    expect(reqs().some((r) => r.method === 'POST' && r.path === '/api/kb/libraries')).toBe(false)
  })
})

describe('知识库页 · 上传', () => {
  it('不支持的类型在前端就被拒绝：显示原因、不发 init / PUT', async () => {
    const w = await mountKb()
    await pick(w, new File(['x'], '病毒.exe', { type: 'application/octet-stream' }))

    const error = w.find('.upload-error').text()
    expect(error).toContain('不支持')
    expect(error).toContain('exe')
    expect(error).toContain('pdf / docx / txt')
    expect(reqs().some((r) => r.path === '/api/kb/upload/init')).toBe(false)
    expect(reqs().some((r) => r.method === 'PUT')).toBe(false)
    expect(w.find('.progress-track').exists()).toBe(false)
  })

  it('超过 20 MB 的文件被前端拒绝', async () => {
    const w = await mountKb()
    const file = new File(['x'], '太大.pdf', { type: 'application/pdf' })
    Object.defineProperty(file, 'size', { value: KB_MAX_FILE_BYTES + 1, configurable: true })
    await pick(w, file)

    expect(w.find('.upload-error').text()).toContain('20 MB')
    expect(reqs().some((r) => r.path === '/api/kb/upload/init')).toBe(false)
  })

  it('上传被后端拒绝时显示 {error}，按钮恢复可用，不发 PUT', async () => {
    const w = await mountKb(
      baseRules([
        [on('GET', '/api/kb/libraries/1/documents'), { status: 200, body: docPage([]) }],
        [on('POST', '/api/kb/upload/init'), { status: 403, body: { error: '这个知识库是只读的，不能上传' } }],
      ]),
    )
    await pick(w, new File(['x'], '笔记.txt', { type: 'text/plain' }))

    expect(w.find('.upload-error').text()).toContain('这个知识库是只读的，不能上传')
    expect(w.find('.progress-track').exists()).toBe(false)
    expect(w.find('.upload-btn').attributes('disabled')).toBeUndefined()
    expect(reqs().some((r) => r.method === 'PUT')).toBe(false)
  })

  it('分片上传：进度 0→33→67→100，完成后刷新文档列表并开始轮询', async () => {
    const baseLib: KbLibrary = { ...PUBLIC_LIB, description: null, docCount: 0, docReady: 0, docFailed: 0 }
    let libs: KbLibrary[] = [baseLib]
    let docs: KbDocument[] = []
    const putGates: Deferred<Payload>[] = []
    const completeGate = deferred<Payload>()
    const urls = [
      'https://upload.example/kb/1/part-1?X-Amz-Signature=a',
      'https://upload.example/kb/1/part-2?X-Amz-Signature=b',
      'https://upload.example/kb/1/part-3?X-Amz-Signature=c',
    ]

    const w = await mountKb([
      [on('GET', '/api/kb/libraries'), () => ({ status: 200, body: libs })],
      [on('GET', '/api/kb/libraries/1/documents'), () => ({ status: 200, body: docPage(docs) })],
      [
        on('POST', '/api/kb/upload/init'),
        { status: 200, body: { uploadId: 'u_1', objectKey: 'kb/1/u_1.txt', chunks: 3, chunkUploadUrls: urls } },
      ],
      [
        isChunkPut,
        () => {
          const gate = deferred<Payload>()
          putGates.push(gate)
          return gate.promise
        },
      ],
      [
        on('POST', '/api/kb/upload/complete'),
        () => {
          docs = [PROCESSING_DOC]
          libs = [{ ...baseLib, docCount: 1 }]
          return completeGate.promise
        },
      ],
    ])

    // 12.5 MB 的 txt → 5 MiB 分片 × 3（5 + 5 + 2.5；MinIO compose 要求非末片 ≥5 MiB）
    const file = new File([new Uint8Array(12 * 1024 * 1024 + 500_000)], '训练笔记.txt', {
      type: 'text/plain',
    })
    expect(file.size).toBe(13_082_912)
    await pick(w, file)

    // init 已发出，3 个分片 PUT 都挂在路上
    await until(() => putGates.length === 3, '3 个分片 PUT 发出')
    const initCall = reqs().find((r) => r.path === '/api/kb/upload/init')!
    expect(jsonBody(initCall)).toEqual({
      libraryId: 1,
      fileName: '训练笔记.txt',
      fileSize: 13_082_912,
      contentType: 'text/plain',
      chunkSize: 5 * 1024 * 1024,
    })
    const puts = reqs().filter((r) => r.method === 'PUT')
    expect(puts).toHaveLength(3)
    // 预签名 URL 原样使用，不加任何参数
    expect(puts.map((r) => r.path).sort()).toEqual([...urls].sort())

    // 上传中：按钮禁用、进度 0%
    expect(w.find('.upload-btn').attributes('disabled')).toBeDefined()
    expect(w.find('.progress-track').exists()).toBe(true)
    expect(w.find('.up-pct').text()).toBe('0%')
    expect(w.find('.progress-bar').attributes('style')).toContain('width: 0%')
    expect(w.find('.up-name').text()).toBe('训练笔记.txt')

    // 放行第 1 片 → 33%
    putGates[0].resolve({ status: 200, body: '' })
    await flushPromises()
    expect(w.find('.up-pct').text()).toBe('33%')
    expect(w.find('.progress-bar').attributes('style')).toContain('width: 33%')

    // 放行第 2 片 → 67%
    putGates[1].resolve({ status: 200, body: '' })
    await flushPromises()
    expect(w.find('.up-pct').text()).toBe('67%')

    // 放行第 3 片 → 100%，进入 complete（先挂住，验证 100% 这一帧）
    putGates[2].resolve({ status: 200, body: '' })
    await until(() => reqs().some((r) => r.path === '/api/kb/upload/complete'), 'complete 发出')
    await flushPromises()
    expect(w.find('.up-pct').text()).toBe('100%')
    expect(w.find('.progress-bar').attributes('style')).toContain('width: 100%')
    expect(w.find('.upload-card').text()).toContain('分片已传完，正在提交处理')

    // complete 返回 202 PROCESSING → 刷新列表、提示、开始轮询
    completeGate.resolve({ status: 202, body: { documentId: 90, status: 'PROCESSING' } })
    await until(() => w.findAll('.doc-row').length === 1, '文档列表刷新')
    await flushPromises()

    expect(w.find('.upload-notice').text()).toContain('正在后台处理')
    expect(w.find('.upload-error').exists()).toBe(false)
    expect(w.find('.doc-row').text()).toContain('训练笔记.txt')
    expect(w.find('.doc-row').text()).toContain('处理中')
    expect(w.find('.polling').exists()).toBe(true)
    // 上传结束：进度条收起、按钮恢复
    expect(w.find('.progress-track').exists()).toBe(false)
    expect(w.find('.upload-btn').attributes('disabled')).toBeUndefined()
    // 完成后刷新过文档列表与库统计
    expect(paths().filter((p) => p.startsWith('/api/kb/libraries/1/documents')).length).toBeGreaterThanOrEqual(2)
    expect(paths().filter((p) => p === '/api/kb/libraries').length).toBeGreaterThanOrEqual(2)
  })

  it('complete 直接回 202 + FAILED 时按失败提示，并显示文档列表里的错误原因', async () => {
    const baseLib: KbLibrary = { ...PUBLIC_LIB, description: null, docCount: 0, docReady: 0, docFailed: 0 }
    let libs: KbLibrary[] = [baseLib]
    let docs: KbDocument[] = []
    const failedDoc: KbDocument = {
      id: 91,
      fileName: '坏文件.pdf',
      fileSize: 100,
      contentType: 'application/pdf',
      status: 'FAILED',
      chunkCount: 0,
      error: '合并分片失败：对象不存在',
      createdAt: '2026-12-16T10:00:00',
    }
    const w = await mountKb([
      [on('GET', '/api/kb/libraries'), () => ({ status: 200, body: libs })],
      [on('GET', '/api/kb/libraries/1/documents'), () => ({ status: 200, body: docPage(docs) })],
      [
        on('POST', '/api/kb/upload/init'),
        { status: 200, body: { uploadId: 'u_bad', objectKey: 'kb/1/u_bad.pdf', chunks: 1, chunkUploadUrls: ['https://upload.example/kb/1/part-1?X-Amz-Signature=z'] } },
      ],
      [isChunkPut, { status: 200, body: '' }],
      [
        on('POST', '/api/kb/upload/complete'),
        () => {
          docs = [failedDoc]
          libs = [{ ...baseLib, docCount: 1, docFailed: 1 }]
          return { status: 202, body: { documentId: 91, status: 'FAILED' } }
        },
      ],
    ])

    await pick(w, new File(['x'], '坏文件.pdf', { type: 'application/pdf' }))
    await until(() => w.findAll('.doc-row').length === 1, '文档列表刷新')
    await flushPromises()

    // 合并失败不是成功：不能只给一句「正在后台处理」
    expect(w.find('.upload-error').text()).toContain('后端处理失败')
    expect(w.find('.upload-notice').exists()).toBe(false)
    expect(w.find('.doc-row').text()).toContain('失败')
    expect(w.find('.doc-row .doc-error').text()).toBe('合并分片失败：对象不存在')
    // 没有处理中的文档 → 不轮询
    expect(w.find('.polling').exists()).toBe(false)
  })

  it('分片失败且后端收尾为 FAILED：刷新列表显示失败记录，提示注明可在列表删除', async () => {
    const baseLib: KbLibrary = { ...PUBLIC_LIB, description: null, docCount: 0, docReady: 0, docFailed: 0 }
    let libs: KbLibrary[] = [baseLib]
    let docs: KbDocument[] = []
    const failedDoc: KbDocument = {
      id: 91,
      fileName: '坏文件.pdf',
      fileSize: 100,
      contentType: 'application/pdf',
      status: 'FAILED',
      chunkCount: 0,
      error: '合并分片失败：分片不存在',
      createdAt: '2026-12-16T10:00:00',
    }
    const w = await mountKb([
      [on('GET', '/api/kb/libraries'), () => ({ status: 200, body: libs })],
      [on('GET', '/api/kb/libraries/1/documents'), () => ({ status: 200, body: docPage(docs) })],
      [
        on('POST', '/api/kb/upload/init'),
        {
          status: 200,
          body: {
            uploadId: 'u_bad',
            objectKey: 'kb/1/u_bad.pdf',
            chunks: 1,
            chunkUploadUrls: ['https://upload.example/kb/1/part-1?X-Amz-Signature=z'],
          },
        },
      ],
      [
        isChunkPut,
        {
          status: 403,
          body: '<Error><Code>SignatureDoesNotMatch</Code><Message>签名已过期</Message></Error>',
        },
      ],
      [
        on('POST', '/api/kb/upload/complete'),
        () => {
          docs = [failedDoc]
          libs = [{ ...baseLib, docCount: 1, docFailed: 1 }]
          return { status: 202, body: { documentId: 91, status: 'FAILED' } }
        },
      ],
    ])

    await pick(w, new File(['x'], '坏文件.pdf', { type: 'application/pdf' }))
    await until(
      () => w.find('.upload-error').exists() && w.findAll('.doc-row').length === 1,
      '失败提示与失败记录出现',
    )
    await flushPromises()

    // 原始分片错误 + 「已标记失败、可在列表删除」的收尾提示
    const error = w.find('.upload-error').text()
    expect(error).toContain('上传失败：')
    expect(error).toContain('签名已过期')
    expect(error).toContain('这条记录已标记为失败，可在列表中删除')
    expect(w.find('.upload-notice').exists()).toBe(false)

    // 列表里能看到这条失败记录与后端写的原因，并且能删
    const row = w.find('.doc-row')
    expect(row.text()).toContain('坏文件.pdf')
    expect(row.text()).toContain('失败')
    expect(row.find('.doc-error').text()).toBe('合并分片失败：分片不存在')
    expect(row.find('.doc-delete').exists()).toBe(true)
    // FAILED 是终态：不轮询；进度条收起、按钮恢复
    expect(w.find('.polling').exists()).toBe(false)
    expect(w.find('.progress-track').exists()).toBe(false)
    expect(w.find('.upload-btn').attributes('disabled')).toBeUndefined()
    // 分片只发一次；best-effort complete 一次；失败后刷新了文档列表与库统计
    expect(reqs().filter((r) => r.method === 'PUT')).toHaveLength(1)
    expect(reqs().filter((r) => r.path === '/api/kb/upload/complete')).toHaveLength(1)
    expect(paths().filter((p) => p.startsWith('/api/kb/libraries/1/documents'))).toHaveLength(2)
    expect(paths().filter((p) => p === '/api/kb/libraries')).toHaveLength(2)
  })

  const recoveredCases: Array<{
    status: 'PROCESSING' | 'READY'
    label: string
    pending: boolean
  }> = [
    { status: 'PROCESSING', label: '处理中', pending: true },
    { status: 'READY', label: '已就绪', pending: false },
  ]

  it.each(recoveredCases)(
    '分片报错但收尾后文档已完整到达（$status）：按列表状态展示，不显示红色失败',
    async ({ status, label, pending }) => {
      const baseLib: KbLibrary = { ...PUBLIC_LIB, description: null, docCount: 0, docReady: 0, docFailed: 0 }
      let libs: KbLibrary[] = [baseLib]
      let docs: KbDocument[] = []
      const doc: KbDocument = {
        ...PROCESSING_DOC,
        id: 92,
        fileName: '训练笔记.txt',
        status,
        chunkCount: status === 'READY' ? 5 : 0,
      }
      const w = await mountKb([
        [on('GET', '/api/kb/libraries'), () => ({ status: 200, body: libs })],
        [on('GET', '/api/kb/libraries/1/documents'), () => ({ status: 200, body: docPage(docs) })],
        [
          on('POST', '/api/kb/upload/init'),
          {
            status: 200,
            body: {
              uploadId: 'u_ok',
              objectKey: 'kb/1/u_ok.txt',
              chunks: 1,
              chunkUploadUrls: ['https://upload.example/kb/1/part-1?X-Amz-Signature=z'],
            },
          },
        ],
        [
          isChunkPut,
          {
            status: 403,
            body: '<Error><Code>SignatureDoesNotMatch</Code><Message>签名已过期</Message></Error>',
          },
        ],
        [
          on('POST', '/api/kb/upload/complete'),
          () => {
            docs = [doc]
            libs = [{ ...baseLib, docCount: 1, docReady: status === 'READY' ? 1 : 0 }]
            return { status: 202, body: { documentId: 92, status } }
          },
        ],
      ])

      await pick(w, new File(['x'], '训练笔记.txt', { type: 'text/plain' }))
      await until(
        () => w.find('.upload-notice').exists() && w.findAll('.doc-row').length === 1,
        '列表状态与提示出现',
      )
      await flushPromises()

      // 不显示红色失败：以列表里的真实状态为准
      expect(w.find('.upload-error').exists()).toBe(false)
      const notice = w.find('.upload-notice').text()
      expect(notice).toContain('已完整到达后端')
      expect(notice).toContain(label)
      expect(w.find('.doc-row').text()).toContain(label)
      // 处理中继续轮询；已就绪不再轮询
      expect(w.find('.polling').exists()).toBe(pending)
      // 分片只发一次（失败）；收尾 complete 一次
      expect(reqs().filter((r) => r.method === 'PUT')).toHaveLength(1)
      expect(reqs().filter((r) => r.path === '/api/kb/upload/complete')).toHaveLength(1)
    },
  )
})

describe('知识库页 · 删除', () => {
  it('删除必须二次确认：取消不发请求；确认后发 DELETE 并刷新列表', async () => {
    let docs: KbDocument[] = [READY_DOC, FAILED_DOC]
    const w = await mountKb([
      [on('GET', '/api/kb/libraries'), { status: 200, body: [PUBLIC_LIB, PRIVATE_LIB] }],
      [on('GET', '/api/kb/libraries/1/documents'), () => ({ status: 200, body: docPage(docs) })],
      [
        (r) => r.method === 'DELETE' && r.path === '/api/kb/documents/88',
        () => {
          docs = [FAILED_DOC]
          return { status: 204, body: '' }
        },
      ],
      [on('GET', '/api/kb/libraries/3/documents'), { status: 200, body: docPage([FAILED_DOC]) }],
    ])

    expect(w.findAll('.doc-row')).toHaveLength(2)

    // 第一次点「删除」只进入确认态，不发 DELETE
    await w.findAll('.doc-delete')[0].trigger('click')
    expect(w.find('.confirm-q').text()).toContain('确认删除')
    expect(w.find('.confirm-delete').exists()).toBe(true)
    expect(reqs().some((r) => r.method === 'DELETE')).toBe(false)

    // 取消：回到初始态
    await w.find('.cancel-delete').trigger('click')
    expect(w.find('.confirm-q').exists()).toBe(false)
    expect(w.findAll('.doc-row')).toHaveLength(2)
    expect(reqs().some((r) => r.method === 'DELETE')).toBe(false)

    // 再点一次并确认
    await w.findAll('.doc-delete')[0].trigger('click')
    await w.find('.confirm-delete').trigger('click')
    await flushPromises()

    const del = reqs().find((r) => r.method === 'DELETE')!
    expect(del.path).toBe('/api/kb/documents/88')
    // 列表重新拉取：只剩第二条
    expect(w.findAll('.doc-row')).toHaveLength(1)
    expect(w.find('.doc-row').text()).toContain('午餐.jpg')
    expect(w.find('.confirm-q').exists()).toBe(false)
    // 删除后刷新库统计（初始 1 次 + 删除后 1 次）
    expect(paths().filter((p) => p === '/api/kb/libraries')).toHaveLength(2)
  })

  it('删除被 403 拒绝时显示后端 {error}，文档还在列表里', async () => {
    const w = await mountKb([
      [on('GET', '/api/kb/libraries'), { status: 200, body: [PUBLIC_LIB] }],
      [on('GET', '/api/kb/libraries/1/documents'), { status: 200, body: docPage([READY_DOC]) }],
      [
        (r) => r.method === 'DELETE',
        { status: 403, body: { error: '公共知识库的文档只有管理员能删除' } },
      ],
    ])

    await w.find('.doc-delete').trigger('click')
    await w.find('.confirm-delete').trigger('click')
    await flushPromises()

    expect(w.find('.action-error').text()).toContain('公共知识库的文档只有管理员能删除')
    expect(w.findAll('.doc-row')).toHaveLength(1)
    expect(w.find('.doc-row').text()).toContain('体检报告.pdf')
    // 确认态保留，用户可以直接重试或点取消
    expect(w.find('.confirm-delete').exists()).toBe(true)
  })
})

describe('知识库页 · 检索预览', () => {
  const HIT = {
    documentId: 88,
    fileName: '体检报告.pdf',
    chunkIndex: 3,
    heading: '膝关节',
    content: '……膝关节半月板轻度磨损……',
    rrfScore: 0.0328,
    bm25Rank: 2,
    knnRank: 1,
  }

  it('请求带 q / libraryId / topK，结果展示文件名、分片序号、片段、分数与两路排名', async () => {
    const w = await mountKb([
      [on('GET', '/api/kb/libraries'), { status: 200, body: [PUBLIC_LIB] }],
      [on('GET', '/api/kb/libraries/1/documents'), { status: 200, body: docPage([READY_DOC]) }],
      [
        on('GET', '/api/kb/search'),
        {
          status: 200,
          body: {
            query: '深蹲 膝盖疼',
            took: 43,
            degraded: false,
            hits: [
              HIT,
              {
                ...HIT,
                documentId: 89,
                fileName: '训练笔记.txt',
                chunkIndex: 0,
                heading: null,
                content: '热身很重要。',
                rrfScore: 0.0164,
                bm25Rank: null,
                knnRank: 2,
              },
            ],
          },
        },
      ],
    ])

    await w.find('.search-q').setValue('深蹲 膝盖疼')
    await w.find('.search-topk').setValue('10')
    await w.find('.search-form').trigger('submit')
    await flushPromises()

    const req = reqs().find((r) => r.path.startsWith('/api/kb/search'))!
    expect(req.path).toBe(
      `/api/kb/search?q=${encodeURIComponent('深蹲 膝盖疼')}&libraryId=1&topK=10`,
    )

    const hits = w.findAll('.hit')
    expect(hits).toHaveLength(2)
    const first = hits[0].text()
    expect(first).toContain('体检报告.pdf')
    expect(first).toContain('膝关节')
    expect(first).toContain('分片 3')
    expect(first).toContain('……膝关节半月板轻度磨损……')
    expect(first).toContain('RRF 0.0328')
    expect(first).toContain('BM25 排名 2')
    expect(first).toContain('kNN 排名 1')
    expect(w.find('.search-summary').text()).toContain('命中 2 条')
    expect(w.find('.search-summary').text()).toContain('用时 43 ms')
    expect(w.find('.degraded').exists()).toBe(false)

    // 第二条：heading 为 null 不显示标题；bm25Rank 为 null 显示「—」
    expect(hits[1].text()).toContain('训练笔记.txt')
    expect(hits[1].text()).not.toContain('膝关节')
    expect(hits[1].text()).toContain('BM25 排名 —')
    expect(hits[1].text()).toContain('kNN 排名 2')
  })

  it('空结果与降级都有明确提示（degraded 始终存在，true 才提示）', async () => {
    const w = await mountKb([
      [on('GET', '/api/kb/libraries'), { status: 200, body: [PUBLIC_LIB] }],
      [on('GET', '/api/kb/libraries/1/documents'), { status: 200, body: docPage([READY_DOC]) }],
      [
        on('GET', '/api/kb/search'),
        { status: 200, body: { query: '不存在的词', took: 8, degraded: true, hits: [] } },
      ],
    ])

    await w.find('.search-q').setValue('不存在的词')
    await w.find('.search-form').trigger('submit')
    await flushPromises()

    expect(w.find('.degraded').text()).toContain('降级')
    expect(w.find('.degraded').text()).toContain('关键词检索')
    expect(w.find('.empty-hits').text()).toContain('没有命中任何片段')
    expect(w.findAll('.hit')).toHaveLength(0)
    expect(w.find('.search-summary').text()).toContain('命中 0 条')
  })

  it('检索失败显示后端 {error}；空问题在前端拦下、不发请求', async () => {
    const w = await mountKb([
      [on('GET', '/api/kb/libraries'), { status: 200, body: [PUBLIC_LIB] }],
      [on('GET', '/api/kb/libraries/1/documents'), { status: 200, body: docPage([READY_DOC]) }],
      [on('GET', '/api/kb/search'), { status: 500, body: { error: '向量服务暂时不可用，请稍后再试' } }],
    ])

    // 空问题：本地拦下
    await w.find('.search-form').trigger('submit')
    await flushPromises()
    expect(w.find('.search-error').text()).toContain('先输入要检索的问题')
    expect(reqs().some((r) => r.path.startsWith('/api/kb/search'))).toBe(false)

    // 有内容但后端失败：显示后端文案
    await w.find('.search-q').setValue('深蹲膝盖疼')
    await w.find('.search-form').trigger('submit')
    await flushPromises()
    expect(w.find('.search-error').text()).toContain('向量服务暂时不可用')
    expect(w.findAll('.hit')).toHaveLength(0)
  })

  it('检索范围切到「全部知识库」时不带 libraryId', async () => {
    const w = await mountKb([
      [on('GET', '/api/kb/libraries'), { status: 200, body: [PUBLIC_LIB] }],
      [on('GET', '/api/kb/libraries/1/documents'), { status: 200, body: docPage([READY_DOC]) }],
      [
        on('GET', '/api/kb/search'),
        { status: 200, body: { query: '蛋白质', took: 5, degraded: false, hits: [] } },
      ],
    ])

    await w.find('.search-q').setValue('蛋白质')
    await w.find('.search-scope').setValue('all')
    await w.find('.search-form').trigger('submit')
    await flushPromises()

    const req = reqs().find((r) => r.path.startsWith('/api/kb/search'))!
    expect(req.path).toBe(`/api/kb/search?q=${encodeURIComponent('蛋白质')}&topK=5`)
    expect(req.path).not.toContain('libraryId')
  })

  it('切库后旧的检索结果被清掉，不会把 A 库的命中留在 B 库下', async () => {
    const w = await mountKb([
      [on('GET', '/api/kb/libraries'), { status: 200, body: [PUBLIC_LIB, PRIVATE_LIB] }],
      [on('GET', '/api/kb/libraries/1/documents'), { status: 200, body: docPage([READY_DOC]) }],
      [on('GET', '/api/kb/libraries/3/documents'), { status: 200, body: docPage([FAILED_DOC]) }],
      [
        on('GET', '/api/kb/search'),
        { status: 200, body: { query: '半月板', took: 9, degraded: false, hits: [HIT] } },
      ],
    ])

    await w.find('.search-q').setValue('半月板')
    await w.find('.search-form').trigger('submit')
    await flushPromises()
    expect(w.findAll('.hit')).toHaveLength(1)

    await w.findAll('.lib')[1].trigger('click')
    await flushPromises()

    expect(w.find('.lib-head').text()).toContain('我的体检报告')
    expect(w.findAll('.hit')).toHaveLength(0)
    expect(w.find('.search-summary').exists()).toBe(false)
  })
})
