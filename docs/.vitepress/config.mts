import { defineConfig } from 'vitepress'

// GitHub Pages 项目站部署在 /LMili/ 子路径下，CI 通过 BASE_PATH 注入
// （actions/configure-pages 的 base_path 输出）；本地与自定义域名默认 '/'
const base = process.env.BASE_PATH || '/'

export default defineConfig({
  lang: 'zh-CN',
  title: 'LMili',
  description:
    'LMili（米粒）——基于 Folia 区域线程模型的 Minecraft 26.2 服务端核心：统一调度权威、可核验的插件身份、可观测可干预的运行时。',
  base,
  cleanUrls: true,
  lastUpdated: true,

  // 内部计划/定位存档与英文贡献指南不进站（仓库文件保留不动）；
  // docs/README.md 是仓库内文档索引，由本站首页与 guide/ 取代。
  srcExclude: [
    'README.md',
    'REFACTOR_PLAN_*.md',
    'PROJECT_SUMMARY_AND_POSITIONING.md',
    'CONTRIBUTING_EN.md',
    '**/*.docx'
  ],

  head: [['link', { rel: 'icon', href: 'https://raw.githubusercontent.com/MiliMCL/LMili/ver/26.2/public/image/Mili/mili-logo.png' }]],

  themeConfig: {
    logo: 'https://raw.githubusercontent.com/MiliMCL/LMili/ver/26.2/public/image/Mili/mili-logo.png',
    siteTitle: 'LMili',

    nav: [
      { text: '入门', link: '/guide/introduction' },
      { text: '插件开发', link: '/LMili核心插件开发指南' },
      { text: '架构', link: '/CENTRAL_COORDINATOR' },
      { text: 'Nexus', link: '/nexus/README' },
      { text: 'GitHub', link: 'https://github.com/MiliMCL/LMili' }
    ],

    sidebar: [
      {
        text: '入门',
        items: [
          { text: '简介', link: '/guide/introduction' },
          { text: '快速开始', link: '/guide/getting-started' },
          { text: '核心概念', link: '/guide/core-concepts' },
          { text: '项目介绍', link: '/LMili项目介绍' },
          { text: '架构速查（WIKI）', link: '/WIKI' }
        ]
      },
      {
        text: '插件开发',
        items: [
          { text: '核心插件开发指南', link: '/LMili核心插件开发指南' },
          { text: '插件身份系统', link: '/Plugin-Identity-System-zh' },
          { text: '统一调度 API', link: '/UNIFIED_SCHEDULER_API' },
          { text: 'API 设计规范', link: '/API_GUIDELINES' }
        ]
      },
      {
        text: '架构',
        items: [
          { text: '中央协调器', link: '/CENTRAL_COORDINATOR' },
          { text: '保真契约矩阵', link: '/FIDELITY_MATRIX' },
          { text: '配置格式', link: '/CONFIG_FORMAT' }
        ]
      },
      {
        text: 'Nexus 通道',
        items: [
          { text: '概览', link: '/nexus/README' },
          { text: '架构', link: '/nexus/ARCHITECTURE' },
          { text: '协议', link: '/nexus/PROTOCOL' },
          { text: '插件 API', link: '/nexus/PLUGIN_API' },
          { text: '区块智能', link: '/nexus/CHUNK_INTELLIGENCE' },
          { text: '计算服务', link: '/nexus/COMPUTE' },
          { text: '媒体服务', link: '/nexus/MEDIA' },
          { text: '安全模型', link: '/nexus/SECURITY' },
          { text: '构建与测试', link: '/nexus/BUILD_AND_TEST' }
        ]
      },
      {
        text: '运维与贡献',
        items: [
          { text: '基准测试方法论', link: '/BENCHMARK_METHODOLOGY' },
          { text: '补丁维护指南', link: '/PATCH_MAINTENANCE_GUIDE' },
          { text: '贡献指南', link: '/CONTRIBUTING' }
        ]
      }
    ],

    outline: { level: [2, 3], label: '本页目录' },

    search: {
      provider: 'local',
      options: {
        translations: {
          button: { buttonText: '搜索文档', buttonAriaLabel: '搜索文档' },
          modal: {
            displayDetails: '显示详情',
            resetButtonTitle: '清除查询',
            backButtonTitle: '关闭搜索',
            noResultsText: '没有找到相关结果',
            footer: {
              selectText: '选择',
              navigateText: '切换',
              closeText: '关闭'
            }
          }
        }
      }
    },

    editLink: {
      pattern: 'https://github.com/MiliMCL/LMili/edit/ver/26.2/docs/:path',
      text: '在 GitHub 上编辑此页'
    },

    lastUpdated: { text: '最后更新于' },
    docFooter: { prev: '上一篇', next: '下一篇' },
    darkModeSwitchLabel: '外观',
    lightModeSwitchTitle: '切换到浅色模式',
    darkModeSwitchTitle: '切换到深色模式',
    sidebarMenuLabel: '菜单',
    returnToTopLabel: '回到顶部',
    langMenuLabel: '切换语言',

    socialLinks: [
      { icon: 'github', link: 'https://github.com/MiliMCL/LMili' }
    ],

    footer: {
      message:
        '核心代码 GPL-3.0（继承 Folia/Paper）· lmili-api 发布到 Maven Central 时声明 LGPL-3.0',
      copyright: 'LMili · MiliMCL'
    }
  }
})
