import { fileURLToPath, URL } from 'node:url'
import { defineConfig, type Plugin } from 'vite'
import vue from '@vitejs/plugin-vue'

/**
 * 部署约束（见 docs/design/00-总体方案.md §3.3）：
 * 飞牛统一网关模式下，管理台挂在 /app/litv/ 子路径下，且 base 结尾必须带斜杠，
 * 否则白屏 / 404。路由用 hash 模式，静态资源全部走 {base}assets/*。
 *
 * 容器/根路径部署（1Panel：server.prefix 留空）用 VITE_BASE=/ 构建，
 * 否则 index.html 会去请求 /app/litv/assets/*，根路径下这些请求落进 SPA 兜底、
 * 返回 text/html，脚本不执行 → 页面全黑（2026-11-28 实测）。
 */
const ADMIN_BASE = (process.env.VITE_BASE ?? '/app/litv/').replace(/\/*$/, '/')

/**
 * 生产构建注入 CSP（仅 build 生效，避免开发服务器 HMR 的内联/WS 脚本被拦截）。
 * 允许远程台标图片与 HLS 流（http/https/blob），但脚本只能来自同源、禁止 object/base 注入。
 */
const CSP =
  "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; " +
  "img-src 'self' data: blob: http: https:; font-src 'self' data:; " +
  "connect-src 'self' http: https: ws: wss:; media-src 'self' blob: http: https:; " +
  "object-src 'none'; base-uri 'self'; form-action 'self'"

function cspPlugin(): Plugin {
  return {
    name: 'litv-csp',
    apply: 'build',
    transformIndexHtml: {
      order: 'pre',
      handler: (html) =>
        html.replace(
          '<meta charset="UTF-8" />',
          `<meta charset="UTF-8" />\n    <meta http-equiv="Content-Security-Policy" content="${CSP}" />`,
        ),
    },
  }
}

export default defineConfig(({ mode }) => ({
  base: ADMIN_BASE,
  plugins: [vue(), cspPlugin()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  server: {
    port: 5273,
    // 仅监听本机回环：管理台开发代理能访问本地服务端，不需要暴露到局域网
    host: '127.0.0.1',
    // 本地开发时把网关前缀也代理掉，这样前端代码里的相对路径 api/v1 在 dev 下同样成立
    proxy: {
      '/app/litv/api/v1': {
        target: 'http://127.0.0.1:28027',
        changeOrigin: true,
        rewrite: (p: string) => p.replace('/app/litv', ''),
      },
      '/api/v1': {
        target: 'http://127.0.0.1:28027',
        changeOrigin: true,
      },
    },
  },
  build: {
    outDir: 'dist',
    assetsDir: 'assets',
    target: 'es2020',
    cssCodeSplit: false,
    sourcemap: false,
    // naive-ui 单块本来就大，gzip 后仍在预算内（见 README 体积表）
    chunkSizeWarningLimit: 1200,
    rollupOptions: {
      output: {
        manualChunks: {
          vendor: ['vue', 'vue-router'],
          ui: ['naive-ui'],
        },
      },
    },
  },
  define: {
    __MOCK_MODE__: JSON.stringify(mode === 'mock'),
  },
}))
