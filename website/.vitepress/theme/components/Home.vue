<script setup>
import { computed } from 'vue'
import { useData, withBase } from 'vitepress'

const { lang } = useData()
const isZh = computed(() => lang.value === 'zh-CN')
const t = (zh, en) => (isZh.value ? zh : en)

const github = 'https://github.com/oryx-labs/SuperAgent'
const demo = 'http://superagent.robustmq.com'
const docsFeatures = computed(() =>
  withBase(isZh.value ? '/zh/docs/features' : '/docs/features')
)
const docsStart = computed(() =>
  withBase(isZh.value ? '/zh/docs/getting-started' : '/docs/getting-started')
)
const docsWhy = computed(() => withBase(isZh.value ? '/zh/docs/why' : '/docs/why'))
const docsArch = computed(() => withBase(isZh.value ? '/zh/docs/architecture' : '/docs/architecture'))
const img = (name) => withBase(`/diagrams/${name}-${isZh.value ? 'zh' : 'en'}.jpg`)

const check = 'M20 6L9 17l-5-5'
const cross = 'M18 6L6 18M6 6l12 12'

const pillars = computed(() => [
  t('工作沉淀为资产', 'Work becomes assets'),
  t('协作与交接', 'Collaboration & handover'),
  t('模型中立,越用越省', 'Model-neutral, lower cost'),
  t('看得清,管得住', 'Visible and controlled'),
])

const personal = computed(() => [
  t('账号、花费、成果都在个人手里', 'Accounts, spending and results stay personal'),
  t('人一走,工作就没了', 'Work leaves with the person'),
  t('各自付费,什么都用最贵的模型', 'Everyone pays; the priciest model for everything'),
  t('公司看不见、管不住', 'The company can\'t see or control it'),
])
const company = computed(() => [
  t('全公司一个系统,入职就能用', 'One system for everyone, ready on day one'),
  t('工作沉淀为公司资产', 'Work becomes company assets'),
  t('模型中立,按任务选最划算的模型', 'Model-neutral; each task gets the best-value model'),
  t('审计、分析、管控', 'Audit, analytics and control'),
])

const costs = computed(() => [
  { name: t('Claude Pro 团队版', 'Claude Team'), price: '$30', unit: t('/人/月', '/user/mo'), note: t('一个模型', 'one model') },
  { name: t('GitHub Copilot Business', 'Copilot Business'), price: '$19', unit: t('/人/月', '/user/mo'), note: t('只做编码', 'coding only') },
  { name: t('各家自费订阅叠加', 'Personal subscriptions, stacked'), price: '$50+', unit: t('/人/月', '/user/mo'), note: t('账号散落各处', 'accounts everywhere') },
])

const beliefs = computed(() => [
  {
    title: t('智能交给官方 Agent', 'Leave the intelligence to official agents'),
    desc: t('直接驱动 Claude Code、Codex 等官方 Agent,模型和 Agent 越强,OryxWork 越强。', 'OryxWork drives Claude Code, Codex and other official agents, so it gets better as they do.'),
  },
  {
    title: t('价值在组织层', 'The value is at the company level'),
    desc: t('成果归谁、谁能看、怎么交接、谁来做、花了多少,这些只有公司级的系统能承担。', 'Who owns the results, who sees them, handover, who does what, what it costs: only a company-wide system can carry these.'),
  },
  {
    title: t('对模型厂商中立', 'Neutral about model vendors'),
    desc: t('各家模型都能用,不同任务用不同模型,公司攒下的东西不属于任何一家模型。', 'Any vendor\'s models; each task gets the one that fits; what the company builds belongs to the company.'),
  },
])

const soon = () => t('即将推出', 'Soon')

const features = computed(() => [
  {
    icon: 'M4 6h16M4 12h16M4 18h10',
    eyebrow: t('工作即资产', 'Work becomes assets'),
    title: t('人会变,积累不会丢', 'People change. The work stays.'),
    bullets: [
      { text: t('Agent 的产出和员工发来的资料都存进「文件」', 'Everything agents make, and everything people send them, lands in Files') },
      { text: t('每个 Agent 有长期记忆,越用越懂这份工作', 'Each agent keeps long-term memory and gets better at the job') },
      { text: t('换人时,Agent 连同记忆和文件一起留下', 'When people change, the agent, its memory, and its files stay') },
    ],
    panel: 'flow',
  },
  {
    icon: 'M16 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2M9 11a4 4 0 1 0 0-8 4 4 0 0 0 0 8zM22 21v-2a4 4 0 0 0-3-3.9M16 3.1a4 4 0 0 1 0 7.8',
    eyebrow: t('协作与交接', 'Collaboration & handoff'),
    title: t('接着前人做,不用从头来', 'Pick up where others left off'),
    bullets: [
      { text: t('协作 Agent：多人在同一个 Agent 上协作', 'Share Agent: several people, one agent') },
      { text: t('离职后 Agent 和上下文交接', 'Agents and context handed over'), soon: true },
    ],
    shot: { src: '/shots/agents.jpg', label: 'agents', w: 1649, h: 987, alt: t('协作 Agent', 'A Share Agent') },
  },
  {
    icon: 'M12 2l9 5-9 5-9-5 9-5zM3 12l9 5 9-5M3 17l9 5 9-5',
    eyebrow: t('方法复用', 'Reusable methods'),
    title: t('好的做法,变成全公司的规范', 'Good practice becomes company practice'),
    bullets: [
      { text: t('Skills 分个人和公司两级', 'Skills at personal and company levels') },
      { text: t('Agent 是团队资产:设定、记忆、文件都属于公司', 'Agents are team assets: setup, memory, and files belong to the company') },
      { text: t('新人直接接手,不用从零开始', 'New hires take over instead of starting from zero') },
    ],
    panel: 'tiers',
  },
  {
    icon: 'M12 1v22M17 5H9.5a3.5 3.5 0 0 0 0 7h5a3.5 3.5 0 0 1 0 7H6',
    eyebrow: t('模型中立与成本', 'Model-neutral & cost'),
    title: t('入职就有 AI,越用越省', 'AI from day one, and cheaper as you go'),
    bullets: [
      { text: t('各家模型都能用,不绑定厂商,员工不用自费订阅', 'Any vendor\'s models, no lock-in, no personal subscriptions') },
      { text: t('每个任务自动选够用的最便宜的模型', 'Each task gets the cheapest model that can do it') },
      { text: t('按人、按任务、按模型看花费', 'Spend per person, task and model') },
    ],
    shot: { src: '/shots/analytics.jpg', label: 'analytics', w: 1643, h: 840, alt: t('用量与花费', 'Usage and spend') },
  },
  {
    icon: 'M12 3l8 3v5c0 5-3.5 8-8 10-4.5-2-8-5-8-10V6l8-3zM9 12l2 2 4-4',
    eyebrow: t('审计与管控', 'Audit & control'),
    title: t('AI 怎么用,公司看得清、管得住', 'See and control how AI is used'),
    bullets: [
      { text: t('关键决策等人确认', 'Key decisions wait for a person') },
      { text: t('全公司的使用分析、权限和运行日志', 'Company-wide analytics, permissions and run logs') },
      { text: t('对接企业审批', 'Enterprise approvals'), soon: true },
    ],
    shot: { src: '/shots/todo.jpg', label: 'to-do', w: 1655, h: 751, alt: t('等待确认的决策', 'Decisions awaiting confirmation') },
  },
])

const more = computed(() => [
  { icon: 'M12 3l8 3v5c0 5-3.5 8-8 10-4.5-2-8-5-8-10V6l8-3z', title: t('每人一个 SuperAgent', 'A SuperAgent each'), desc: t('接活、计划、派活、回报', 'Plans, assigns, reports back') },
  { icon: 'M4 5h16v10H4zM2 19h20M9 9l2 2 4-4', title: t('编码 Agent', 'Coding agents'), desc: t('Claude Code、Codex、DeepSeek、Kimi、Qwen、GLM', 'Claude Code, Codex, DeepSeek, Kimi, Qwen, GLM') },
  { icon: 'M12 7V3m0 4a5 5 0 1 0 0 10 5 5 0 0 0 0-10zM12 12h4', title: t('自动化', 'Automation'), desc: t('定时、一次性、API 触发', 'Scheduled, one-off, API') },
  { icon: 'M9 3v18M3 9h12M15 15h6M18 12v6', title: t('连接外部系统', 'Connectors'), desc: t('飞书、钉钉、Notion、Confluence、GitHub、MCP', 'Feishu, DingTalk, Notion, Confluence, GitHub, MCP') },
  { icon: 'M3 3h7v7H3zM14 3h7v7h-7zM14 14h7v7h-7zM3 14h7v7H3z', title: t('模型中立', 'Model-neutral'), desc: t('按任务选模型,不被厂商锁定', 'A model per task, no vendor lock-in') },
  { icon: 'M12 2a10 10 0 1 0 0 20 10 10 0 0 0 0-20zM12 7v5l3 3', title: t('运行日志', 'Run logs'), desc: t('每一步都有记录', 'Every step recorded') },
])
</script>

<template>
  <div class="sa-home">
    <!-- Hero -->
    <section class="sa-hero">
      <div class="sa-wrap sa-hero__grid">
        <div class="sa-hero__copy">
          <div class="sa-eyebrow sa-eyebrow--mono">ORYXWORK · {{ t('企业的 AI 协作工作系统', 'AI collaborative work system') }}</div>
          <h1>
            {{
              t(
                '员工都在用 AI。\n公司什么都没有留下。',
                'Everyone uses AI.\nThe company keeps none of it.'
              )
            }}
          </h1>
          <p class="lede">
            {{
              t(
                'OryxWork 是公司自己的一套 AI 系统:全员在同一处干活,产出和记忆留在公司,模型按任务挑最便宜的。',
                'OryxWork is the company’s own system: everyone works in one place, output and memory stay with the company, and each task runs on the cheapest model that can do it.'
              )
            }}
          </p>
          <div class="sa-actions">
            <a class="sa-btn sa-btn--primary" :href="demo" target="_blank" rel="noreferrer">{{
              t('在线体验', 'Try the live demo')
            }}</a>
            <a class="sa-btn sa-btn--ghost" :href="github" target="_blank" rel="noreferrer">
              <svg viewBox="0 0 24 24" width="17" height="17" fill="currentColor"><path d="M12 .3a12 12 0 0 0-3.8 23.4c.6.1.8-.3.8-.6v-2c-3.3.7-4-1.6-4-1.6-.6-1.4-1.3-1.8-1.3-1.8-1.1-.7 0-.7 0-.7 1.2 0 1.9 1.2 1.9 1.2 1 1.8 2.8 1.3 3.5 1 0-.8.4-1.3.7-1.6-2.7-.3-5.5-1.3-5.5-6 0-1.3.5-2.3 1.2-3.1-.1-.4-.5-1.6.1-3.2 0 0 1-.3 3.3 1.2a11.5 11.5 0 0 1 6 0c2.3-1.5 3.3-1.2 3.3-1.2.6 1.6.2 2.8.1 3.2.8.8 1.2 1.8 1.2 3.1 0 4.7-2.8 5.7-5.5 6 .4.4.8 1.1.8 2.2v3.3c0 .3.2.7.8.6A12 12 0 0 0 12 .3Z"/></svg>
              GitHub
            </a>
          </div>
          <div class="sa-hero__trust">
            <span class="sa-trust" v-for="(p, i) in pillars" :key="p"
              ><template v-if="i">·</template>{{ p }}</span
            >
          </div>
        </div>
      </div>
    </section>

    <!-- Three plain claims -->
    <section class="sa-section sa-claims">
      <div class="sa-wrap sa-claims__grid">
        <div class="sa-claim">
          <span class="sa-claim__n">01</span>
          <h3>{{ t('一处干活', 'One place') }}</h3>
          <p>{{ t('对话、任务、文件、Agent 在同一个系统里。入职就有,不用各人自费订阅。', 'Chats, tasks, files and agents in one system. Ready on day one, no personal subscriptions.') }}</p>
        </div>
        <div class="sa-claim">
          <span class="sa-claim__n">02</span>
          <h3>{{ t('东西留下', 'It stays') }}</h3>
          <p>{{ t('产出自动归档,Agent 记住上下文。人走了,工作还在公司。', 'Output is filed automatically and agents keep their memory. When people leave, the work stays.') }}</p>
        </div>
        <div class="sa-claim">
          <span class="sa-claim__n">03</span>
          <h3>{{ t('钱花得明白', 'The spend is clear') }}</h3>
          <p>{{ t('每个任务用够用的最便宜模型,每人有月度额度,花在哪里一眼看得见。', 'The cheapest model that can do each task, a monthly quota per person, and the spend in plain sight.') }}</p>
        </div>
      </div>
    </section>

    <!-- The bill -->
    <section class="sa-section sa-alt">
      <div class="sa-wrap">
        <div class="sa-head">
          <div class="sa-eyebrow">{{ t('对比', 'For scale') }}</div>
          <h2>{{ t('按人头订阅,不如按用量', 'Per seat, or per use') }}</h2>
          <p>{{ t('公开标价的量级。实际的价钱按公司的模型 Key 和用量结算。', 'Public list prices, for scale. The real cost follows the company’s own keys and usage.') }}</p>
        </div>
        <div class="sa-costs">
          <div class="sa-cost" v-for="c in costs" :key="c.name">
            <span class="sa-cost__name">{{ c.name }}</span>
            <span class="sa-cost__price">{{ c.price }}<i>{{ c.unit }}</i></span>
            <span class="sa-cost__note">{{ c.note }}</span>
          </div>
          <div class="sa-cost sa-cost--us">
            <span class="sa-cost__name">OryxWork</span>
            <span class="sa-cost__price">{{ t('按量', 'usage') }}<i>{{ t('/公司', '/company') }}</i></span>
            <span class="sa-cost__note">{{ t('开源自托管,模型 Key 用公司的', 'Open source, self-hosted, on your own keys') }}</span>
          </div>
        </div>
      </div>
    </section>

    <!-- What's behind it, in one line each -->
    <section class="sa-section">
      <div class="sa-wrap">
        <div class="sa-head">
          <div class="sa-eyebrow">{{ t('怎么做到的', 'How it works') }}</div>
          <h2>{{ t('不重造 Agent,只做好公司这一层', 'No new agent engine. We build the company layer.') }}</h2>
        </div>
        <div class="sa-grid sa-grid--two">
          <div class="sa-item" v-for="m in more.slice(0, 6)" :key="m.title">
            <span class="sa-ico"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path :d="m.icon"/></svg></span>
            <div>
              <h4>{{ m.title }}</h4>
              <p>{{ m.desc }}</p>
            </div>
          </div>
        </div>
        <div class="sa-shot sa-shot--wide">
          <div class="sa-shot__bar"><i></i><i></i><i></i><span>oryxwork · tasks</span></div>
          <img :src="withBase('/shots/tasks.jpg')" :alt="t('OryxWork 任务看板', 'OryxWork tasks board')" width="1652" height="893" loading="lazy" />
        </div>
        <p class="sa-more-link"><a :href="docsFeatures">{{ t('看全部能力 →', 'See everything it does →') }}</a></p>
      </div>
    </section>

    <!-- CTA -->
    <section class="sa-cta">
      <div class="sa-wrap">
        <div class="sa-cta__panel">
          <h2>{{ t('给公司一个真正用得起来的 AI', 'Give your company AI it will actually use') }}</h2>
          <p>{{ t('开源、自托管,部署一次,全员可用。', 'Open source and self-hosted. Deploy once for everyone.') }}</p>
          <div class="sa-actions">
            <a class="sa-btn sa-btn--white" :href="demo" target="_blank" rel="noreferrer">{{ t('在线体验', 'Try the live demo') }}</a>
            <a class="sa-btn sa-btn--clear" :href="docsStart">{{ t('部署指南', 'Deployment guide') }}</a>
          </div>
        </div>
      </div>
    </section>
  </div>
</template>
