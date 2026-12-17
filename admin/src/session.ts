import { computed, reactive } from 'vue'
import { isApiError, toErrorMessage } from '@/api/errors'
import { fetchMe } from '@/api/modules/system'
import { ADMIN_TOKEN_KEY, adminToken, setAdminToken } from '@/api/http'
import type { Me } from '@/api/types'

export type SessionState = 'loading' | 'ready' | 'unauthenticated' | 'error'

/** 应急登录记住的用户名（仅网关模式下「记住账号」勾选时写入） */
const USER_KEY = 'litv_admin_user'

export const session = reactive({
  state: 'loading' as SessionState,
  me: null as Me | null,
  error: '',
})

/**
 * 当前账号能不能做写操作。
 *
 * ★ 服务端语义（`api.go` requireAdmin）：非管理员**可以 GET 全部管理接口**，
 * 只有非 GET 才 403/2002。也就是说只读账号能把每个页面都看一遍，
 * 但所有「保存/删除/停用」按钮点下去才报错——这对用户是纯浪费。
 * 这里只做**提示与禁用按钮**，不动路由也不做权限拦截：
 * 权限判定的唯一权威是服务端，前端拦下来只是省一次 403。
 */
export const canWrite = computed(() => session.me?.is_admin === true)

let sessionGeneration = 0

/**
 * 启动时问一次 GET api/v1/system/me 判断身份：
 *   - 网关 / 网关注入头 → 直接进入管理台；
 *   - 密码 / 边缘部署 → 未认证时由 AppShell 展示登录页或「从飞牛桌面打开」说明页。
 */
export async function loadSession(): Promise<void> {
  const gen = ++sessionGeneration
  session.state = 'loading'
  session.error = ''
  try {
    const me = await fetchMe()
    if (gen !== sessionGeneration) return
    session.me = me
    session.state = 'ready'
  } catch (e) {
    if (gen !== sessionGeneration) return
    if (isApiError(e) && e.isUnauthorized) {
      session.state = 'unauthenticated'
      session.me = null
      return
    }
    session.me = null
    session.error = toErrorMessage(e)
    session.state = 'error'
  }
}

/**
 * 请求过程中被判定为未认证（token 过期 / 网关门没注入头）。
 * 同时清掉本地残留的 token（以及已登录时缓存的用户名），避免旧 token 反复触发 401。
 * 登录页输错口令也会收到 2001：此时本地本来就没有 token，不动「记住的账号」。
 */
export function markUnauthenticated(): void {
  sessionGeneration += 1
  const hadToken = Boolean(adminToken())
  session.state = 'unauthenticated'
  session.me = null
  session.error = ''
  setAdminToken('')
  if (hadToken) {
    try {
      localStorage.removeItem(USER_KEY)
    } catch {
      /* localStorage 不可用则无残留可清 */
    }
  }
}

/**
 * 跨标签页同步登录态：另一个标签退出 / 登录后，本标签跟着更新。
 * 返回解绑函数（AppShell 卸载时调用）。
 */
export function installSessionSync(): () => void {
  const onStorage = (e: StorageEvent): void => {
    if (e.storageArea !== localStorage) return
    // key === null 表示另一个标签调用了 localStorage.clear()
    if (e.key !== null && e.key !== ADMIN_TOKEN_KEY) return
    if (!adminToken()) {
      sessionGeneration += 1
      session.state = 'unauthenticated'
      session.me = null
      session.error = ''
      return
    }
    if (session.state === 'unauthenticated' || session.state === 'ready') {
      void loadSession()
    }
  }
  window.addEventListener('storage', onStorage)
  return () => window.removeEventListener('storage', onStorage)
}
