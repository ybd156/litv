import { createApp } from 'vue'
import App from './App.vue'
import router from './router'
import { loadDeployMode } from './deploy'
import './styles/global.css'

/**
 * 兜底：懒加载的路由分块拿不到、或者渲染过程中抛未捕获异常时，
 * 界面上原来什么都不显示（白屏 / 点了没反应），用户只能反复点。
 * 这里把原因摊在页面顶部，并给一个「强制刷新」按钮——
 * 90% 的情况是浏览器还缓存着旧 index.html，旧的 assets/*.js 已经被新构建替换掉了。
 */
function showFatal(detail: string): void {
  if (document.getElementById('litv-fatal')) return
  const box = document.createElement('div')
  box.id = 'litv-fatal'
  box.setAttribute(
    'style',
    [
      'position:fixed', 'left:0', 'right:0', 'top:0', 'z-index:2147483647',
      'background:#7f1d1d', 'color:#fff', 'padding:10px 14px',
      'font:13px/1.5 system-ui,-apple-system,sans-serif', 'white-space:pre-wrap',
      'box-shadow:0 2px 8px rgba(0,0,0,.4)',
    ].join(';'),
  )
  const text = document.createElement('span')
  text.textContent = `界面加载出错：${detail}`
  const btn = document.createElement('button')
  btn.textContent = '强制刷新'
  btn.setAttribute(
    'style',
    'margin-left:12px;padding:2px 10px;border:0;border-radius: 2px;cursor:pointer;background:#fff;color:#7f1d1d;font-weight:600',
  )
  btn.onclick = () => {
    // 绕过缓存重新拉 index.html，旧分块不在时这是唯一出路
    location.reload()
  }
  box.append(text, btn)
  document.body.prepend(box)
}

// 路由分块的动态 import 失败不会进 errorCaptured，只会 reject
router.onError((err) => {
  showFatal(err instanceof Error ? err.message : String(err))
})

window.addEventListener('unhandledrejection', (e) => {
  const r = e.reason
  const msg = r instanceof Error ? r.message : String(r)
  // 只有分块加载失败才值得弹：普通业务异常已经在各自页面提示过了
  if (/dynamically imported module|Importing a module script failed|Failed to fetch/i.test(msg)) {
    showFatal(msg)
  }
})

// 先问服务端「你是谁」（网关 / 直连 / 边缘），再挂载。
// 必须在 mount 之前：登录页和「未授权」页的文案按形态分支，
// 挂载后才知道形态会先闪一版错的话术。
void loadDeployMode().finally(() => {
  const app = createApp(App)
  app.config.errorHandler = (err) => {
    const msg = err instanceof Error ? err.message : String(err)
    console.error('[litv] 渲染异常', err)
    showFatal(msg)
  }
  app.use(router).mount('#app')
})
