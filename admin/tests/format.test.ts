import assert from 'node:assert/strict'
import test from 'node:test'
import {
  fmtClock,
  fmtCount,
  fmtDateTime,
  fmtDuration,
  fmtIsoLocal,
  timeAgo,
  toDate,
  toMillis,
  truncate,
} from '../src/utils/format.ts'

test('toDate：空值与非法值返回 null', () => {
  for (const v of [undefined, null, '', '   ', 0, '0', NaN, Infinity, -Infinity, -1, -1700000000]) {
    assert.equal(toDate(v), null, `应判为非法：${String(v)}`)
  }
  assert.equal(toDate(-1700000000 as number), null)
  assert.equal(toDate('-1700000000'), null)
  assert.equal(toDate('not-a-date'), null)
  assert.equal(toDate(new Date('invalid')), null)
})

test('toDate：小整数按 Unix 秒处理', () => {
  const d = toDate(1)
  assert.ok(d)
  assert.equal(d.getTime(), 1000)
  assert.equal(toDate('1')?.getTime(), 1000)
})

test('toDate：秒 / 毫秒 / 数值字符串 / 小数串', () => {
  const sec = 1700000000
  const ms = sec * 1000
  assert.equal(toDate(sec)?.getTime(), ms)
  assert.equal(toDate(ms)?.getTime(), ms)
  assert.equal(toDate(String(sec))?.getTime(), ms)
  assert.equal(toDate(`${sec}.5`)?.getTime(), ms + 500)
  assert.equal(toDate(sec + 0.5)?.getTime(), ms + 500)
  assert.equal(toDate(` ${sec} `)?.getTime(), ms)
  assert.equal(toDate(`+${sec}`)?.getTime(), ms)
})

test('toDate：Date 与 ISO 字符串', () => {
  const iso = '2026-12-17T09:02:35.123Z'
  assert.equal(toDate(iso)?.getTime(), Date.parse(iso))
  const date = new Date(iso)
  assert.equal(toDate(date)?.getTime(), date.getTime())
  // 超出 Date 范围的大数应为 null
  assert.equal(toDate('999999999999999999999'), null)
})

test('toMillis：非法值为 0', () => {
  assert.equal(toMillis(1700000000), 1700000000000)
  assert.equal(toMillis(''), 0)
  assert.equal(toMillis(null), 0)
})

test('fmtIsoLocal：带本地时区偏移且可还原为同一时刻', () => {
  const ms = Date.UTC(2026, 11, 17, 9, 2, 35, 123)
  const s = fmtIsoLocal(ms)
  assert.match(s, /^2026-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}[+-]\d{2}:\d{2}$/)
  assert.equal(new Date(s).getTime(), ms)
  assert.equal(fmtIsoLocal(''), '')
  assert.equal(fmtIsoLocal(NaN), '')
})

test('fmtDateTime / fmtClock：本地时区一致，非法显示占位符', () => {
  const sec = 1700000000
  const d = new Date(sec * 1000)
  const p = (n: number) => String(n).padStart(2, '0')
  assert.equal(fmtDateTime(sec), `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`)
  assert.equal(fmtClock(sec), `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`)
  assert.equal(fmtDateTime(''), '—')
  assert.equal(fmtClock(null), '—')
})

test('timeAgo：未来时间与无效时间', () => {
  assert.equal(timeAgo(null), '还没拉过')
  assert.equal(timeAgo(Date.now() + 60_000), '刚刚')
  assert.equal(timeAgo(Date.now() / 1000), '刚刚')
})

test('fmtDuration / fmtCount / truncate 基础行为', () => {
  assert.equal(fmtDuration(0), '0 秒')
  assert.equal(fmtDuration(75), '1 分 15 秒')
  assert.equal(fmtDuration(3661), '1 小时 1 分')
  assert.equal(fmtDuration(-5), '—')
  assert.equal(fmtDuration(Number.NaN), '—')
  assert.equal(fmtCount(9999), '9999')
  assert.equal(fmtCount(12345), '1.2 万')
  assert.equal(fmtCount(null), '—')
  assert.equal(truncate('abcdef', 3), 'abc…')
  assert.equal(truncate('abc', 3), 'abc')
})
