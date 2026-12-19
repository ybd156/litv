<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref } from 'vue'
import { NButton, NInput, NSelect, NTag } from 'naive-ui'
import PageHeader from '@/components/PageHeader.vue'
import StateBlock from '@/components/StateBlock.vue'
import Icon from '@/components/Icon.vue'
import * as logsApi from '@/api/modules/logs'
import { toErrorMessage } from '@/api/errors'
import { fmtClock, fmtIsoLocal } from '@/utils/format'

/**
 * 运行日志：直接把服务端内存环里的记录读出来。
 *
 * 为什么值得单独一页：出问题时用户的第一反应是"哪一步失败了"，
 * 而这个信息此前只能靠 docker logs 或 SSH 进容器翻 stdout。
 * 内存环重启即清空——这是刻意的：它服务的是"刚刚发生了什么"，
 * 跨重启的历史在 audit_logs 和容器日志里，混在一起会让人以为这里也持久。
 */
const items = ref<logsApi.LogEntry[]>([])
const dropped = ref(0)
const ringTotal = ref(0)
const loading = ref(false)
const error = ref('')
/** 轮询（静默刷新）失败时的提示：保留已显示的日志，不清空界面 */
const refreshError = ref('')
const level = ref<string>('info')
const keyword = ref('')
/** 暂停时不轮询，方便看清一屏不再被刷走。 */
const paused = ref(false)
const autoScroll = ref(true)
const listEl = ref<HTMLElement | null>(null)
let timer: number | undefined
let pollInFlight = false
let pollCtrl: AbortController | null = null
let loadGen = 0
let disposed = false

const levelOptions = [
  { label: '全部（含 DEBUG）', value: 'debug' },
  { label: 'INFO 及以上', value: 'info' },
  { label: 'WARN 及以上', value: 'warn' },
  { label: '只看 ERROR', value: 'error' },
]

const p2 = (n: number) => String(n).padStart(2, '0')

/** 完整时间戳（本地时区 + 偏移），界面 tooltip 与导出共用同一口径 */
function fullStamp(t: number): string {
  return fmtIsoLocal(t)
}

async function load(signal?: AbortSignal, manual = false): Promise<void> {
  const gen = ++loadGen
  if (manual) error.value = ''
  try {
    const r = await logsApi.getLogs(
      {
        level: level.value,
        q: keyword.value.trim() || undefined,
        limit: 800,
      },
      { signal },
    )
    if (disposed || gen !== loadGen) return
    items.value = r.items
    dropped.value = r.dropped
    ringTotal.value = r.total
    error.value = ''
    refreshError.value = ''
    if (autoScroll.value) await scrollToBottom()
  } catch (e) {
    if (signal?.aborted || disposed || gen !== loadGen) return
    const msg = toErrorMessage(e)
    if (manual || items.value.length === 0) error.value = msg
    else refreshError.value = msg
  }
}

async function scrollToBottom(): Promise<void> {
  await nextTick()
  const el = listEl.value
  if (el) el.scrollTop = el.scrollHeight
}

function startTimer(): void {
  stopTimer()
  if (paused.value || disposed) return
  timer = window.setInterval(() => void pollTick(), 2000)
}

function stopTimer(): void {
  if (timer !== undefined) {
    window.clearInterval(timer)
    timer = undefined
  }
  if (pollCtrl) {
    pollCtrl.abort()
    pollCtrl = null
  }
  pollInFlight = false
}

/** 轮询：页面隐藏 / 暂停 / 已有请求在飞时跳过，单次请求可被取消 */
async function pollTick(): Promise<void> {
  if (paused.value || document.hidden || pollInFlight || disposed) return
  pollInFlight = true
  const ctrl = new AbortController()
  pollCtrl = ctrl
  try {
    await load(ctrl.signal)
  } finally {
    if (pollCtrl === ctrl) pollCtrl = null
    pollInFlight = false
  }
}

function onVisibilityChange(): void {
  if (document.hidden) {
    // 隐藏时跳过轮询：不发请求、不堆积
    if (pollCtrl) {
      pollCtrl.abort()
      pollCtrl = null
    }
    pollInFlight = false
    return
  }
  if (!paused.value) void pollTick()
}

function togglePause(): void {
  paused.value = !paused.value
  startTimer()
}

function reloadAll(): void {
  loading.value = true
  if (pollCtrl) {
    pollCtrl.abort()
    pollCtrl = null
    pollInFlight = false
  }
  void load(undefined, true).finally(() => {
    loading.value = false
    if (!paused.value) startTimer()
  })
}

function stamp(t: number): string {
  return fmtClock(t)
}

function levelType(l: string): 'default' | 'info' | 'warning' | 'error' {
  switch (l) {
    case 'ERROR':
      return 'error'
    case 'WARN':
      return 'warning'
    case 'DEBUG':
      return 'default'
    default:
      return 'info'
  }
}

/** 下载当前视图为 txt：贴问题报告时比截图好搜。 */
function download(): void {
  const lines = items.value.map((e) => {
    // 导出与界面使用同一时区口径：浏览器本地时间，带 UTC 偏移；不再混用 UTC ISO
    const ts = fullStamp(e.time) || '—'
    return `${ts} ${e.level} ${e.msg}${e.attrs ? ' ' + e.attrs : ''}`
  })
  const header = `# LITV 运行日志：${lines.length} 条；时间按浏览器本地时区显示（含偏移）。`
  const blob = new Blob([[header, ...lines].join('\n')], { type: 'text/plain;charset=utf-8' })
  const a = document.createElement('a')
  a.href = URL.createObjectURL(blob)
  const now = new Date()
  a.download = `litv-logs-${now.getFullYear()}${p2(now.getMonth() + 1)}${p2(now.getDate())}-${p2(now.getHours())}${p2(now.getMinutes())}${p2(now.getSeconds())}.txt`
  a.click()
  window.setTimeout(() => URL.revokeObjectURL(a.href), 1000)
}

const hint = computed(() => {
  if (dropped.value > 0) {
    return `环里共 ${ringTotal.value} 条，更早的 ${dropped.value} 条已被覆盖（内存环容量固定）。`
  }
  return `环里共 ${ringTotal.value} 条。重启服务端后清空。`
})

onMounted(() => {
  void load(undefined, true)
  startTimer()
  document.addEventListener('visibilitychange', onVisibilityChange)
})

onUnmounted(() => {
  disposed = true
  loadGen += 1
  stopTimer()
  document.removeEventListener('visibilitychange', onVisibilityChange)
})
</script>

<template>
  <div class="page">
    <PageHeader title="日志" subtitle="服务端最近产生的运行日志。只读，不落库，重启后清空。">
      <template #actions>
        <NButton size="small" secondary :loading="loading" @click="reloadAll">
          <template #icon><Icon name="refresh" :size="15" /></template>
          刷新
        </NButton>
      </template>
    </PageHeader>

    <div class="toolbar">
        <NSelect
          v-model:value="level"
          size="small"
          class="lv"
          aria-label="日志级别"
        :options="levelOptions"
        @update:value="reloadAll"
      />
        <NInput
          v-model:value="keyword"
          size="small"
          clearable
          class="search"
          aria-label="搜索日志"
        placeholder="搜消息 / 属性（频道号、错误关键字）"
        @keyup.enter="reloadAll"
        @clear="reloadAll"
      >
        <template #prefix><Icon name="search" :size="14" /></template>
      </NInput>
      <div class="grow" />
      <NButton
        size="small"
        :secondary="!paused"
        :type="paused ? 'primary' : 'default'"
        :aria-pressed="paused"
        @click="togglePause"
      >
        {{ paused ? '继续' : '暂停' }}
      </NButton>
      <NButton size="small" secondary :aria-pressed="autoScroll" @click="autoScroll = !autoScroll">
        {{ autoScroll ? '自动滚动：开' : '自动滚动：关' }}
      </NButton>
      <NButton size="small" secondary :disabled="items.length === 0" @click="download">下载</NButton>
    </div>

    <div v-if="refreshError && items.length > 0" class="stale-note" role="status">
      自动刷新失败：{{ refreshError }}（当前显示的是上一次成功获取的日志，可点「刷新」重试）
    </div>

    <StateBlock
      :error="error"
      :empty="!loading && !error && items.length === 0"
      empty-title="没有日志"
      empty-hint="服务端刚重启，或筛选条件太窄。"
      @retry="reloadAll"
    >
      <div ref="listEl" class="list">
        <div v-for="(e, i) in items" :key="`${e.time}-${i}`" class="row">
          <span class="ts" :title="fullStamp(e.time)">{{ stamp(e.time) }}</span>
          <NTag size="tiny" :bordered="false" :type="levelType(e.level)" class="lv-tag">{{ e.level }}</NTag>
          <span class="msg">{{ e.msg }}</span>
          <span v-if="e.attrs" class="attrs">{{ e.attrs }}</span>
        </div>
      </div>
    </StateBlock>

    <p class="hint">{{ hint }} 时间按浏览器本地时区显示，导出文件使用同一口径（带时区偏移）。</p>
  </div>
</template>

<style scoped>
.page {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.toolbar {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.grow {
  flex: 1 1 auto;
}
.lv {
  width: 170px;
}
.search {
  width: 300px;
}
.list {
  height: calc(100vh - 300px);
  min-height: 260px;
  overflow: auto;
  padding: 8px 10px;
  border-radius: 2px;
  background: #1a1c1a;
  border: 1px solid #f7f9f7;
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12.5px;
  line-height: 1.75;
}
.row {
  display: flex;
  gap: 10px;
  align-items: baseline;
  white-space: pre-wrap;
  word-break: break-word;
}
.ts {
  flex: none;
  color: #6c746d;
}
.lv-tag {
  flex: none;
}
.msg {
  color: #cfdae2;
}
.attrs {
  color: #7d919f;
}
.hint {
  margin: 0;
  font-size: 12.5px;
  color: #6c746d;
}
.stale-note {
  padding: 7px 10px;
  border-radius: 2px;
  font-size: 12.5px;
  color: #c97a1e;
  background: rgba(201, 122, 30, 0.09);
  border: 1px solid rgba(201, 122, 30, 0.24);
}
</style>
