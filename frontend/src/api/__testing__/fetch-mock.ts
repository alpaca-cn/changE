import { vi } from 'vitest'

/**
 * 把旧测试的 `invoke` 替身换成一个 `fetch` 替身。
 *
 * ## 为什么要有这个
 *
 * Web 版前端从「Tauri 外壳代发请求」改成浏览器直接 `fetch`。17 个测试文件原来这样写：
 *
 * ```ts
 * vi.mock('@tauri-apps/api/core', () => ({ invoke: vi.fn() }))
 * invokeMock.mockResolvedValue({ status: 200, body: '{"a":1}' })
 * ```
 *
 * 如果逐个改成 mock `fetch`，**每条断言都要重读一遍** —— 而绝大多数断言验的是
 * 业务逻辑（调了哪个路径、400 怎么显示），与「由谁发请求」无关。
 *
 * 所以这里提供一个**说旧方言的**替身：设置返回值的写法不变，调用记录的形状
 * 仍是 `[cmd, {method, path, body}]`，断言一行都不用动。
 */

export interface FakeReply {
  status: number
  body: string
}

/** 旧方言的请求参数：测试里读 `args.path` / `args.method` / `args.body`。 */
export interface LegacyArgs {
  method: string
  path: string
  body?: string
  timeoutMs?: number
}

type Resolver = FakeReply | ((args: LegacyArgs) => FakeReply | Promise<FakeReply>)

type Step =
  | { kind: 'value'; v: Resolver }
  | { kind: 'reject'; e: unknown }
  | { kind: 'impl'; f: (cmd: string, args: LegacyArgs) => unknown }

class FakeResponse {
  constructor(private readonly r: FakeReply) {}
  get status() {
    return this.r.status
  }
  get ok() {
    return this.r.status >= 200 && this.r.status < 300
  }
  get headers() {
    return new Headers({ 'Content-Type': 'application/json' })
  }
  async text() {
    return this.r.body
  }
  async json() {
    return JSON.parse(this.r.body)
  }
}

export function installFetchMock() {
  const queue: Step[] = []
  let fallback: Step | null = null
  const calls: [string, LegacyArgs][] = []

  function toReply(out: unknown): FakeResponse {
    if (out instanceof FakeResponse) return out
    if (typeof out === 'object' && out !== null && 'status' in out && 'body' in out) {
      return new FakeResponse(out as FakeReply)
    }
    // 允许直接给业务对象：包成 200 + JSON
    return new FakeResponse({ status: 200, body: JSON.stringify(out ?? null) })
  }

  /**
   * 三个清理方法共用这一份。
   *
   * **必须连 spy 一起清**：测试里混用 `reset()` 与 `mockReset()`，
   * 只要有一个漏清 spy，上一个用例的调用记录就会漏到下一个 ——
   * 表现为 `paths()` 里出现 15 次 `/api/sessions/recent` 而不是 2 次。
   */
  const spy = vi.fn()
  /**
   * 原始的 mockReset 引用。
   *
   * **不能用 `spy.mockReset()`**：我们随后把 `mockReset` 覆盖成了同名方法，
   * 那个调用会回到 `clearAll()`，无限递归（表现是 `Maximum call stack size exceeded`）。
   */
  const rawMockReset = spy.mockReset.bind(spy)
  const rawMockClear = spy.mockClear.bind(spy)

  function clearAll() {
    queue.length = 0
    fallback = null
    calls.length = 0
    rawMockReset()
  }

  const fake = async (url: string, init?: RequestInit) => {
    const args: LegacyArgs = {
      method: init?.method ?? 'GET',
      path: url,
      body: typeof init?.body === 'string' ? init.body : undefined,
    }
    const record: [string, LegacyArgs] = ['api_request', args]
    calls.push(record)
    spy(record[0], record[1])

    const step = queue.shift() ?? fallback
    if (step === null) {
      throw new Error(
        `fetch 被调用了但没有预设返回：${args.method} ${args.path}\n` +
          `  先调 reply(...) / invokeMock.mockResolvedValue(...) 设好。`,
      )
    }
    if (step.kind === 'reject') throw step.e
    // 旧的 invoke 替身回调签名是 (cmd, args)，测试里写的是 (_cmd, args) => ...
    if (step.kind === 'impl') return toReply(await step.f(record[0], args))
    return toReply(typeof step.v === 'function' ? await step.v(args) : step.v)
  }

  globalThis.fetch = fake as unknown as typeof fetch

  /**
   * 返回对象**本身就是一个 `vi.fn`**：旧测试里有
   * `expect(invokeMock).toHaveBeenCalledTimes(1)`，vitest 要求被断言的对象自己是 spy。
   */
  const api = Object.assign(spy, {
    /** 下一次请求返回它（一次性，用完就出队）。 */
    mockResolvedValue(v: Resolver) {
      queue.push({ kind: 'value', v })
    },
    /** 之后**所有**请求都走它（旧的 `invoke` 替身就是这个语义）。 */
    mockImplementation(f: (cmd: string, args: LegacyArgs) => unknown) {
      fallback = { kind: 'impl', f }
    },
    /** 只对下一次生效的失败。 */
    mockRejectedValueOnce(e: unknown) {
      queue.push({ kind: 'reject', e })
    },
    /** 模拟网络层失败。 */
    mockRejectedValue(e: unknown) {
      queue.push({ kind: 'reject', e })
    },
    /**
     * 只对**下一次**生效的实现（用完即弃）。
     *
     * 对应的旧写法：`invokeMock.mockImplementationOnce(() => new Promise(...))`，
     * 用来造「请求还挂在飞行中」的场景。语义与 `mockResolvedValue` 一样是一次性，
     * 区别是它返回一个未 resolve 的 Promise，能让我们卡住中间状态。
     */
    mockImplementationOnce(f: (cmd: string, args: LegacyArgs) => unknown) {
      queue.push({ kind: 'impl', f })
    },
    /** 一次性队列之外的兜底值。 */
    mockDefault(v: Resolver) {
      fallback = { kind: 'value', v }
    },
    /** 清空队列与调用记录（每个用例前调）。 */
    reset() {
      clearAll()
    },
    /** vitest 风格的别名：老测试里写的是 mockReset。行为与 reset() 完全一致。 */
    mockReset() {
      clearAll()
    },
    /** 只清调用记录，不动预设的返回。 */
    mockClear() {
      calls.length = 0
      rawMockClear()
    },
    /** 旧格式的调用记录，老测试直接读它。 */
    get legacyCalls() {
      return calls
    },
  })

  return api
}
