<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import SessionList from '../components/SessionList.vue'
import VolumePanel from '../components/VolumePanel.vue'
import { dailyNutrition, type DailyNutrition } from '../api/nutrition'
import vReveal from '../directives/reveal'
import { recentSessions, weeklyVolume, type SessionSummary, type WeeklyVolume } from '../api/training'
import { getGoal, goalPercent, goalRemaining, goalTone, type DailyGoal, type GoalTone } from '../api/goals'
// 用户提供的素材。走 Vite 的静态资源管线（不是 public/），这样文件名会带 hash，
// 也不会被 release 资源检查漏掉。
import heroImg from '../assets/hero/pose-night.jpg'

const router = useRouter()

const volume = ref<WeeklyVolume | null>(null)
const volumeError = ref<string | null>(null)
const sessions = ref<SessionSummary[]>([])
const sessionsError = ref<string | null>(null)

/** 今天吃了多少。**不传日期**——「今天」由后端决定（前端自己算会在跨零点/跨时区时和后端不一致）。 */
const intake = ref<DailyNutrition | null>(null)
const intakeError = ref<string | null>(null)

/** P9：每日营养目标。没设过 → 四项全 null；读取失败按「没设」处理（不拖垮今天的其它卡片）。 */
const goal = ref<DailyGoal | null>(null)

/** 热量进度：{ pct, tone, remaining }；没有热量目标时 null。 */
const kcalProgress = computed(() => {
  const g = goal.value
  if (g === null || g.kcal === null) return null
  const eaten = intake.value?.nutrition.kcal ?? 0
  return { pct: goalPercent(eaten, g.kcal) ?? 0, tone: goalTone(eaten, g.kcal) as GoalTone, remaining: goalRemaining(eaten, g.kcal) ?? 0, goal: g.kcal, eaten }
})

/** 三项宏量的进度（只列设了目标的那几项）。 */
const macroProgress = computed(() => {
  const g = goal.value
  const n = intake.value?.nutrition
  if (g === null || n === undefined) return []
  const rows: Array<{ key: 'protein' | 'carb' | 'fat'; label: string; eaten: number; goal: number | null; pct: number | null; tone: GoalTone | null; remaining: number | null }> = [
    { key: 'protein', label: '蛋白', eaten: n.protein, goal: g.protein, pct: goalPercent(n.protein, g.protein), tone: goalTone(n.protein, g.protein), remaining: goalRemaining(n.protein, g.protein) },
    { key: 'carb', label: '碳水', eaten: n.carb, goal: g.carb, pct: goalPercent(n.carb, g.carb), tone: goalTone(n.carb, g.carb), remaining: goalRemaining(n.carb, g.carb) },
    { key: 'fat', label: '脂肪', eaten: n.fat, goal: g.fat, pct: goalPercent(n.fat, g.fat), tone: goalTone(n.fat, g.fat), remaining: goalRemaining(n.fat, g.fat) },
  ]
  return rows.filter((r) => r.goal !== null)
})

/**
 * 本周训练次数。
 *
 * 只在拿到周区间之后才算——`sessionDate` 与 `weekStart` 都是 `YYYY-MM-DD`，
 * 字符串比较就是日期比较（不需要 new Date，也就不会踩时区）。
 * 拿不到区间时返回 null，让界面说「正在读取」而不是说「0 次」——
 * 「还没读到」与「真的是 0 次」是两件事。
 */
const sessionsThisWeek = computed(() => {
  const v = volume.value
  if (v === null) return null
  return sessions.value.filter(
    (s) => s.sessionDate >= v.weekStart && s.sessionDate <= v.weekEnd,
  ).length
})


const heroSub = computed(() => {
  const n = sessionsThisWeek.value
  if (n === null) return '正在读取本周数据…'
  return n === 0 ? '本周还没有训练 · 练一次也算' : `本周 ${n} 次训练`
})

/** 本周总组数（原始组数，不是折算后的）。拿不到容量时说 null。 */
const setsThisWeek = computed(() => {
  const v = volume.value
  if (v === null) return null
  return sessions.value
    .filter((s) => s.sessionDate >= v.weekStart && s.sessionDate <= v.weekEnd)
    .reduce((n, s) => n + (s.sets ?? 0), 0)
})

/** 漏练的肌群名（0 组的那些），给概览卡最后一行。 */
const untrained = computed(() => {
  const v = volume.value
  if (v === null) return []
  return v.muscles.filter((m) => m.sets <= 0).map((m) => m.nameZh)
})

/** 错误一律显示 `message`：ApiError 是后端的中文校验文案，ApiTransportError 是外壳给的。 */
function reason(e: unknown): string {
  return e instanceof Error ? e.message : String(e)
}

async function load() {
  // 两个请求各自 try/catch：周容量挂了不该把「最近训练」也拖成一片空白。
  try {
    volume.value = await weeklyVolume()
    volumeError.value = null
  } catch (e) {
    volumeError.value = reason(e)
  }
  try {
    sessions.value = await recentSessions()
    sessionsError.value = null
  } catch (e) {
    sessionsError.value = reason(e)
  }
  // 第三个面板单独 try/catch：饮食挂了不该把训练那两块也拖成空白
  try {
    intake.value = await dailyNutrition()
    intakeError.value = null
  } catch (e) {
    intake.value = null
    intakeError.value = reason(e)
  }
  // 目标单独 try/catch：读不到目标只当「没设」，不能把今天吃了多少也拖成空白
  try {
    goal.value = await getGoal()
  } catch {
    goal.value = null
  }
}

onMounted(() => {
  void load()
})
</script>

<template>
  <section class="page">
    <!--
      hero：整页唯一的一块深色（--hero）。照片是用户提供的素材，
      左侧压一层渐变把文字衬出来。这块**不依赖任何请求**，所以数据全挂时
      页面仍然有身份与入口——「失败不能白屏」靠的是它。
    -->
    <div class="hero" :style="{ backgroundImage: `url(${heroImg})` }">
      <div class="scrim" />
      <div class="hero-ct">
        <p class="eyebrow hero-anim hero-anim-1">今日</p>
        <h2 class="hero-title hero-anim hero-anim-2">今天你健身了吗</h2>
        <p class="hero-sub hero-anim hero-anim-3">{{ heroSub }}</p>
      </div>
      <button class="hero-cta" @click="router.push('/training')">开始训练</button>
    </div>

    <!--
      概览带：两张卡**压在 hero 下沿上**（负外边距），像贴在照片上。
      这是参考图里那种「卡片浮在画面上」的做法——单纯往下排会变成一条条列表。
    -->
    <div class="band" v-reveal>
      <div class="card overview glass">
        <div class="card-head">
          <span class="caps">本周进度</span>
          <span class="week mono">{{ volume?.weekStart ?? '—' }} → {{ volume?.weekEnd ?? '—' }}</span>
        </div>

        <div class="overview-body">
          <div class="ring-wrap">
            <div class="ring">
              <svg width="96" height="96" viewBox="0 0 96 96" aria-hidden="true">
                <circle cx="48" cy="48" r="41" fill="none" stroke="var(--line)" stroke-width="4" />
                <circle
                  cx="48"
                  cy="48"
                  r="41"
                  fill="none"
                  stroke="var(--accent)"
                  stroke-width="4"
                  stroke-linecap="round"
                  :stroke-dasharray="`${Math.min(1, (sessionsThisWeek ?? 0) / 4) * 257.6} 257.6`"
                  transform="rotate(-90 48 48)"
                />
              </svg>
              <div class="ring-num">
                <b>{{ sessionsThisWeek ?? '—' }}</b>
                <span>次</span>
              </div>
            </div>
            <p class="ring-cap">本周训练</p>
          </div>

          <div class="facts">
            <div class="fact">
              <span class="k">总组数</span>
              <span class="v mono">{{ setsThisWeek ?? '—' }}</span>
            </div>
            <div class="fact">
              <span class="k">漏练肌群</span>
              <span class="v">{{ untrained.length === 0 ? '无' : `${untrained.length} 块` }}</span>
            </div>
            <div class="fact">
              <span class="k">最需要补</span>
              <span class="v small">{{ untrained.slice(0, 3).join('、') || '—' }}</span>
            </div>
          </div>
        </div>
      </div>

      <div class="card intake-card glass">
        <div class="card-head">
          <span class="caps">今天吃了多少</span>
          <span class="week mono">{{ intake?.meals ?? 0 }} 餐 · {{ intake?.items ?? 0 }} 条目</span>
        </div>
        <p v-if="intakeError" class="err">{{ intakeError }}</p>
        <template v-else>
          <p class="big">
            {{ intake?.nutrition.kcal ?? 0 }} <small>千卡</small>
          </p>
          <div class="macros">
            <span>蛋白 <b>{{ intake?.nutrition.protein ?? 0 }}</b> g</span>
            <span>碳水 <b>{{ intake?.nutrition.carb ?? 0 }}</b> g</span>
            <span>脂肪 <b>{{ intake?.nutrition.fat ?? 0 }}</b> g</span>
          </div>

          <!-- P9：设了目标才画进度。热量一条主进度 + 设了目标的宏量各一小条。 -->
          <div v-if="kcalProgress" class="goal-progress" :class="`tone-${kcalProgress.tone}`">
            <div class="goal-row">
              <span class="goal-label">热量目标 {{ kcalProgress.goal }} 千卡</span>
              <span class="goal-remain">
                {{ kcalProgress.remaining > 0 ? `还差 ${kcalProgress.remaining} 千卡` : kcalProgress.remaining < 0 ? `超出 ${Math.abs(kcalProgress.remaining)} 千卡` : '正好达标' }}
              </span>
            </div>
            <div class="goal-bar" role="progressbar" :aria-valuenow="kcalProgress.pct" aria-valuemin="0" aria-valuemax="100" :aria-label="`热量进度 ${kcalProgress.pct}%`">
              <span class="goal-fill" :style="{ width: kcalProgress.pct + '%' }" />
            </div>
            <div v-if="macroProgress.length > 0" class="goal-macros">
              <div v-for="m in macroProgress" :key="m.key" class="goal-macro" :class="`tone-${m.tone}`">
                <span class="gm-name">{{ m.label }}</span>
                <span class="gm-bar"><i :style="{ width: (m.pct ?? 0) + '%' }" /></span>
                <span class="gm-num">{{ Math.round(m.eaten) }}<small>/{{ m.goal }}</small></span>
              </div>
            </div>
          </div>
        </template>
      </div>
    </div>

    <!--
      设计文档「两处刻意的界面设计」第 1 条：**「本周容量」放首页最显眼位置**。
      「腹/核心本周 0 组」这类提醒，只有让人躲不掉才有用。所以它排在最近训练之前。
      v-reveal 挂在各自的舞台容器上：滚到哪，哪一块才依次升起。
    -->
    <div class="stage-block" v-reveal>
      <VolumePanel :volume="volume" :error="volumeError" />
    </div>

    <div class="stage-block" v-reveal>
      <SessionList :sessions="sessions" :error="sessionsError" />
    </div>
  </section>
</template>

<style scoped>
.page {
  margin-inline: auto; padding: var(--gap-xl); max-width: 1440px; }

/* ── hero ─────────────────────────────────────────────── */
.hero {
  position: relative;
  min-height: 300px;
  border-radius: var(--radius);
  overflow: hidden;
  background-color: var(--hero);
  background-size: cover;
  background-position: 68% 32%;
  display: flex;
  flex-direction: column;
  justify-content: flex-end;
  /* 慢速推近：照片从 1.06 倍缓缓落到 1 倍，像镜头刚停稳（只在进入时一次） */
  animation: hero-settle 1.4s var(--ease-out) both;
}
@keyframes hero-settle {
  from { opacity: 0; transform: translateY(10px) scale(0.992); }
  to { opacity: 1; transform: none; }
}

/* 左深右透：文字压在左边，照片的主体留在右边 */
.scrim {
  position: absolute;
  inset: 0;
  background: linear-gradient(
    96deg,
    rgba(12, 11, 9, 0.94) 0%,
    rgba(12, 11, 9, 0.8) 34%,
    rgba(12, 11, 9, 0.28) 62%,
    rgba(12, 11, 9, 0.05) 100%
  );
}

.hero-ct {
  position: relative;
  padding: var(--gap-lg) 30px 96px;
}

/* hero 里的小标签与副标题要跟着翻成浅色，否则在深底上读不出来 */
.hero .eyebrow { color: rgba(244, 242, 237, 0.52); }

.hero h2 {
  font-size: 34px;
  margin: 6px 0 0;
  color: #f7f5f0;
  letter-spacing: -0.01em;
}

.hero-sub { margin: 10px 0 0; font-size: 12px; color: rgba(244, 242, 237, 0.62); }

/* 渐进展示：hero 内三行（日期眉标 → 标题 → 状态副文）依次上浮，间隔 110ms。
   backwards 填充：延迟期间停在起始态，结束后交还给正常样式（不压后续 hover）。 */
.hero-anim {
  animation: hero-line-rise 0.8s var(--ease-out) backwards;
}
.hero-anim-1 { animation-delay: 0.08s; }
.hero-anim-2 { animation-delay: 0.2s; }
.hero-anim-3 { animation-delay: 0.34s; }
@keyframes hero-line-rise {
  from { opacity: 0; transform: translateY(16px); }
  to { opacity: 1; transform: none; }
}
/* 主按钮压在 hero 右下角：它是这一页唯一的动作 */
.hero-cta {
  position: absolute;
  right: 24px;
  bottom: 24px;
  background: var(--accent);
  border-color: var(--accent);
  color: #fff;
  font-weight: 600;
  padding: 9px 18px;
}

/* ── 概览带：压在 hero 下沿 ─────────────────────────────── */
.band {
  position: relative;
  display: grid;
  grid-template-columns: 1.35fr 1fr;
  gap: var(--gap-md);
  margin: -72px var(--gap-md) 0;
}

.card {
  background: var(--panel);
  border: var(--line-width) solid var(--line);
  border-radius: var(--radius);
  padding: var(--gap-md);
  box-shadow: 0 8px 24px rgba(26, 26, 26, 0.06);
}

.card-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: var(--gap-sm);
  margin-bottom: var(--gap-sm);
}

.caps {
  font-size: 10px;
  letter-spacing: var(--eyebrow-tracking);
  color: var(--eyebrow);
  font-weight: 600;
}

.week { font-size: 10px; color: var(--eyebrow); }
.mono { font-family: var(--mono); font-variant-numeric: tabular-nums; }

.overview-body { display: flex; align-items: center; gap: var(--gap-md); }

.ring-wrap { flex: none; text-align: center; }
.ring { position: relative; width: 96px; height: 96px; }

.ring-num {
  position: absolute;
  inset: 0;
  display: flex;
  align-items: baseline;
  justify-content: center;
  gap: 2px;
  padding-top: 34px;
}
.ring-num b { font-size: 24px; font-weight: 600; font-variant-numeric: tabular-nums; }
.ring-num span { font-size: 10px; color: var(--eyebrow); }

.ring-cap { margin: 4px 0 0; font-size: 10px; color: var(--eyebrow); }

.facts { flex: 1 1 auto; min-width: 0; }
.fact {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: var(--gap-sm);
  padding: 6px 0;
  border-bottom: var(--line-width) solid var(--line-soft);
}
.fact:last-child { border-bottom: none; }
.fact .k { font-size: 11px; color: var(--text-dim); }
.fact .v { font-size: 17px; font-weight: 600; font-variant-numeric: tabular-nums; }
.fact .v.small { font-size: 12px; font-weight: 500; }

.intake-card .big {
  margin: 4px 0 0;
  font-size: 34px;
  font-weight: 600;
  line-height: 1;
  letter-spacing: -0.02em;
  font-variant-numeric: tabular-nums;
}
.intake-card .big small { font-size: 12px; font-weight: 400; color: var(--eyebrow); }

.macros {
  display: flex;
  flex-wrap: wrap;
  gap: 4px var(--gap-md);
  margin-top: var(--gap-md);
  font-size: 11px;
  color: var(--text-dim);
}
.macros b { color: var(--text); font-weight: 600; font-variant-numeric: tabular-nums; }

.err { color: var(--danger); }

/* ── P9：每日目标进度 ─────────────────────────────────────── */
.goal-progress { margin-top: var(--gap-sm); padding-top: var(--gap-sm); border-top: var(--line-width) solid var(--line-soft); }
.goal-row { display: flex; align-items: baseline; justify-content: space-between; gap: var(--gap-sm); }
.goal-label { font-size: 10px; letter-spacing: 0.06em; color: var(--eyebrow); }
.goal-remain { font-size: 11px; color: var(--text-dim); font-variant-numeric: tabular-nums; }
.goal-bar { height: 5px; margin-top: 5px; border-radius: 999px; background: var(--line-soft); overflow: hidden; }
.goal-fill { display: block; height: 100%; border-radius: inherit; background: var(--accent); transition: width 420ms var(--ease-out); }
.goal-progress.tone-near .goal-fill { background: var(--ok); }
.goal-progress.tone-over .goal-fill { background: var(--danger); }
.goal-progress.tone-over .goal-remain { color: var(--danger); }
.goal-progress.tone-near .goal-remain { color: var(--ok); }
.goal-macros { display: flex; flex-wrap: wrap; gap: 4px var(--gap-md); margin-top: 7px; }
.goal-macro { flex: 0 1 auto; max-width: 100%; min-width: 0; }
.goal-macro { display: flex; align-items: center; gap: 4px; font-size: 10px; color: var(--text-dim); min-width: 0; }
.gm-name { flex: none; }
.gm-bar { flex: 1 1 auto; height: 3px; border-radius: 999px; background: var(--line-soft); overflow: hidden; min-width: 14px; }
.gm-bar i { display: block; height: 100%; background: var(--accent); border-radius: inherit; transition: width 420ms var(--ease-out); }
.goal-macro.tone-near .gm-bar i { background: var(--ok); }
.goal-macro.tone-over .gm-bar i { background: var(--danger); }
.gm-num { flex: none; font-variant-numeric: tabular-nums; }
.gm-num small { color: var(--eyebrow); font-size: 9px; }

/* 概览卡里的数字、圆环与条目给一点呼应：进入后环形描边从 0 画起 */
.ring circle:nth-child(2) {
  animation: ring-draw 1.2s var(--ease-out) 0.45s both;
}
@keyframes ring-draw {
  from { stroke-dashoffset: 257.6; }
  to { stroke-dashoffset: 0; }
}

.stage-block { margin-top: 0; }

/* 窄屏：概览带改成单列，负外边距也要收一收，否则卡片会盖住 hero 的字 */
@media (max-width: 760px) {
  .band { grid-template-columns: 1fr; margin: -40px var(--gap-sm) 0; }
  .hero-ct { padding-bottom: 72px; }
}

@media (prefers-reduced-motion: reduce) {
  .hero, .hero-anim, .ring circle:nth-child(2) {
    animation: none !important;
    opacity: 1 !important;
    transform: none !important;
    stroke-dashoffset: 0 !important;
  }
}
</style>
