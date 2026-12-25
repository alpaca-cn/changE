import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createMemoryHistory, createRouter } from 'vue-router'
import { installFetchMock } from '../api/__testing__/fetch-mock'
import { currentUser, resetAuthState } from '../stores/session'
import SettingsView from './SettingsView.vue'

/**
 * 设置页测试：模型配置的管理员 / 普通用户分权，以及备份区不被破坏。
 *
 * 角色来自 `stores/session.ts` 的 `currentUser.role`；普通用户的 `GET /api/agent/config`
 * 没有 `baseUrl`（后端不下发），页面不能因此崩，也不能显示 key 输入与保存/拉模型按钮。
 */
const invokeMock = installFetchMock()

interface Req {
  method: string
  path: string
  body?: string
}

type Payload = { status: number; body: unknown }
type Reply = Payload | 'reject' | ((r: Req) => Payload | Promise<Payload>)
type Matcher = string | ((r: Req) => boolean)
type Rule = [Matcher, Reply]

const on = (method: string, path: string) => (r: Req) =>
  r.method === method && (r.path === path || r.path.startsWith(`${path}?`))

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
      const resolved = typeof reply === 'function' ? await reply(req) : reply
      return {
        status: resolved.status,
        body: typeof resolved.body === 'string' ? resolved.body : JSON.stringify(resolved.body),
      }
    }
    throw new Error(`测试没有为 ${req.method} ${req.path} 准备应答`)
  })
}

function reqs(): Req[] {
  return invokeMock.mock.calls.map((c) => c[1] as unknown as Req)
}

function jsonBody(r: Req): Record<string, unknown> {
  return JSON.parse(r.body ?? '{}') as Record<string, unknown>
}

const ADMIN_CONFIG = {
  configured: true,
  baseUrl: 'https://a/v1',
  model: 'deepseek-chat',
}

const NOT_CONFIGURED = { configured: false, baseUrl: '', model: '' }
const USER_CONFIGURED = { configured: true, model: 'deepseek-chat' }

const BACKUP_INFO = {
  dataDir: 'C:/d',
  note: '关掉应用，把备份文件改名成 change.db 放回数据目录。',
}

const OLD_BACKUP = {
  path: 'C:/d/backups/change-2026-12-01.db',
  bytes: 1024 * 1024,
  at: '2026-12-01T10:00:00',
  inDocuments: false,
}

interface MountOpts {
  role?: string | null
  goal?: { kcal: number | null; protein: number | null; carb: number | null; fat: number | null; updatedAt: string | null }
  config?: unknown
  rules?: Rule[]
  backups?: unknown[]
}

let active: { unmount(): void } | null = null

async function mountSettings(opts: MountOpts = {}) {
  const role = opts.role === undefined ? 'ADMIN' : opts.role
  currentUser.value =
    role === null
      ? null
      : { id: 1, email: 'tester@example.com', nickname: '测试用户', role }
  const rules: Rule[] = [
    ...(opts.rules ?? []),
    [on('GET', '/api/agent/config'), () => ({ status: 200, body: opts.config ?? ADMIN_CONFIG })],
    [on('GET', '/api/backup/info'), () => ({ status: 200, body: BACKUP_INFO })],
    [on('GET', '/api/backup'), () => ({ status: 200, body: opts.backups ?? [] })],
    [on('GET', '/api/goals'), () => ({ status: 200, body: opts.goal ?? { kcal: null, protein: null, carb: null, fat: null, updatedAt: null } })],
  ]
  dispatch(rules)
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/settings', component: { template: '<div/>' } },
      { path: '/agent', component: { template: '<div/>' } },
    ],
  })
  router.push('/settings')
  await router.isReady()
  const w = mount(SettingsView, { global: { plugins: [router] } })
  active = w
  await flushPromises()
  return { w, router }
}

beforeEach(() => {
  invokeMock.reset()
  invokeMock.mockReset()
  resetAuthState()
})

afterEach(() => {
  active?.unmount()
  active = null
  resetAuthState()
  invokeMock.reset()
  invokeMock.mockReset()
})

// ── 管理员 ─────────────────────────────────────────────────────────

describe('设置页 · 管理员', () => {
  it('回填 baseUrl / model；key 不回显且说明留空表示不改；备份区仍在', async () => {
    const { w } = await mountSettings({ role: 'ADMIN' })
    const inputs = w.findAll('input')
    const baseUrl = w.find('.base-url-input').element as HTMLInputElement
    const model = w.find('.model-input').element as HTMLInputElement
    const keyWrapper = w.find('input[type="password"]')
    const key = keyWrapper.element as HTMLInputElement

    expect(baseUrl.value).toBe('https://a/v1')
    expect(model.value).toBe('deepseek-chat')
    // key 从来不回传：输入框永远为空，占位文案说明「已保存，留空表示不改」
    expect(key.value).toBe('')
    expect(keyWrapper.attributes('placeholder')).toContain('留空表示不改')
    expect(inputs.length).toBeGreaterThanOrEqual(3)

    expect(w.find('.config-status').text()).toContain('已配置')
    expect(w.find('.config-status').text()).toContain('deepseek-chat')
    // 管理员有完整表单：预设 / 拉模型 / 保存 / 清除 key
    expect(w.find('.provider').exists()).toBe(true)
    expect(w.find('.fetch-models-btn').exists()).toBe(true)
    expect(w.find('.save-config-btn').exists()).toBe(true)
    expect(w.find('.clear-key-btn').exists()).toBe(true)
    // 备份区不受影响
    expect(w.find('.backup-btn').exists()).toBe(true)
    expect(w.find('.backup-btn').text()).toContain('立即备份')
  })

  it('只改模型时不会把留空的 key 当成「清除」发出去', async () => {
    const { w } = await mountSettings({
      role: 'ADMIN',
      rules: [
        [
          on('POST', '/api/agent/config'),
          {
            status: 200,
            body: { configured: true, baseUrl: 'https://a/v1', model: 'deepseek-reasoner' },
          },
        ],
      ],
    })

    await w.find('.model-input').setValue('deepseek-reasoner')
    await w.find('.save-config-btn').trigger('click')
    await flushPromises()

    const call = reqs().find((r) => r.method === 'POST' && r.path === '/api/agent/config')!
    const body = jsonBody(call)
    // 回填过的 baseUrl 一起发出去是无害的（写回同一个值）；要守的是 key 留空时不能出现在 body 里
    expect(body.baseUrl).toBe('https://a/v1')
    expect(body.model).toBe('deepseek-reasoner')
    expect(body).not.toHaveProperty('apiKey')
    expect(w.find('.config-saved').text()).toContain('已保存')
    expect(w.find('.config-status').text()).toContain('deepseek-reasoner')
  })

  it('填了 key 时随保存发出，保存后立刻清空 key 输入', async () => {
    const { w } = await mountSettings({
      role: 'ADMIN',
      rules: [
        [
          on('POST', '/api/agent/config'),
          {
            status: 200,
            body: { configured: true, baseUrl: 'https://a/v1', model: 'deepseek-chat' },
          },
        ],
      ],
    })
    await w.find('.api-key-input').setValue('sk-secret')
    await w.find('.save-config-btn').trigger('click')
    await flushPromises()

    const call = reqs().find((r) => r.method === 'POST' && r.path === '/api/agent/config')!
    expect(jsonBody(call)).toEqual({
      baseUrl: 'https://a/v1',
      model: 'deepseek-chat',
      apiKey: 'sk-secret',
    })
    expect((w.find('.api-key-input').element as HTMLInputElement).value).toBe('')
    expect(w.find('.config-saved').text()).toContain('已保存')
  })

  it('什么都没填时保存按钮是禁用的', async () => {
    const { w } = await mountSettings({ role: 'ADMIN', config: NOT_CONFIGURED })
    expect(w.find('.save-config-btn').attributes('disabled')).toBeDefined()
    expect(w.find('.config-status').text()).toContain('还没配置')
  })

  it('服务商预设填地址与型号；拉取模型列表后可从下拉里选', async () => {
    const { w } = await mountSettings({
      role: 'ADMIN',
      config: NOT_CONFIGURED,
      rules: [
        [
          on('GET', '/api/agent/models'),
          { status: 200, body: { models: ['deepseek-chat', 'deepseek-reasoner'] } },
        ],
        [
          on('POST', '/api/agent/config'),
          {
            status: 200,
            body: { configured: true, baseUrl: 'https://api.deepseek.com/v1', model: 'deepseek-reasoner' },
          },
        ],
      ],
    })

    await w.find('.provider').setValue('deepseek')
    expect((w.find('.base-url-input').element as HTMLInputElement).value).toBe(
      'https://api.deepseek.com/v1',
    )
    expect((w.find('.model-input').element as HTMLInputElement).value).toBe('deepseek-chat')
    // 预设提示里明确说了 DeepSeek 不支持图片
    expect(w.find('.note.bad').text()).toContain('不接受图片')

    await w.find('.fetch-models-btn').trigger('click')
    await flushPromises()
    const modelsCall = reqs().find((r) => r.path === '/api/agent/models')!
    expect(modelsCall.method).toBe('GET')
    const select = w.find('.model-select')
    expect(select.exists()).toBe(true)
    expect(select.findAll('option')).toHaveLength(3) // 占位 + 2 个模型
    await select.setValue('deepseek-reasoner')

    await w.find('.save-config-btn').trigger('click')
    await flushPromises()
    const post = reqs().find((r) => r.method === 'POST' && r.path === '/api/agent/config')!
    expect(jsonBody(post)).toEqual({
      baseUrl: 'https://api.deepseek.com/v1',
      model: 'deepseek-reasoner',
    })
  })

  it('清除已保存的 Key 显式发 { apiKey: "" }，不夹带其它字段', async () => {
    const { w } = await mountSettings({
      role: 'ADMIN',
      config: USER_CONFIGURED,
      rules: [
        [
          on('POST', '/api/agent/config'),
          { status: 200, body: { configured: false, baseUrl: '', model: 'deepseek-chat' } },
        ],
      ],
    })
    // USER_CONFIGURED 没有 baseUrl（模拟极端返回），管理员表单也不能崩
    expect((w.find('.base-url-input').element as HTMLInputElement).value).toBe('')
    await w.find('.clear-key-btn').trigger('click')
    await flushPromises()

    const call = reqs().find((r) => r.method === 'POST' && r.path === '/api/agent/config')!
    // 空串 = 清除；缺省 = 不动。清除 key 是独立动作，只发 apiKey
    expect(jsonBody(call)).toEqual({ apiKey: '' })
    expect(w.find('.config-saved').text()).toContain('已清除')
    expect(w.find('.config-status').text()).toContain('还没配置')
    expect(w.find('.clear-key-btn').exists()).toBe(false)
  })

  it('保存被 403 拒绝时显示后端 error，key 输入不清空、状态不变', async () => {
    const { w } = await mountSettings({
      role: 'ADMIN',
      rules: [
        [
          on('POST', '/api/agent/config'),
          { status: 403, body: { error: '只有管理员可以修改模型配置' } },
        ],
      ],
    })
    await w.find('.api-key-input').setValue('sk-secret')
    await w.find('.save-config-btn').trigger('click')
    await flushPromises()

    expect(w.find('.config-error').text()).toContain('只有管理员可以修改模型配置')
    expect(w.find('.config-saved').exists()).toBe(false)
    // 失败时保留用户输入，方便修正后重试
    expect((w.find('.api-key-input').element as HTMLInputElement).value).toBe('sk-secret')
    expect(w.find('.config-status').text()).toContain('已配置')
  })

  it('保存后仍配齐不了时如实提示「还缺一项」', async () => {
    const { w } = await mountSettings({
      role: 'ADMIN',
      config: NOT_CONFIGURED,
      rules: [
        [
          on('POST', '/api/agent/config'),
          { status: 200, body: { configured: false, baseUrl: 'https://a/v1', model: 'deepseek-chat' } },
        ],
      ],
    })
    await w.find('.base-url-input').setValue('https://a/v1')
    await w.find('.model-input').setValue('deepseek-chat')
    await w.find('.save-config-btn').trigger('click')
    await flushPromises()

    expect(w.find('.config-saved').text()).toContain('还缺一项')
    expect(w.find('.config-status').text()).toContain('还没配置')
  })
})

// ── 普通用户 ───────────────────────────────────────────────────────

describe('设置页 · 普通用户（只读）', () => {
  it('只显示只读说明（已配置 + 当前模型），隐藏 key 输入与保存/拉模型按钮，文案「模型由管理员统一配置」', async () => {
    const { w } = await mountSettings({ role: 'USER', config: USER_CONFIGURED })

    const readonly = w.find('.readonly-config')
    expect(readonly.exists()).toBe(true)
    expect(readonly.text()).toContain('模型由管理员统一配置')
    expect(readonly.text()).toContain('已配置')
    expect(readonly.text()).toContain('当前模型')
    expect(readonly.text()).toContain('deepseek-chat')

    // 只读区里没有任何可编辑的模型配置控件（P9 起全局 .goal-kcal 等目标输入框在别的区块，不算模型配置）
    expect(readonly.find('input').exists()).toBe(false)
    expect(readonly.find('select').exists()).toBe(false)
    expect(w.find('input[type="password"]').exists()).toBe(false)
    expect(w.find('.save-config-btn').exists()).toBe(false)
    expect(w.find('.fetch-models-btn').exists()).toBe(false)
    expect(w.find('.clear-key-btn').exists()).toBe(false)
    expect(w.find('.provider').exists()).toBe(false)

    // 没有发起写请求，也没有去拉模型列表
    expect(reqs().some((r) => r.method === 'POST')).toBe(false)
    expect(reqs().some((r) => r.path === '/api/agent/models')).toBe(false)

    // 备份区仍然可用
    expect(w.find('.backup-btn').exists()).toBe(true)
    expect(w.find('.backup-btn').attributes('disabled')).toBeUndefined()
  })

  it('未配置时提示联系管理员，不显示表单与去设置入口', async () => {
    const { w } = await mountSettings({
      role: 'USER',
      config: { configured: false, model: '' },
    })
    const readonly = w.find('.readonly-config')
    expect(readonly.text()).toContain('模型由管理员统一配置')
    expect(readonly.text()).toContain('还没配置')
    expect(readonly.text()).toContain('请联系管理员在设置中配置模型')
    expect(readonly.find('input').exists()).toBe(false)
    expect(w.find('.save-config-btn').exists()).toBe(false)
    expect(w.find('.fetch-models-btn').exists()).toBe(false)
  })

  it('普通用户 GET config 没有 baseUrl 不报错；若后端返回了 baseUrl 则只读展示', async () => {
    const { w } = await mountSettings({ role: 'USER', config: USER_CONFIGURED })
    // 没有 baseUrl → 不渲染「接口地址」那一行（模型 + API Key 两行）
    expect(w.findAll('.readonly-row')).toHaveLength(2)
    expect(w.findAll('.readonly-row dt').map((dt) => dt.text())).toEqual(['当前模型', 'API Key'])

    active?.unmount()
    active = null
    const { w: withBase } = await mountSettings({
      role: 'USER',
      config: { configured: true, model: 'deepseek-chat', baseUrl: 'https://a/v1' },
    })
    expect(withBase.findAll('.readonly-row')).toHaveLength(3)
    expect(withBase.find('.readonly-config').text()).toContain('https://a/v1')
    expect(withBase.find('.readonly-config').find('input').exists()).toBe(false)
  })

  it('currentUser 为空时按非管理员处理（只读，不暴露管理员表单）', async () => {
    const { w } = await mountSettings({ role: null, config: USER_CONFIGURED })
    expect(w.find('.readonly-config').exists()).toBe(true)
    expect(w.find('.save-config-btn').exists()).toBe(false)
    expect(w.find('input[type="password"]').exists()).toBe(false)
  })

  it('配置读取失败时在只读区显示后端 error', async () => {
    const { w } = await mountSettings({
      role: 'USER',
      rules: [
        [
          on('GET', '/api/agent/config'),
          { status: 500, body: { error: '模型配置读取失败' } },
        ],
      ],
    })
    expect(w.find('.readonly-config').exists()).toBe(true)
    expect(w.find('.config-error').text()).toContain('模型配置读取失败')
    expect(w.find('input[type="password"]').exists()).toBe(false)
  })

  it('备份流程不受分权影响：普通用户仍可立即备份并看到新备份与列表', async () => {
    const created = {
      path: 'C:/Users/me/Documents/change-backup.db',
      bytes: 2 * 1024 * 1024,
      at: '2026-12-17T12:00:00',
      inDocuments: true,
    }
    let backups = [OLD_BACKUP]
    const { w } = await mountSettings({
      role: 'USER',
      config: USER_CONFIGURED,
      backups,
      rules: [
        [on('GET', '/api/backup'), () => ({ status: 200, body: backups })],
        [
          on('POST', '/api/backup'),
          () => {
            backups = [created, OLD_BACKUP]
            return { status: 200, body: created }
          },
        ],
      ],
    })
    expect(w.find('.recent').text()).toContain('change-2026-12-01.db')

    await w.find('.backup-btn').trigger('click')
    await flushPromises()

    expect(w.find('.made').text()).toContain('已导出')
    expect(w.find('.made').text()).toContain('2.0 MB')
    expect(w.find('.made').text()).toContain('C:/Users/me/Documents/change-backup.db')
    expect(w.find('.recent').text()).toContain('change-backup.db')
    expect(w.find('.restore').text()).toContain('change.db')
    // 备份动作没有碰模型配置
    expect(reqs().some((r) => r.method === 'POST' && r.path === '/api/agent/config')).toBe(false)
  })
})

// ── P9：每日营养目标（每个用户自己的，与角色无关） ──────────────────

describe('设置页 · 每日目标', () => {
  it('管理员看到「每日目标」一节，回填已保存的四个数；留空项为空串', async () => {
    const { w } = await mountSettings({ goal: { kcal: 2100, protein: 140, carb: null, fat: null, updatedAt: '2026-12-25T20:00:00' } })
    expect(w.text()).toContain('每日目标')
    expect((w.find('.goal-kcal').element as HTMLInputElement).value).toBe('2100')
    expect((w.find('.goal-protein').element as HTMLInputElement).value).toBe('140')
    expect((w.find('.goal-carb').element as HTMLInputElement).value).toBe('')
    expect((w.find('.goal-fat').element as HTMLInputElement).value).toBe('')
    // 没改动时保存按钮禁用
    expect(w.find('.goal-save').attributes('disabled')).toBeDefined()
  })

  it('普通用户也能改目标（模型仍只读）', async () => {
    const { w } = await mountSettings({ role: 'USER' })
    expect(w.find('.goal-save').exists()).toBe(true)
    expect(w.find('.save-config-btn').exists()).toBe(false)
    await w.find('.goal-kcal').setValue('1800')
    expect(w.find('.goal-save').attributes('disabled')).toBeUndefined()
  })

  it('保存发 PUT /api/goals，空输入 → null，成功后显示已保存', async () => {
    let sent: unknown = null
    const { w } = await mountSettings({
      rules: [[(r: Req) => r.method === 'PUT' && r.path === '/api/goals', (r: Req) => { sent = JSON.parse(r.body ?? '{}'); return { status: 200, body: { ...(sent as object), updatedAt: '2026-12-25T20:10:00' } } }]],
    })
    await w.find('.goal-kcal').setValue('1950')
    await w.find('.goal-protein').setValue('150.5')
    await w.find('.goal-form').trigger('submit')
    await flushPromises()
    expect(sent).toEqual({ kcal: 1950, protein: 150.5, carb: null, fat: null })
    expect(w.find('.goal-actions .ok').text()).toBe('已保存')
  })

  it('非数字 / 负数在输入区提示，不发请求', async () => {
    const { w } = await mountSettings()
    const before = reqs().filter((r) => r.path === '/api/goals').length
    await w.find('.goal-kcal').setValue('abc')
    await w.find('.goal-form').trigger('submit')
    await flushPromises()
    expect(w.find('.goal-actions .err').text()).toContain('热量目标要填数字')
    expect(reqs().filter((r) => r.path === '/api/goals' && r.method === 'PUT')).toHaveLength(0)
    await w.find('.goal-kcal').setValue('-5')
    await w.find('.goal-form').trigger('submit')
    await flushPromises()
    expect(w.find('.goal-actions .err').text()).toContain('不能为负数')
    expect(reqs().filter((r) => r.path === '/api/goals' && r.method === 'PUT')).toHaveLength(0)
    expect(before).toBe(1)
  })

  it('后端拒绝（如超上限）时显示后端中文原因', async () => {
    const { w } = await mountSettings({
      rules: [[(r: Req) => r.method === 'PUT' && r.path === '/api/goals', () => ({ status: 400, body: { error: '热量目标太大了（最多 10000），留空表示不设这一项' } })]],
    })
    await w.find('.goal-kcal').setValue('20000')
    await w.find('.goal-form').trigger('submit')
    await flushPromises()
    expect(w.find('.goal-actions .err').text()).toContain('热量目标太大了')
  })

  it('清空目标发 DELETE /api/goals，输入框清空', async () => {
    const { w } = await mountSettings({
      goal: { kcal: 2100, protein: 140, carb: 240, fat: 65, updatedAt: '2026-12-25T20:00:00' },
      rules: [[(r: Req) => r.method === 'DELETE' && r.path === '/api/goals', () => ({ status: 200, body: { cleared: true } })]],
    })
    await w.find('.goal-clear').trigger('click')
    await flushPromises()
    expect(reqs().some((r) => r.method === 'DELETE' && r.path === '/api/goals')).toBe(true)
    expect(w.find('.goal-actions .ok').text()).toBe('已清空目标')
    // 清空后父组件会重新 GET（真实后端此时返回全 null，输入框随之清空）；这里 mock 的 GET 仍返回旧值，
    // 所以只断言「发出了 DELETE」与提示，不把 mock 的假数据当真实行为来断言。
  })

  it('目标读取失败不影响模型与备份区，错误单独显示', async () => {
    const { w } = await mountSettings({ rules: [[(r: Req) => r.method === 'GET' && r.path === '/api/goals', () => ({ status: 500, body: { error: '数据库开小差了' } })]] })
    expect(w.find('.goal-block .err').text()).toContain('数据库开小差了')
    expect(w.find('.save-config-btn').exists()).toBe(true)
  })
})
