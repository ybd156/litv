import { http } from '../http'

/** 一条运行日志（服务端 logring.Entry）。time 是 Unix 秒。 */
export interface LogEntry {
  time: number
  level: 'DEBUG' | 'INFO' | 'WARN' | 'ERROR' | string
  msg: string
  /** 已拍平成 "k=v k=v" */
  attrs: string
}

export interface LogsResult {
  items: LogEntry[]
  /** 环里被覆盖掉的旧条数：>0 时说明更早的已经滚掉了 */
  dropped: number
  /** 环里当前总条数（未过滤） */
  total: number
}

/**
 * 读最近的运行日志。
 *
 * 数据来自服务端内存环：重启即清空，不落库。
 * 跨重启的排障要看 docker logs；这里只解决"刚发生的事我现场看不到"。
 */
export function getLogs(params: {
  level?: string
  q?: string
  limit?: number
}, opts?: { signal?: AbortSignal }): Promise<LogsResult> {
  return http.get<LogsResult>('logs', params, { silent: true, signal: opts?.signal })
}
