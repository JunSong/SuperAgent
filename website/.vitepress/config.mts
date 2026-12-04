import { defineConfig } from 'vitepress'

const base = '/SuperAgent/'
const siteUrl = 'https://oryx-labs.github.io/SuperAgent/'
const github = 'https://github.com/oryx-labs/SuperAgent'
const demo = 'http://superagent.robustmq.com'

export default defineConfig({
  title: 'OryxWork',
  titleTemplate: ':title — OryxWork',
  description:
    'Open-source alternative to commercial AI work platforms. Cheaper and freer: self-hosted, on your own model keys.',
  base,
  cleanUrls: true,
  appearance: false, // light only

  head: [
    ['link', { rel: 'icon', type: 'image/svg+xml', href: `${base}favicon.svg` }],
    ['link', { rel: 'preconnect', href: 'https://fonts.googleapis.com' }],
    ['link', { rel: 'preconnect', href: 'https://fonts.gstatic.com', crossorigin: '' }],
    [
      'link',
      {
        rel: 'stylesheet',
        href: 'https://fonts.googleapis.com/css2?family=Space+Grotesk:wght@500;600;700&display=swap',
      },
    ],
    ['meta', { name: 'author', content: 'OryxWork' }],
    [
      'meta',
      {
        name: 'keywords',
        content:
          'OryxWork, enterprise AI, self-hosted AI, AI work platform, AI governance, model routing, agents, organizational knowledge, MCP',
      },
    ],
    ['meta', { name: 'robots', content: 'index, follow' }],
    ['meta', { property: 'og:type', content: 'website' }],
    ['meta', { property: 'og:site_name', content: 'OryxWork' }],
    ['meta', { name: 'twitter:card', content: 'summary_large_image' }],
  ],

  locales: {
    root: {
      label: 'English',
      lang: 'en-US',
      themeConfig: {
        nav: [
          { text: 'Home', link: '/' },
          { text: 'Docs', link: '/docs/what' },
          { text: 'Live demo', link: demo },
          { text: 'GitHub', link: github },
        ],
        sidebar: {
          '/docs/': [
            {
              text: 'Introduction',
              items: [
                { text: 'What is OryxWork', link: '/docs/what' },
                { text: 'Why OryxWork', link: '/docs/why' },
              ],
            },
            {
              text: 'Getting Started',
              items: [{ text: 'Quick Start', link: '/docs/getting-started' }],
            },
            {
              text: 'Features',
              items: [
                { text: 'Capability map', link: '/docs/features' },
                { text: 'Agents & collaboration', link: '/docs/agents' },
                { text: 'SuperAgent', link: '/docs/superagent' },
                { text: 'Tasks & automation', link: '/docs/tasks' },
                { text: 'Files & skills', link: '/docs/files' },
                { text: 'Connectors & messages', link: '/docs/connectors' },
                { text: 'Models & cost', link: '/docs/models' },
                { text: 'Administration & security', link: '/docs/admin' },
              ],
            },
            {
              text: 'Architecture',
              items: [{ text: 'How it is built', link: '/docs/architecture' }],
            },
            {
              text: 'More',
              items: [{ text: 'Roadmap', link: '/docs/roadmap' }],
            },
          ],
        },
        editLink: {
          pattern: `${github}/edit/main/website/:path`,
          text: 'Edit this page on GitHub',
        },
        docFooter: { prev: 'Previous', next: 'Next' },
      },
    },
    zh: {
      label: '中文',
      lang: 'zh-CN',
      link: '/zh/',
      themeConfig: {
        nav: [
          { text: '首页', link: '/zh/' },
          { text: '文档', link: '/zh/docs/what' },
          { text: '在线体验', link: demo },
          { text: 'GitHub', link: github },
        ],
        sidebar: {
          '/zh/docs/': [
            {
              text: '介绍',
              items: [
                { text: 'OryxWork 是什么', link: '/zh/docs/what' },
                { text: '为什么选 OryxWork', link: '/zh/docs/why' },
              ],
            },
            {
              text: '快速入门',
              items: [{ text: '快速开始', link: '/zh/docs/getting-started' }],
            },
            {
              text: '功能说明',
              items: [
                { text: '能力地图', link: '/zh/docs/features' },
                { text: 'Agent 与协作', link: '/zh/docs/agents' },
                { text: 'SuperAgent', link: '/zh/docs/superagent' },
                { text: '任务与自动化', link: '/zh/docs/tasks' },
                { text: '文件与 Skills', link: '/zh/docs/files' },
                { text: '连接与消息', link: '/zh/docs/connectors' },
                { text: '模型与成本', link: '/zh/docs/models' },
                { text: '管理与安全', link: '/zh/docs/admin' },
              ],
            },
            {
              text: '技术架构',
              items: [{ text: '架构总览', link: '/zh/docs/architecture' }],
            },
            {
              text: '更多',
              items: [{ text: '路线图', link: '/zh/docs/roadmap' }],
            },
          ],
        },
        editLink: {
          pattern: `${github}/edit/main/website/:path`,
          text: '在 GitHub 上编辑此页',
        },
        docFooter: { prev: '上一页', next: '下一页' },
        outline: { label: '本页目录' },
        lastUpdated: { text: '最后更新' },
      },
    },
  },

  themeConfig: {
    siteTitle: 'OryxWork',
    logo: '/logo.svg', // the oryx mark; the title text beside it is the wordmark
    socialLinks: [{ icon: 'github', link: github }],
  },

  sitemap: { hostname: siteUrl },

  transformHead({ page, title, description }) {
    const pagePath = page.replace(/index\.md$/, '').replace(/\.md$/, '')
    const canonicalUrl = new URL(pagePath || './', siteUrl).href
    return [
      ['meta', { property: 'og:title', content: title }],
      ['meta', { property: 'og:description', content: description }],
      ['meta', { property: 'og:url', content: canonicalUrl }],
      ['meta', { name: 'twitter:title', content: title }],
      ['meta', { name: 'twitter:description', content: description }],
      ['link', { rel: 'canonical', href: canonicalUrl }],
    ]
  },
})
