<script setup lang="ts">
import { computed, h, onBeforeUnmount, ref, watch } from 'vue'
import { NButton, NDataTable, NDrawer, NDrawerContent, NTag, type DataTableColumns } from 'naive-ui'
import * as sourcesApi from '@/api/modules/sources'
import type { PreviewItem, PreviewResult, Source } from '@/api/types'
import { toErrorMessage } from '@/api/errors'
import StateBlock from './StateBlock.vue'
import Icon from './Icon.vue'
import { truncate } from '@/utils/format'

const props = defineProps<{ show: boolean; source: Source | null }>()
const emit = defineEmits<{ (e: 'update:show', v: boolean): void }>()

const loading = ref(false)
const error = ref('')
const result = ref<PreviewResult | null>(null)
let loadGen = 0
let ctrl: AbortController | null = null
let disposed = false

const items = computed(() => result.value?.items ?? [])
// 同一源里可能有多条名称+地址都相同的线路；NDataTable 的 row-key 不传 index，
// 这里按「序号 + 名称 + 地址」预先生成稳定唯一键，避免重复 key 导致行错位。
const keyedItems = computed(() =>
  items.value.map((row, index) => ({ ...row, __key: `${index}-${row.name ?? ''}-${row.url ?? ''}` })),
)
function previewRowKey(row: PreviewItem & { __key?: string }): string {
  return row.__key ?? ''
}

/** 脏数据判定：没有地址、没有名称、地址不是协议开头 */
function isDirty(row: PreviewItem): boolean {
  return !row.url || !row.name || !/^[a-zA-Z][a-zA-Z0-9+.-]*:\/\//.test(row.url)
}

const dirtyCount = computed(() => items.value.filter(isDirty).length)

/**
 * 空结果时给具体原因。
 *
 * 以前不管什么原因都显示「这个源一条都没解析出来」，而最常见的两种
 * 其实是「填了面板首页」和「填了面板 API」——不点名的话用户会去反复改地址。
 */
const emptyHint = computed(() => {
  const f = result.value?.format
  if (f === 'json') return '拿到的是 JSON（面板 API 地址），要填「订阅 / 播放列表」地址'
  if (f === 'html') return '拿到的是网页（面板首页），要填「订阅 / 播放列表」地址'
  if (f === 'empty') return '源站返回了空内容'
  return '检查一下地址能不能打开、格式是不是选对了'
})

const columns: DataTableColumns<PreviewItem> = [
  {
    title: '#',
    key: 'index',
    width: 54,
    render: (_row, index) => h('span', { class: 'muted mono' }, String(index + 1)),
  },
  {
    title: '频道名',
    key: 'name',
    width: 180,
    ellipsis: { tooltip: true },
    render: (row) =>
      h(
        'span',
        { style: row.name ? '' : 'color:#e4635c' },
        row.name || '（空名称）',
      ),
  },
  {
    title: '分组',
    key: 'group',
    width: 110,
    render: (row) => (row.group ? h(NTag, { size: 'small', bordered: false }, { default: () => row.group }) : h('span', { class: 'muted' }, '未分组')),
  },
  { title: 'tvg-id', key: 'tvg_id', width: 130, render: (row) => h('span', { class: 'mono' }, row.tvg_id || '—') },
  {
    title: '地址',
    key: 'url',
    minWidth: 260,
    ellipsis: { tooltip: true },
    render: (row) =>
      h(
        'span',
        { class: 'mono', style: row.url ? 'color:#8fb6c4' : 'color:#e4635c' },
        row.url || '（空地址）',
      ),
  },
  {
    title: '体检',
    key: 'check',
    width: 88,
    render: (row) =>
      isDirty(row)
        ? h(NTag, { size: 'small', type: 'error', bordered: false }, { default: () => '脏数据' })
        : h(NTag, { size: 'small', type: 'success', bordered: false }, { default: () => '正常' }),
  },
]

async function load(): Promise<void> {
  const s = props.source
  if (!s) return
  const gen = ++loadGen
  if (ctrl) ctrl.abort()
  const myCtrl = new AbortController()
  ctrl = myCtrl
  loading.value = true
  error.value = ''
  result.value = null
  try {
    const r = await sourcesApi.previewSource(s.id, { signal: myCtrl.signal })
    // 只接受最新一次请求的结果：快速切换源 / 重新拉取时旧响应不能覆盖新结果
    if (disposed || gen !== loadGen) return
    result.value = r
  } catch (e) {
    if (myCtrl.signal.aborted || disposed || gen !== loadGen) return
    error.value = toErrorMessage(e)
  } finally {
    if (gen === loadGen) loading.value = false
    if (ctrl === myCtrl) ctrl = null
  }
}

watch(
  [() => props.show, () => props.source?.id],
  ([open]) => {
    if (open && props.source) void load()
    else {
      // 关闭或源被清空：作废在途请求
      loadGen += 1
      if (ctrl) {
        ctrl.abort()
        ctrl = null
      }
      loading.value = false
    }
  },
)

onBeforeUnmount(() => {
  disposed = true
  loadGen += 1
  if (ctrl) ctrl.abort()
})
</script>

<template>
  <NDrawer
    :show="show"
    :width="820"
    placement="right"
    @update:show="(v: boolean) => emit('update:show', v)"
  >
    <NDrawerContent closable>
      <template #header>
        <div class="head">
          <span>预览「{{ source?.name ?? '' }}」</span>
          <NTag size="small" :bordered="false" type="info">只读，不入库</NTag>
        </div>
      </template>

      <div class="meta">
        <p class="hint-text">
          这里显示的是刚从源站拉回来的前 50 条。看名字/地址对不对、有没有空行或乱码，
          确认没问题再回去点「立即刷新」把它真正写进频道库。
        </p>
        <div class="chips">
          <NTag size="small" :bordered="false">共 {{ result?.total ?? 0 }} 条</NTag>
          <NTag v-if="result?.format" size="small" :bordered="false">{{ result.format }}</NTag>
          <NTag v-if="result?.truncated" size="small" :bordered="false" type="warning">
            只显示前 50 条
          </NTag>
          <NTag v-if="dirtyCount > 0" size="small" :bordered="false" type="error">
            {{ dirtyCount }} 条像脏数据
          </NTag>
        </div>
      </div>

      <StateBlock :loading="loading" :error="error" :min-height="240" @retry="load">
        <StateBlock
          :empty="items.length === 0"
          empty-title="这个源一条都没解析出来"
          :empty-hint="emptyHint"
          :min-height="240"
        >
          <NDataTable
            :columns="columns"
            :data="keyedItems"
            :row-key="previewRowKey"
            :max-height="520"
            :scroll-x="1000"
            size="small"
            :bordered="false"
            striped
          />
        </StateBlock>
      </StateBlock>

      <template #footer>
        <div class="foot">
          <span class="hint-text">地址示例：{{ truncate(source?.url ?? '', 60) }}</span>
          <NButton size="small" :loading="loading" @click="load">
            <template #icon><Icon name="refresh" :size="14" /></template>
            重新拉一次
          </NButton>
        </div>
      </template>
    </NDrawerContent>
  </NDrawer>
</template>

<style scoped>
.head {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 15px;
  font-weight: 600;
}
.meta {
  margin-bottom: 14px;
}
.chips {
  display: flex;
  gap: 8px;
  margin-top: 10px;
  flex-wrap: wrap;
}
.foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}
</style>
