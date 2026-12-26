import { defineConfig } from 'vitepress'

const base = '/tietie/'

export default defineConfig({
  lang: 'zh-CN',
  title: 'NekoShare',
  description: '贴一下，传过去。NekoShare 的 Android 传输模式指南与协议参考。',
  base,
  cleanUrls: true,
  head: [
    ['link', { rel: 'icon', href: `${base}favicon.png` }],
    ['link', { rel: 'apple-touch-icon', href: `${base}logo.png` }],
    ['meta', { name: 'theme-color', content: '#2563eb' }],
  ],
  themeConfig: {
    logo: '/logo.png',
    siteTitle: 'NekoShare',
    nav: [
      { text: '指南', link: '/guide/introduction', activeMatch: '/guide/' },
      { text: '协议参考', link: '/reference/protocol', activeMatch: '/reference/' },
      {
        text: '更新日志',
        link: 'https://github.com/Youzix-Star/tietie/blob/main/CHANGELOG.md',
      },
      {
        text: '下载',
        link: 'https://github.com/Youzix-Star/tietie/releases/latest',
      },
    ],
    sidebar: {
      '/guide/': [
        {
          text: '入门',
          items: [
            { text: 'NekoShare 是什么', link: '/guide/introduction' },
            { text: '安装与快速上手', link: '/guide/getting-started' },
          ],
        },
        {
          text: '传输模式',
          items: [
            { text: 'NFC 贴贴', link: '/guide/nfc' },
            { text: '一碰搭热点（NFC + 热点）', link: '/guide/hotspot' },
            { text: '声波传输（音频）', link: '/guide/audio' },
            { text: '网页互传（HTTP Server）', link: '/guide/web' },
            { text: '动态二维码', link: '/guide/qr' },
            { text: 'LocalSend', link: '/guide/lan' },
            { text: 'Wi-Fi Direct', link: '/guide/p2p' },
            { text: '互传联盟（实验性）', link: '/guide/mta' },
            { text: '光通信（实验性）', link: '/guide/light' },
          ],
        },
        {
          text: '更多',
          items: [
            { text: '常见问题', link: '/guide/faq' },
            { text: '构建与发布', link: '/guide/build' },
          ],
        },
      ],
      '/reference/': [
        {
          text: '协议参考',
          items: [
            { text: 'TieTie Link v1（NFC 数据链路）', link: '/reference/protocol' },
            { text: 'TieTie Audio v1（声波链路）', link: '/reference/audio-protocol' },
          ],
        },
      ],
    },
    socialLinks: [
      { icon: 'github', link: 'https://github.com/Youzix-Star/tietie' },
    ],
    search: {
      provider: 'local',
      options: {
        translations: {
          button: {
            buttonText: '搜索文档',
            buttonAriaLabel: '搜索文档',
          },
          modal: {
            noResultsText: '没有找到相关内容',
            resetButtonTitle: '清除查询条件',
            footer: {
              selectText: '选择',
              navigateText: '切换',
              closeText: '关闭',
            },
          },
        },
      },
    },
    outline: {
      level: [2, 3],
      label: '本页目录',
    },
    docFooter: {
      prev: '上一页',
      next: '下一页',
    },
    editLink: {
      pattern: 'https://github.com/Youzix-Star/tietie/edit/main/docs/:path',
      text: '在 GitHub 编辑此页',
    },
    returnToTopLabel: '回到顶部',
    sidebarMenuLabel: '菜单',
    darkModeSwitchLabel: '外观',
    lightModeSwitchTitle: '切换到浅色模式',
    darkModeSwitchTitle: '切换到深色模式',
    footer: {
      message: '基于 GPL-3.0 许可发布',
      copyright: 'Copyright © 2026 Youzix_Star',
    },
  },
})
