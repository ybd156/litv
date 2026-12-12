<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref } from 'vue'
import { NButton, NInput, NSelect, NTag } from 'naive-ui'
import PageHeader from '@/components/PageHeader.vue'
import StateBlock from '@/components/StateBlock.vue'
import Icon from '@/components/Icon.vue'
import * as logsApi from '@/api/modules/logs'
import { toErrorMessage } from '@/api/errors'
import { toMillis } from '@/utils/format'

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
const level = ref<string>('info')
const keyword = ref('')
/** 暂停时不轮询，方便看清一屏不再被刷走。 */
const paused = ref(false)
const autoScroll = ref(true)
const listEl = ref<HTMLElement | null>(null)
let timer: number | undefined

const levelOptions = [
  { label: '全部（含 DEBUG）', value: 'debug' },
  { label: 'INFO 及以上', value: 'info' },
  { label: 'WARN 及以上', value: 'warn' },
  { label: '只看 ERROR', value: 'error' },
]

async function load(): Promise<void> {
  error.value = ''
  try {
    const r = await logsApi.getLogs({
      level: level.value,
      q: keyword.value.trim() || undefined,
      limit: 800,
    })
    items.value = r.items
    dropped.value = r.dropped
    ringTotal.value = r.total
    if (autoScroll.value) await scrollToBottom()
  } catch (e) {
    error.value = toErrorMessage(e)
  }
}

async function scrollToBottom(): Promise<void> {
  await nextTick()
  const el = listEl.value
  if (el) el.scrollTop = el.scrollHeight
}

function startTimer(): void {
  window.clearInterval(timer)
  if (paused.value) return
  timer = window.setInterval(() => void load(), 2000)
}

function togglePause(): void {
  paused.value = !paused.value
  startTimer()
}

function reloadAll(): void {
  loading.value = true
  void load().finally(() => (loading.value = false))
}

function stamp(t: number): string {
  const ms = toMillis(t)
  if (!ms) return '—'
  const d = new Date(ms)
  const p = (n: number) => String(n).padStart(2, '0')
  return `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`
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
    const ts = (() => {
      const ms = toMillis(e.time)
      return ms ? new Date(ms).toISOString() : ''
    })()
    return `${ts} ${e.level} ${e.msg}${e.attrs ? ' ' + e.attrs : ''}`
  })
  const blob = new Blob([lines.join('\n')], { type: 'text/plain;charset=utf-8' })
  const a = document.createElement('a')
  a.href = URL.createObjectURL(blob)
  a.download = `litv-logs-${new Date().toISOString().slice(0, 19).replace(/[:T]/g, '-')}.txt`
  a.click()
  URL.revokeObjectURL(a.href)
}

const hint = computed(() => {
  if (dropped.value > 0) {
    return `环里共 ${ringTotal.value} 条，更早的 ${dropped.value} 条已被覆盖（内存环容量固定）。`
  }
  return `环里共 ${ringTotal.value} 条。重启服务端后清空。`
})

onMounted(() => {
  void load()
  startTimer()
})

onUnmounted(() => window.clearInterval(timer))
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
        :options="levelOptions"
        @update:value="reloadAll"
      />
      <NInput
        v-model:value="keyword"
        size="small"
        clearable
        class="search"
        placeholder="搜消息 / 属性（频道号、错误关键字）"
        @keyup.enter="reloadAll"
        @clear="reloadAll"
      >
        <template #prefix><Icon name="search" :size="14" /></template>
      </NInput>
      <div class="grow" />
      <NButton size="small" :secondary="!paused" :type="paused ? 'primary' : 'default'" @click="togglePause">
        {{ paused ? '继续' : '暂停' }}
      </NButton>
      <NButton size="small" secondary @click="autoScroll = !autoScroll">
        {{ autoScroll ? '自动滚动：开' : '自动滚动：关' }}
      </NButton>
      <NButton size="small" secondary :disabled="items.length === 0" @click="download">下载</NButton>
    </div>

    <StateBlock :error="error" :empty="!loading && !error && items.length === 0" empty-title="没有日志" empty-hint="服务端刚重启，或筛选条件太窄。">
      <div ref="listEl" class="list">
        <div v-for="(e, i) in items" :key="`${e.time}-${i}`" class="row">
          <span class="ts">{{ stamp(e.time) }}</span>
          <NTag size="tiny" :bordered="false" :type="levelType(e.level)" class="lv-tag">{{ e.level }}</NTag>
          <span class="msg">{{ e.msg }}</span>
          <span v-if="e.attrs" class="attrs">{{ e.attrs }}</span>
        </div>
      </div>
    </StateBlock>

    <p class="hint">{{ hint }}</p>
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
  border-radius: 8px;
  background: #0c141a;
  border: 1px solid #1c262e;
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
  color: #5f7280;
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
  color: #6f8593;
}
</style>
