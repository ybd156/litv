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
  source_id: number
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

/** 读进度：`running=false` 就是这一轮结束了。可传 signal 在停轮询/切页时中止请求。 */
export function logoCacheStatus(signal?: AbortSignal): Promise<LogoCacheStatus> {
  return http.get<LogoCacheStatus>('logos/cache', undefined, { silent: true, signal })
}

/**
 * 按频道名从其它源补齐空台标（服务端 store.BackfillLogos）。
 *
 * 典型场景：TXT 源只有「名称,地址」两列，格式里没有台标字段，
 * 导入后整批是空的；而同一个台在 m3u 源里带 tvg-logo。
 *
 * 只填空值，绝不覆盖已有台标。sourceId 省略 = 全库。
 */
export interface LogoBackfillStats {
  /** 参与检查的空台标频道数 */
  scanned: number
  /** 本次从「其它源同名台」继承过来的条数 */
  filled: number
  /** 空台标、且任何源都没有同名台标的条数 */
  unmatched: number
  /** 本次从公共台标库补上的条数（未请求 library 时恒为 0） */
  library_filled: number
}

/**
 * 触发一次按名补全。
 *
 * library=true 时，跨源继承之后还会按频道名去公共台标库探测一轮——
 * 那一步要发几百个 HEAD 请求，所以默认关闭，由调用方显式打开。
 */
export function backfillLogos(opts?: {
  sourceId?: number
  library?: boolean
}): Promise<LogoBackfillStats> {
  const body: Record<string, unknown> = {}
  if (opts?.sourceId && opts.sourceId > 0) body.source_id = opts.sourceId
  if (opts?.library) body.library = true
  return http.post<LogoBackfillStats>(
    'logos/backfill',
    Object.keys(body).length > 0 ? body : undefined,
    { silent: true },
  )
}

/**
 * 一个台标源：把频道名套进 url_template 就能取到台标图。
 *
 * 和「源」一样是可增删改的实体，只是产物是台标而不是频道清单。
 */
export interface LogoSource {
  id: number
  name: string
  /** 模板，%s 处填 percent-encode 后的频道名 */
  url_template: string
  enabled: boolean
  /** 越大越先试，命中即停 */
  priority: number
  last_used_at: number
  hit_count: number
  created_at: number
}

export interface LogoSourceInput {
  name: string
  url_template: string
  enabled: boolean
  priority: number
}

export function listLogoSources(): Promise<{ items: LogoSource[]; total: number }> {
  return http.get<{ items: LogoSource[]; total: number }>('logo-sources', undefined, { silent: true })
}

export function createLogoSource(body: LogoSourceInput): Promise<{ id: number }> {
  return http.post<{ id: number }>('logo-sources', body)
}

export function updateLogoSource(id: number, body: LogoSourceInput): Promise<{ id: number }> {
  return http.put<{ id: number }>(`logo-sources/${id}`, body)
}

export function deleteLogoSource(id: number): Promise<{ id: number }> {
  return http.del<{ id: number }>(`logo-sources/${id}`)
}
