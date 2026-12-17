import { onScopeDispose, ref, type Ref } from 'vue'
import { toErrorMessage } from '@/api/errors'
import { toast } from '@/utils/feedback'

export interface AsyncData<T> {
  data: Ref<T | null>
  loading: Ref<boolean>
  /** 首次加载失败的错误文案（有数据时的刷新失败只弹 toast，不覆盖界面） */
  error: Ref<string>
  /** 最近一次后台刷新失败的原因（旧数据仍保留，供 StateBlock 显示非阻塞提示） */
  refreshError: Ref<string>
  loaded: Ref<boolean>
  run: (silent?: boolean) => Promise<void>
}

function isAbortError(e: unknown): boolean {
  return (
    (e instanceof DOMException && e.name === 'AbortError') ||
    (e instanceof Error && e.name === 'AbortError')
  )
}

/**
 * 三态（加载中 / 出错 / 有数据）的通用加载器。
 *
 * - silent=true 用于刷新：失败时保留旧数据，只记 refreshError + toast 一次，绝不把界面清空；
 * - 请求代次 + AbortController：并发 run 时旧请求被中止、旧响应即使晚到也不会覆盖新结果。
 */
export function useAsyncData<T>(loader: (signal?: AbortSignal) => Promise<T>): AsyncData<T> {
  const data = ref(null) as Ref<T | null>
  const loading = ref(false)
  const error = ref('')
  const refreshError = ref('')
  const loaded = ref(false)
  let generation = 0
  let controller: AbortController | null = null
  let lastRefreshToast = ''

  // 页面卸载 / 作用域销毁：中止在途请求并作废代次，避免回调落在已销毁组件上
  onScopeDispose(() => {
    generation += 1
    controller?.abort()
    controller = null
  })

  async function run(silent = false): Promise<void> {
    const gen = ++generation
    controller?.abort()
    controller = typeof AbortController !== 'undefined' ? new AbortController() : null
    loading.value = true
    if (!silent) {
      error.value = ''
      refreshError.value = ''
    }
    try {
      const next = await loader(controller?.signal)
      if (gen !== generation) return
      data.value = next
      loaded.value = true
      error.value = ''
      refreshError.value = ''
      lastRefreshToast = ''
    } catch (e) {
      // 过期请求 / 被新请求中止：不碰任何界面状态
      if (gen !== generation || isAbortError(e)) return
      const msg = toErrorMessage(e)
      if (silent && data.value !== null) {
        refreshError.value = msg
        // 轮询会周期性重试：同一个原因只提示一次，成功后清零，避免每 2 秒刷屏。
        if (lastRefreshToast !== msg) {
          lastRefreshToast = msg
          toast.warning(`刷新失败：${msg}（已保留上次数据）`)
        }
      } else {
        lastRefreshToast = ''
        error.value = msg
      }
    } finally {
      if (gen === generation) loading.value = false
    }
  }

  return { data, loading, error, refreshError, loaded, run }
}
