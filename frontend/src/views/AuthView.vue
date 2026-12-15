<script setup lang="ts">
import { computed, onUnmounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { login, sendCode, register, resetPassword } from '../api/auth'
import { applyLogin } from '../stores/session'

/**
 * 登录 / 注册 / 重置密码。三种模式共用一个页面。
 *
 * ## 为什么合成一个页面
 *
 * 三件事的字段高度重合（邮箱、密码、验证码），拆成三个页面会让
 * 「我密码忘了」这个动作变成一次页面跳转 + 一次表单重填。
 * 用一个 mode 切换，用户点「忘了密码」时邮箱已经填好了。
 *
 * ## 验证码只在注册与重置时出现
 *
 * 登录不用验证码：有密码就够了，加验证码只会让每天都登录的人多一步。
 */

type Mode = 'login' | 'register' | 'reset'

const router = useRouter()
const mode = ref<Mode>('login')

const email = ref('')
const password = ref('')
const code = ref('')
const nickname = ref('')
const rememberMe = ref(true)

const busy = ref(false)
const error = ref<string | null>(null)
const notice = ref<string | null>(null)

/** 验证码倒计时。0 表示可以发。 */
const cooldown = ref(0)
let timer: ReturnType<typeof setInterval> | undefined

const title = computed(() => {
  switch (mode.value) {
    case 'login':
      return '登录'
    case 'register':
      return '注册'
    case 'reset':
      return '重置密码'
  }
})

const canSubmit = computed(() => {
  if (busy.value) return false
  if (email.value.trim() === '' || password.value === '') return false
  if (mode.value !== 'login' && code.value.trim() === '') return false
  return true
})

function switchMode(next: Mode) {
  mode.value = next
  error.value = null
  notice.value = null
  code.value = ''
}

function reason(e: unknown): string {
  return e instanceof Error ? e.message : String(e)
}

function startCooldown() {
  cooldown.value = 60
  timer = setInterval(() => {
    cooldown.value -= 1
    if (cooldown.value <= 0) {
      clearInterval(timer)
      timer = undefined
    }
  }, 1000)
}

async function onSendCode() {
  error.value = null
  notice.value = null
  if (email.value.trim() === '') {
    error.value = '先填邮箱'
    return
  }
  try {
    await sendCode(email.value.trim(), mode.value === 'reset' ? 'reset' : 'register')
    startCooldown()
    // 本地开发没配 SMTP，验证码打在服务端控制台 —— 这句提示要说清楚
    notice.value = '验证码已发送。没配邮件服务时，它会打印在服务端控制台里。'
  } catch (e) {
    error.value = reason(e)
  }
}

async function onSubmit() {
  if (!canSubmit.value) return
  busy.value = true
  error.value = null
  notice.value = null
  try {
    if (mode.value === 'login') {
      const r = await login({
        email: email.value.trim(),
        password: password.value,
        rememberMe: rememberMe.value,
      })
      applyLogin(r)
      await router.push('/today')
    } else if (mode.value === 'register') {
      await register({
        email: email.value.trim(),
        password: password.value,
        code: code.value.trim(),
        nickname: nickname.value.trim() || undefined,
      })
      // 注册成功后**直接登录**：让用户再填一次密码是没有意义的摩擦
      const r = await login({
        email: email.value.trim(),
        password: password.value,
        rememberMe: true,
      })
      applyLogin(r)
      await router.push('/today')
    } else {
      await resetPassword({
        email: email.value.trim(),
        code: code.value.trim(),
        newPassword: password.value,
      })
      notice.value = '密码已重置，请用新密码登录。'
      switchMode('login')
    }
  } catch (e) {
    error.value = reason(e)
  } finally {
    busy.value = false
  }
}

onUnmounted(() => {
  if (timer !== undefined) clearInterval(timer)
})
</script>

<template>
  <section class="auth">
    <div class="card">
      <p class="eyebrow">changE</p>
      <h1>{{ title }}</h1>

      <label class="field">
        <span class="label">邮箱</span>
        <input v-model="email" type="email" autocomplete="email" placeholder="you@example.com" />
      </label>

      <label v-if="mode === 'register'" class="field">
        <span class="label">昵称（可留空）</span>
        <input v-model="nickname" type="text" autocomplete="nickname" />
      </label>

      <label class="field">
        <span class="label">{{ mode === 'reset' ? '新密码' : '密码' }}</span>
        <input
          v-model="password"
          type="password"
          :autocomplete="mode === 'login' ? 'current-password' : 'new-password'"
          :placeholder="mode === 'login' ? '' : '至少 8 位'"
        />
      </label>

      <label v-if="mode !== 'login'" class="field">
        <span class="label">验证码</span>
        <div class="code-row">
          <input v-model="code" type="text" inputmode="numeric" maxlength="6" />
          <button type="button" class="ghost" :disabled="cooldown > 0" @click="onSendCode">
            {{ cooldown > 0 ? `${cooldown} 秒` : '获取验证码' }}
          </button>
        </div>
      </label>

      <label v-if="mode === 'login'" class="remember">
        <input v-model="rememberMe" type="checkbox" />
        <span>记住我（7 天不用重新登录）</span>
      </label>

      <p v-if="error" class="err">{{ error }}</p>
      <p v-if="notice" class="ok">{{ notice }}</p>

      <button class="primary" :disabled="!canSubmit" @click="onSubmit">
        {{ busy ? '请稍候…' : title }}
      </button>

      <div class="links">
        <button v-if="mode !== 'login'" type="button" class="link" @click="switchMode('login')">
          返回登录
        </button>
        <button v-if="mode === 'login'" type="button" class="link" @click="switchMode('reset')">
          忘了密码
        </button>
        <button v-if="mode === 'login'" type="button" class="link" @click="switchMode('register')">
          还没有账号？注册
        </button>
      </div>
    </div>
  </section>
</template>

<style scoped>
.auth {
  min-height: 100vh;
  display: grid;
  place-items: center;
  padding: var(--gap-xl);
}
.card {
  width: 100%;
  max-width: 380px;
  padding: var(--gap-xl);
  border: var(--line-width) solid var(--line);
  border-radius: var(--radius);
  background: var(--panel);
  backdrop-filter: blur(12px);
}
h1 { font-size: 24px; margin: var(--gap-sm) 0 var(--gap-lg); }
.field { display: block; margin-bottom: var(--gap-md); }
.label { display: block; font-size: 12px; color: var(--text-dim); margin-bottom: 4px; }
input[type='email'],
input[type='password'],
input[type='text'] {
  width: 100%;
  padding: 8px 10px;
  border: var(--line-width) solid var(--line);
  border-radius: var(--radius-sm);
  background: transparent;
  font: inherit;
}
.code-row { display: flex; gap: var(--gap-sm); }
.code-row input { flex: 1 1 auto; }
.ghost {
  flex: 0 0 auto;
  padding: 0 12px;
  border: var(--line-width) solid var(--line);
  border-radius: var(--radius-sm);
  background: transparent;
  font-size: 12px;
  cursor: pointer;
  white-space: nowrap;
}
.ghost:disabled { color: var(--text-dim); cursor: not-allowed; }
.remember { display: flex; align-items: center; gap: 6px; font-size: 12px; color: var(--text-dim); margin-bottom: var(--gap-md); }
.primary {
  width: 100%;
  padding: 10px;
  border: var(--line-width) solid var(--accent);
  border-radius: var(--radius-sm);
  background: var(--accent);
  color: #fff;
  font-weight: 600;
  cursor: pointer;
}
.primary:disabled { opacity: 0.5; cursor: not-allowed; }
.err { color: var(--danger); font-size: 12px; margin: var(--gap-sm) 0; }
.ok { color: var(--ok); font-size: 12px; margin: var(--gap-sm) 0; }
.links { display: flex; justify-content: space-between; margin-top: var(--gap-md); }
.link {
  border: none;
  background: transparent;
  color: var(--text-dim);
  font-size: 12px;
  cursor: pointer;
  padding: 0;
  text-decoration: underline;
}
</style>
