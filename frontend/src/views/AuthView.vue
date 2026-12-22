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
 *
 * ## 2026-12-22 P7：品牌舞台
 *
 * 登录页是用户看到的第一屏，所以给它一个真正的「开场」：左边衬线大标题
 * 逐行从下方升起（参考站同款 overflow + translateY）、副文与三枚特点行
 * 按节奏渐次上浮；右边一张液态玻璃卡片装表单。窄屏只留卡片（标题并进卡片
 * 上方的眉标）。所有入场动画在 prefers-reduced-motion 下直接停在终态。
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
  <div class="auth-stage">
    <!-- 环境光：三团很淡的暖光缓慢漂移，玻璃卡片折射它们 -->
    <div class="ambient" aria-hidden="true">
      <span class="orb orb-a" />
      <span class="orb orb-b" />
      <span class="orb orb-c" />
    </div>

    <div class="stage-inner">
      <!-- 左：品牌开场。每行标题用 overflow:hidden 裁切，内层从 105% 升起 -->
      <section class="pitch" aria-label="产品介绍">
        <div class="brand">
          <span class="seal" aria-hidden="true">E</span>
          <span class="brand-name">chang<i>E</i></span>
        </div>

        <h2 class="headline">
          <span class="line"><span class="line-inner">练得怎么样，</span></span>
          <span class="line"><span class="line-inner">吃得对不对，</span></span>
          <span class="line"><span class="line-inner accent">让记录自己说话。</span></span>
        </h2>

        <p class="sub">
          一个只管你自己的训练与饮食记录系统：每周容量、进步曲线、身体数据与
          会查你资料的知识库助手，都存在同一处。
        </p>

        <ul class="points">
          <li><span class="pt-no">01</span><span class="pt-cn">训练与饮食，一组一餐地记</span></li>
          <li><span class="pt-no">02</span><span class="pt-cn">每周容量与进步曲线，自动算好</span></li>
          <li><span class="pt-no">03</span><span class="pt-cn">私人知识库，智能体只认你的资料</span></li>
        </ul>

        <p class="foot">数据按账号保存在服务端 · 不训练你，也不卖补剂</p>
      </section>

      <!-- 右：液态玻璃卡片表单 -->
      <section class="card liquid-card">
        <p class="eyebrow card-eyebrow">changE</p>
        <h2 class="card-title">{{ title }}</h2>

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
      </section>
    </div>
  </div>
</template>

<style scoped>
.auth-stage {
  position: relative;
  min-height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: clamp(20px, 4vw, 56px);
  overflow: hidden;
}

.ambient {
  position: absolute;
  inset: 0;
  pointer-events: none;
  overflow: hidden;
}
.orb {
  position: absolute;
  border-radius: 50%;
  filter: blur(70px);
  opacity: 0.9;
  animation: auth-drift 26s var(--ease-in-out) infinite alternate;
}
.orb-a {
  width: 46vw;
  height: 46vw;
  left: -10vw;
  top: -14vw;
  background: radial-gradient(closest-side, rgba(196, 148, 74, 0.32), transparent);
}
.orb-b {
  width: 40vw;
  height: 40vw;
  right: -8vw;
  top: 4vw;
  background: radial-gradient(closest-side, rgba(124, 146, 118, 0.24), transparent);
  animation-delay: -9s;
  animation-duration: 32s;
}
.orb-c {
  width: 38vw;
  height: 38vw;
  left: 32vw;
  bottom: -18vw;
  background: radial-gradient(closest-side, rgba(205, 152, 140, 0.24), transparent);
  animation-delay: -16s;
  animation-duration: 38s;
}
@keyframes auth-drift {
  from { transform: translate3d(-22px, -14px, 0) scale(1); }
  to { transform: translate3d(26px, 20px, 0) scale(1.1); }
}

.stage-inner {
  position: relative;
  z-index: 1;
  width: 100%;
  max-width: 1080px;
  display: grid;
  grid-template-columns: minmax(0, 1.15fr) minmax(340px, 400px);
  gap: clamp(28px, 5vw, 76px);
  align-items: center;
}

/* ── 左：品牌开场 ─────────────────────────────────────── */
.pitch { min-width: 0; }

.brand {
  display: flex;
  align-items: center;
  gap: 13px;
  animation: fade-down 0.6s var(--ease-out) both;
}
.seal {
  width: 46px;
  height: 46px;
  display: grid;
  place-items: center;
  border-radius: 14px;
  background: linear-gradient(140deg, #c79a4e, var(--accent) 62%, #8f6a25);
  color: #fff;
  font-family: var(--serif);
  font-size: 25px;
  font-weight: 700;
  line-height: 1;
  box-shadow: inset 0 1.5px 0 rgba(255, 255, 255, 0.45), 0 10px 26px -4px rgba(143, 106, 37, 0.42);
}
.brand-name {
  font-family: var(--serif);
  font-size: 26px;
  font-weight: 700;
  letter-spacing: 0.08em;
  color: var(--text);
}
.brand-name i { font-style: normal; color: var(--accent); }

.headline {
  margin: clamp(26px, 3.4vw, 42px) 0 clamp(18px, 2vw, 26px);
  font-family: var(--serif);
  font-size: clamp(36px, 4.6vw, 60px);
  font-weight: 700;
  line-height: 1.16;
  letter-spacing: -0.035em;
  color: var(--hero);
}
.line {
  display: block;
  overflow: hidden;
  padding-bottom: 0.08em;
}
.line-inner {
  display: block;
  transform: translateY(108%);
  animation: line-rise 0.95s var(--ease-out) both;
}
.line:nth-child(1) .line-inner { animation-delay: 0.1s; }
.line:nth-child(2) .line-inner { animation-delay: 0.22s; }
.line:nth-child(3) .line-inner { animation-delay: 0.34s; }
/* 强调行不靠渐变字：用铜色 + 下方一道手绘感短划 */
.line-inner.accent {
  color: var(--accent);
  position: relative;
  display: inline-block;
}
.line-inner.accent::after {
  content: '';
  position: absolute;
  left: 2px;
  right: 12%;
  bottom: 0.04em;
  height: 3px;
  border-radius: 2px;
  background: linear-gradient(to right, rgba(181, 137, 58, 0.65), rgba(181, 137, 58, 0.05));
  transform-origin: left;
  animation: rule-grow 0.8s var(--ease-out) 0.95s both;
}
@keyframes line-rise {
  from { transform: translateY(108%); }
  to { transform: translateY(0); }
}
@keyframes rule-grow {
  from { transform: scaleX(0); }
  to { transform: scaleX(1); }
}

.sub {
  margin: 0 0 clamp(20px, 2.4vw, 30px);
  max-width: 34em;
  font-size: clamp(14px, 1.15vw, 16px);
  line-height: 1.75;
  color: var(--text-dim);
  animation: fade-up 0.8s var(--ease-out) 0.5s both;
}

.points {
  list-style: none;
  margin: 0 0 clamp(18px, 2vw, 26px);
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 10px;
  animation: fade-up 0.8s var(--ease-out) 0.66s both;
}
.points li {
  display: flex;
  align-items: baseline;
  gap: 12px;
  font-size: 13px;
  color: var(--text);
}
.pt-no {
  font-family: var(--mono);
  font-size: 10px;
  font-weight: 600;
  letter-spacing: 0.1em;
  color: var(--accent);
}
.pt-cn { color: var(--text-dim); }

.foot {
  margin: 0;
  font-size: 11px;
  color: var(--eyebrow);
  letter-spacing: 0.02em;
  animation: fade-up 0.8s var(--ease-out) 0.8s both;
}

/* ── 右：玻璃卡片 ─────────────────────────────────────── */
.liquid-card {
  position: relative;
  padding: clamp(24px, 3vw, 36px);
  border-radius: 24px;
  border: 1px solid rgba(255, 255, 255, 0.85);
  background: var(--liquid-bg);
  -webkit-backdrop-filter: blur(var(--liquid-blur)) saturate(var(--liquid-sat));
  backdrop-filter: blur(var(--liquid-blur)) saturate(var(--liquid-sat));
  box-shadow: var(--liquid-shadow), var(--liquid-highlight), var(--liquid-refract);
  animation: card-in 0.9s var(--ease-out) 0.28s both;
}
@keyframes card-in {
  from { opacity: 0; transform: translateY(22px) scale(0.985); }
  to { opacity: 1; transform: none; }
}

.card-eyebrow {
  margin: 0 0 6px;
  color: var(--accent);
  font-size: 10px;
}
.card-title {
  font-size: 26px;
  margin: 0 0 clamp(18px, 2vw, 26px);
  letter-spacing: -0.02em;
}

.field { display: block; margin-bottom: var(--gap-md); }
.label {
  display: block;
  font-size: 12px;
  font-weight: 600;
  color: var(--text-dim);
  margin-bottom: 6px;
}
fieldset, input[type='email'], input[type='password'], input[type='text'] {
  width: 100%;
  padding: 11px 13px;
  border: 1px solid rgba(160, 140, 110, 0.28);
  border-radius: 12px;
  background: rgba(255, 255, 255, 0.62);
  font: inherit;
  color: var(--text);
  outline: none;
  transition: border-color var(--dur-fast) var(--ease-out), box-shadow var(--dur-fast) var(--ease-out), background var(--dur-fast) var(--ease-out);
}
input::placeholder { color: var(--eyebrow); }
input:hover { border-color: rgba(181, 137, 58, 0.45); }
input:focus {
  border-color: var(--accent);
  background: rgba(255, 255, 255, 0.9);
  box-shadow: 0 0 0 4px rgba(181, 137, 58, 0.14);
}

.code-row { display: flex; gap: var(--gap-sm); }
.code-row input { flex: 1 1 auto; min-width: 0; }
.ghost {
  flex: 0 0 auto;
  padding: 0 13px;
  border: 1px solid rgba(160, 140, 110, 0.28);
  border-radius: 12px;
  background: rgba(255, 255, 255, 0.5);
  color: var(--text-dim);
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
  white-space: nowrap;
  transition: border-color var(--dur-fast) var(--ease-out), color var(--dur-fast) var(--ease-out);
}
.ghost:hover:not(:disabled) { border-color: var(--accent); color: var(--accent); }
.ghost:disabled { color: var(--text-dim); cursor: not-allowed; opacity: 0.7; }

.remember {
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: 12px;
  color: var(--text-dim);
  margin-bottom: var(--gap-md);
}
.remember input { accent-color: var(--accent); }

.primary {
  width: 100%;
  height: 44px;
  padding: 0 14px;
  border: none;
  border-radius: 12px;
  background: linear-gradient(135deg, #c79a4e, var(--accent) 58%, #9a7228);
  color: #fff;
  font-weight: 600;
  font-size: 15px;
  letter-spacing: 0.02em;
  cursor: pointer;
  box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.4), 0 10px 24px -8px rgba(143, 106, 37, 0.55);
  transition: transform 120ms var(--ease-out), box-shadow var(--dur-fast) ease, filter var(--dur-fast) ease;
}
.primary:hover:not(:disabled) { filter: brightness(1.04); box-shadow: inset 0 1px 0 rgba(255, 255, 255, 0.4), 0 14px 30px -8px rgba(143, 106, 37, 0.6); }
.primary:active:not(:disabled) { transform: scale(0.98); }
.primary:disabled { opacity: 0.55; cursor: not-allowed; box-shadow: none; filter: saturate(0.7); }

.err { color: var(--danger); font-size: 12px; margin: var(--gap-sm) 0; }
.ok { color: var(--ok); font-size: 12px; margin: var(--gap-sm) 0; }

.links {
  display: flex;
  justify-content: space-between;
  gap: 12px;
  margin-top: var(--gap-md);
}
.link {
  border: none;
  background: transparent;
  color: var(--text-dim);
  font-size: 12px;
  cursor: pointer;
  padding: 2px 0;
  text-decoration: underline;
  text-underline-offset: 3px;
  text-decoration-color: rgba(160, 140, 110, 0.5);
}
.link:hover { color: var(--accent); text-decoration-color: var(--accent); }

@keyframes fade-up {
  from { opacity: 0; transform: translateY(16px); }
  to { opacity: 1; transform: none; }
}
@keyframes fade-down {
  from { opacity: 0; transform: translateY(-10px); }
  to { opacity: 1; transform: none; }
}

/* 窄屏：只留卡片；品牌并进卡片标题上方，不渲染大标题区 */
@media (max-width: 900px) {
  .stage-inner { grid-template-columns: 1fr; max-width: 440px; }
  .pitch { display: none; }
  .card-eyebrow { display: block; }
}

@media (prefers-reduced-motion: reduce) {
  .orb, .seal, .brand, .headline .line-inner, .line-inner.accent::after,
  .sub, .points, .foot, .liquid-card {
    animation: none !important;
    opacity: 1 !important;
    transform: none !important;
  }
  .line-inner { transform: none !important; }
}
</style>
