import { http } from '../http'

/**
 * 批量缓存台标的进度快照（服务端 handlers_logo_batch.go 的 logoCacheState）。
 */
export interface LogoCacheStatus {
  running: boolean
  /** 需要抓的频道数（logo 还是 http(s):// 的） */
  total: number
  done: number
  cached: number
  failed: number
  /** 不需要抓的：已本地化、空台标、缺失频道 */
  skipped: number
  started: number
  finished: number
  last_err: string
}

/** 台标管理页的一行（服务端 store.LogoItem）。 */
export interface LogoItem {
  channel_id: number
  name: string
  group: string
  /** 原始值：可能是外链、/logo/{id}、或空 */
  logo: string
  /** none / remote / local，前端据此上色 */
  kind: 'none' | 'remote' | 'local'
  enabled: boolean
}

export interface LogoListResult {
  items: LogoItem[]
  total: number
  limit: number
  offset: number
  filter: string
}

/** 台标清单：filter = all/remote/local/none，q 匹配频道名与分组名。 */
export function listLogos(params: {
  filter?: string
  q?: string
  limit?: number
  offset?: number
}): Promise<LogoListResult> {
  return http.get<LogoListResult>('logos', params, { silent: true })
}

/**
 * 启动一次批量缓存。
 *
 * 服务端是异步 + 单飞：立刻 202 `{status:"running"}`；
 * 正在跑时再调会得到 429，前端据此把按钮置灰即可。
 *
 * ids 省略 = 全量；传数组 = 只缓存这些台（台标页上勾选后点「缓存选中」）。
 */
export function startLogoCache(ids?: number[]): Promise<{ status: string }> {
  const body = ids && ids.length > 0 ? { ids } : undefined
  return http.post<{ status: string }>('logos/cache', body, { silent: true })
}

/** 读进度：`running=false` 就是这一轮结束了。 */
export function logoCacheStatus(): Promise<LogoCacheStatus> {
  return http.get<LogoCacheStatus>('logos/cache', undefined, { silent: true })
}
