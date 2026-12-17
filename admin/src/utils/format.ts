/** 时间/文本格式化：界面上一律说人话，不直接甩 ISO 字符串 */

/**
 * 把服务端的时间值转成 Date。
 *
 * ⚠️ 关键：服务端所有时间字段都是 Unix **秒**（Go 的 time.Now().Unix()），
 * 而 JS 的 new Date(数字) 按**毫秒**解释。
 * 不换算的话，new Date(1793600000) 得到的是 1970 年，
 * 界面上就会显示「57 年前」——设备最后心跳、源上次拉取、EPG 上次刷新全中招。
 *
 * 判定方式：现代毫秒时间戳都是 1e12 量级（2001 年后），
 * 而秒时间戳到 33658 年才会到 1e12。所以正数里 < 1e12 一律按秒处理。
 *
 * 边界约定（配 tests/format.test.ts）：
 *   - 0 / 空串 / null / undefined / NaN / Infinity / 负数 → null（未设置或非法）；
 *   - 正小数 / 纯数字串（含 "1700000000.5"）→ 按数值走同一套秒 / 毫秒判定；
 *   - 小整数（如 1）按历史约定视为 Unix 秒（= 1970-01-01T00:00:01Z），不当作 1 毫秒；
 *   - 非纯数字字符串按 ISO/日期串解析，非法日期返回 null。
 */
function fromEpoch(n: number): Date | null {
  if (!Number.isFinite(n) || n <= 0) return null
  const ms = n < 1e12 ? n * 1000 : n
  if (!Number.isFinite(ms)) return null
  const d = new Date(ms)
  return Number.isNaN(d.getTime()) ? null : d
}

export function toDate(v?: string | number | Date | null): Date | null {
  if (v === 0 || v === '0' || v === null || v === undefined || v === '') return null
  if (v instanceof Date) return Number.isNaN(v.getTime()) ? null : v

  if (typeof v === 'number') return fromEpoch(v)

  const s = v.trim()
  if (!s) return null
  // 纯数字 / 小数串（服务端可能把 int64 序列化成字符串，或带小数秒）
  if (/^[+-]?\d+(?:\.\d+)?$/.test(s)) {
    return fromEpoch(Number(s))
  }

  const d = new Date(s)
  return Number.isNaN(d.getTime()) ? null : d
}

const pad = (n: number): string => String(n).padStart(2, '0')

/**
 * 把服务端时间值压成毫秒数，用于**排序/比较**（不是展示）。
 *
 * ★ 存在的理由：不经过这里就会出现
 * `new Date(b.time).getTime() - new Date(a.time).getTime()` 这种写法——
 * 服务端给的是**秒**，`new Date(秒)` 得到的是 1970 年。同一批数据下排序
 * 恰好还对（单调），一旦混进 ISO 字符串（mock 就是 ISO）就彻底乱。
 * 凡是拿时间做比较的地方，统一走这里，别再自己 new Date。
 */
export function toMillis(v?: string | number | Date | null): number {
  const d = toDate(v)
  return d ? d.getTime() : 0
}

export function fmtDateTime(v?: string | number | Date | null): string {
  const d = toDate(v)
  if (!d) return '—'
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(
    d.getMinutes(),
  )}`
}

/** 日志用的本地时刻 HH:mm:ss（与界面展示时区一致） */
export function fmtClock(v?: string | number | Date | null): string {
  const d = toDate(v)
  if (!d) return '—'
  return `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`
}

/**
 * 带显式时区偏移的 ISO 8601（导出日志用）：形如 2026-12-17T17:02:35+08:00。
 * 界面展示用本机时区，导出也写同一时区并带偏移，避免 `toISOString()`（UTC）
 * 与界面差 8 小时造成「导出时间和屏幕对不上」。
 */
export function fmtIsoLocal(v?: string | number | Date | null): string {
  const d = toDate(v)
  if (!d) return ''
  const off = -d.getTimezoneOffset()
  const sign = off >= 0 ? '+' : '-'
  const abs = Math.abs(off)
  const zone = `${sign}${pad(Math.floor(abs / 60))}:${pad(abs % 60)}`
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(
    d.getMinutes(),
  )}:${pad(d.getSeconds())}.${String(d.getMilliseconds()).padStart(3, '0')}${zone}`
}

/** 「多久没更新了」这种口径，比 last_fetch_at 好懂 */
export function timeAgo(v?: string | number | Date | null): string {
  const d = toDate(v)
  if (!d) return '还没拉过'
  const diff = Date.now() - d.getTime()
  if (diff < 0) return '刚刚'
  const min = Math.floor(diff / 60_000)
  if (min < 1) return '刚刚'
  if (min < 60) return `${min} 分钟前`
  const hour = Math.floor(min / 60)
  if (hour < 24) return `${hour} 小时前`
  const day = Math.floor(hour / 24)
  if (day < 30) return `${day} 天前`
  const month = Math.floor(day / 30)
  if (month < 12) return `${month} 个月前`
  return `${Math.floor(month / 12)} 年前`
}

export function fmtDuration(seconds?: number | null): string {
  if (typeof seconds !== 'number' || seconds < 0 || !Number.isFinite(seconds)) return '—'
  const s = Math.floor(seconds)
  const day = Math.floor(s / 86_400)
  const hour = Math.floor((s % 86_400) / 3_600)
  const min = Math.floor((s % 3_600) / 60)
  if (day > 0) return `${day} 天 ${hour} 小时`
  if (hour > 0) return `${hour} 小时 ${min} 分`
  if (min > 0) return `${min} 分 ${s % 60} 秒`
  return `${s} 秒`
}

export function fmtCount(n?: number | null): string {
  if (typeof n !== 'number' || !Number.isFinite(n)) return '—'
  if (n >= 10_000) return `${(n / 10_000).toFixed(1)} 万`
  return String(n)
}

export function truncate(text: string, len = 48): string {
  if (text.length <= len) return text
  return `${text.slice(0, len)}…`
}
