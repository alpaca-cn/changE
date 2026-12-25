<script setup lang="ts">
import painting from '../assets/about/oil-painting.jpg'
import { APP_VERSION, BUILD_TIME, buildTimeText } from '../api/version'

/**
 * 关于与致谢。
 *
 * ## 2026-12-11：桌面端的更新逻辑整段删除
 *
 * 旧版这里有一整套「检查更新 → 下载 → 静默安装 → 重启」的状态机，靠
 * `@tauri-apps/plugin-updater` 与 `plugin-process` 干活。
 *
 * Web 版没有安装包：**刷新页面就是最新版本**。所以整段删掉，只留版本号与
 * 构建时间 —— 它们仍然有用，报问题时能说出是哪个版本。
 */

/** 数据来源与许可。这几份资产随构建产物一起发，许可证要求署名。 */
const sources = [
  {
    name: '动作库',
    from: 'free-exercise-db',
    license: 'Unlicense（公有领域）',
  },
  {
    name: '3D 肌肉模型',
    from: 'Z-Anatomy',
    license: 'CC BY-SA 4.0',
  },
  {
    name: '3D 皮肤',
    from: 'BodyParts3D',
    license: 'CC BY 4.0',
  },
]
</script>

<template>
  <section class="page">
    <p class="eyebrow">我的</p>
    <h2>关于与致谢</h2>

    <div class="hero">
      <img :src="painting" alt="训练者的油画" />
      <div class="cap">
        <p class="who">本项目的两幅配图由作者本人提供</p>
        <p class="note">它们仅用于界面装饰。</p>
      </div>
    </div>

    <section class="block">
      <h3>数据来源</h3>
      <p class="hint">这几份第三方数据与模型各有许可，要求署名。</p>
      <ul class="sources">
        <li v-for="s in sources" :key="s.name">
          <span class="nm">{{ s.name }}</span>
          <span class="from">{{ s.from }}</span>
          <span class="lic">{{ s.license }}</span>
        </li>
      </ul>
    </section>

    <section class="block">
      <h3>版本</h3>
      <p class="hint">
        当前 <b class="mono">{{ APP_VERSION }}</b> ·
        构建于 <span class="mono">{{ buildTimeText(BUILD_TIME) }}</span>
      </p>
      <p class="hint tip">
        Web 版不需要安装，也不用检查更新 —— 打开或刷新页面就是最新版本。
      </p>
    </section>

    <section class="block">
      <h3>关于这个项目</h3>
      <p class="hint">
        changE 是一个健身记录与知识库问答工具。你的训练、饮食、身体数据都存在
        服务端，只有你登录后能看到；知识库分为公共库与你的个人库，
        问问题时两路自动合并检索。
      </p>
      <p class="hint">
        智能体的回答基于检索到的资料，但它**不是医生**。涉及伤病、用药、
        饮食障碍的问题，请找专业人士。
      </p>
    </section>
  </section>
</template>

<style scoped>
.page {
  margin-inline: auto;
  padding: var(--gap-xl);
  max-width: 960px;
}
h2 { font-size: 26px; margin: var(--gap-sm) 0 var(--gap-md); }

/* 竖幅油画整幅放，不裁：它本身就是一个成品，裁了就只剩构图碎片 */
.hero { display: flex; gap: var(--gap-lg); align-items: flex-start; margin-top: var(--gap-md); }
.hero img {
  width: 260px;
  height: auto;
  display: block;
  border-radius: var(--radius);
  border: var(--line-width) solid var(--line);
}
.cap { padding-top: var(--gap-sm); min-width: 0; }
.cap .who { margin: 0; font-size: 13px; }
.cap .note { margin: 6px 0 0; font-size: 11px; color: var(--eyebrow); line-height: 1.7; }

.block { margin-top: var(--gap-xl); }
h3 { font-size: 15px; }
.hint { color: var(--text-dim); font-size: 12px; line-height: 1.8; margin: var(--gap-sm) 0 var(--gap-md); }
.hint code { font-family: var(--mono); font-size: 11px; }

.sources { list-style: none; margin: 0; padding: 0; border-top: var(--line-width) solid var(--line); }
.sources li {
  display: grid;
  grid-template-columns: 1fr auto;
  gap: 4px var(--gap-md);
  padding: 10px 0;
  border-bottom: var(--line-width) solid var(--line);
  font-size: 12px;
}
.nm { font-weight: 500; }
.from { color: var(--text-dim); font-family: var(--mono); font-size: 11px; }
.lic { grid-column: 2; text-align: right; color: var(--eyebrow); font-size: 11px; }

.mono { font-family: var(--mono); font-variant-numeric: tabular-nums; }
.tip { margin-top: var(--gap-md); color: var(--eyebrow); }

/* P9：窄屏时画与说明竖排，图不再把说明挤成一列一个字 */
@media (max-width: 720px) {
  .hero { flex-direction: column; gap: var(--gap-md); }
  .hero img { width: min(240px, 100%); }
}
</style>
