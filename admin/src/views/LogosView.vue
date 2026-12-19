<script setup lang="ts">
import { computed, h, onMounted, onUnmounted, ref } from 'vue'
import {
  NButton,
  NCard,
  NDataTable,
  NForm,
  NFormItem,
  NInput,
  NInputNumber,
  NModal,
  NPagination,
  NPopconfirm,
  NProgress,
  NRadioButton,
  NRadioGroup,
  NSwitch,
  NTag,
  type DataTableColumns,
} from 'naive-ui'
import PageHeader from '@/components/PageHeader.vue'
import StateBlock from '@/components/StateBlock.vue'
import Icon from '@/components/Icon.vue'
import * as logosApi from '@/api/modules/logos'
import { toErrorMessage } from '@/api/errors'
import { toast } from '@/utils/feedback'
import { canWrite } from '@/session'

/**
 * 台标：单独一页管台标，而不是塞在频道页的列里。
 *
 * 为什么分开：频道页那一列要同时塞启停、排序、删除、EPG 关联，
 * 再加"这张图从哪来、要不要重抓"就挤成没法看的一行。
 * 而且台标的状态只有四种（无 / 外链 / 本地 / 抓取失败），
 * 单独一页按状态筛一遍就能一次处理完一批。
 */
const items = ref<logosApi.LogoItem[]>([])
const total = ref(0)
const loading = ref(false)
const error = ref('')
const refreshError = ref('')
const filter = ref<'all' | 'remote' | 'local' | 'none'>('all')
const keyword = ref('')
const page = ref(1)
const pageSize = 50

/** 勾选的行（频道 id），批量缓存用。 */
const selected = ref<number[]>([])

const status = ref<logosApi.LogoCacheStatus | null>(null)
const busy = ref(false)
const oneBusy = ref(0)
let poll: number | undefined
let pollInFlight = false
let pollController: AbortController | null = null
let loadGeneration = 0

/**
 * 台标源：和「源」一样的实体——可增删改、可停用、有优先级。
 *
 * 为什么不做成配置项：单一来源总有覆盖不到的名字，换库、试新库、
 * 临时停用某个库都是日常操作。逼人去改 config.yaml 再重启，
 * 等于这个功能没法用。
 */
const sources = ref<logosApi.LogoSource[]>([])
const srcLoading = ref(false)
const srcOpen = ref(false)
const srcSaving = ref(false)
const srcEditId = ref(0)
const srcForm = ref<logosApi.LogoSourceInput>({
  name: '',
  url_template: 'https://cdn.jsdelivr.net/gh/CCSH/IPTV@main/logo/%s.png',
  enabled: true,
  priority: 5,
})

async function loadSources(): Promise<void> {
  srcLoading.value = true
  try {
    const r = await logosApi.listLogoSources()
    sources.value = r.items
  } catch (e) {
    toast.error(toErrorMessage(e))
  } finally {
    srcLoading.value = false
  }
}

function openCreate(): void {
  srcEditId.value = 0
  srcForm.value = {
    name: '',
    url_template: 'https://cdn.jsdelivr.net/gh/CCSH/IPTV@main/logo/%s.png',
    enabled: true,
    priority: 5,
  }
  srcOpen.value = true
}

function openEdit(row: logosApi.LogoSource): void {
  srcEditId.value = row.id
  srcForm.value = {
    name: row.name,
    url_template: row.url_template,
    enabled: row.enabled,
    priority: row.priority,
  }
  srcOpen.value = true
}

async function saveSource(): Promise<void> {
  if (!canWrite.value) {
    toast.warning('当前账号没有管理权限')
    return
  }
  if (!srcForm.value.name.trim()) {
    toast.warning('请填写台标源名称')
    return
  }
  if (!srcForm.value.url_template.includes('%s')) {
    toast.warning('地址模板里必须包含 %s（频道名的位置）')
    return
  }
  srcSaving.value = true
  try {
    if (srcEditId.value > 0) {
      await logosApi.updateLogoSource(srcEditId.value, srcForm.value)
      toast.success('已保存')
    } else {
      await logosApi.createLogoSource(srcForm.value)
      toast.success('已新增台标源')
    }
    srcOpen.value = false
    await loadSources()
  } catch (e) {
    toast.error(toErrorMessage(e))
  } finally {
    srcSaving.value = false
  }
}

async function removeSource(row: logosApi.LogoSource): Promise<void> {
  if (!canWrite.value) return
  try {
    await logosApi.deleteLogoSource(row.id)
    toast.success(`已删除「${row.name}」`)
    await loadSources()
  } catch (e) {
    toast.error(toErrorMessage(e))
  }
}

/** 列表里直接开关：改完立刻生效，探测时按 enabled 过滤。 */
async function toggleSource(row: logosApi.LogoSource, on: boolean): Promise<void> {
  if (!canWrite.value) return
  try {
    await logosApi.updateLogoSource(row.id, {
      name: row.name,
      url_template: row.url_template,
      enabled: on,
      priority: row.priority,
    })
    row.enabled = on
  } catch (e) {
    toast.error(toErrorMessage(e))
    await loadSources()
  }
}

const pageCount = computed(() => Math.max(1, Math.ceil(total.value / pageSize)))
const running = computed(() => status.value?.running === true)

async function load(quiet = false): Promise<void> {
  const gen = ++loadGeneration
  if (!quiet) loading.value = true
  if (!quiet) {
    error.value = ''
    refreshError.value = ''
  }
  try {
    const r = await logosApi.listLogos({
      filter: filter.value,
      q: keyword.value.trim() || undefined,
      limit: pageSize,
      offset: (page.value - 1) * pageSize,
    })
    if (gen !== loadGeneration) return
    items.value = r.items
    total.value = r.total
    error.value = ''
    refreshError.value = ''
  } catch (e) {
    if (gen !== loadGeneration) return
    const msg = toErrorMessage(e)
    // 静默刷新（缓存结束后的列表更新）失败时保留旧列表，只提示刷新失败
    if (quiet && items.value.length > 0) refreshError.value = msg
    else error.value = msg
  } finally {
    if (gen === loadGeneration) loading.value = false
  }
}

function resetAndLoad(): void {
  page.value = 1
  selected.value = []
  void load()
}

function stopPolling(): void {
  window.clearInterval(poll)
  poll = undefined
  pollController?.abort()
  pollController = null
  pollInFlight = false
}

async function pollTick(): Promise<void> {
  // 标签页不可见 / 上一轮还没回来时不重复发请求
  if (document.hidden || pollInFlight) return
  pollInFlight = true
  const ctrl = new AbortController()
  pollController = ctrl
  try {
    const s = await logosApi.logoCacheStatus(ctrl.signal)
    if (ctrl.signal.aborted) return
    status.value = s
    if (!s.running) {
      window.clearInterval(poll)
      poll = undefined
      await load(true)
    }
  } catch {
    // 轮询失败（含切到后台被主动中止）不弹 toast：下一次会自己好
  } finally {
    if (pollController === ctrl) {
      pollController = null
      pollInFlight = false
    }
  }
}

/** 轮询进度；`running=false` 时收尾并重载列表（缩略图要换成本地那张）。 */
function startPolling(): void {
  window.clearInterval(poll)
  poll = window.setInterval(() => void pollTick(), 1500)
  void pollTick()
}

function onVisibilityChange(): void {
  // 回到前台立刻补一次进度；后台期间定时器回调会直接跳过
  if (!document.hidden && poll !== undefined) void pollTick()
}

async function cacheAll(): Promise<void> {
  if (!canWrite.value) return
  busy.value = true
  try {
    await logosApi.startLogoCache()
    toast.success('已开始缓存全部外链台标')
    startPolling()
  } catch (e) {
    toast.error(toErrorMessage(e))
  } finally {
    busy.value = false
  }
}

async function cacheSelected(): Promise<void> {
  if (!canWrite.value || selected.value.length === 0) return
  busy.value = true
  try {
    await logosApi.startLogoCache([...selected.value])
    toast.success(`已开始缓存选中的 ${selected.value.length} 个台标`)
    startPolling()
  } catch (e) {
    toast.error(toErrorMessage(e))
  } finally {
    busy.value = false
  }
}

async function cacheOne(row: logosApi.LogoItem): Promise<void> {
  if (!canWrite.value) return
  oneBusy.value = row.channel_id
  try {
    await logosApi.startLogoCache([row.channel_id])
    startPolling()
  } catch (e) {
    toast.error(toErrorMessage(e))
  } finally {
    oneBusy.value = 0
  }
}

/**
 * 按频道名从其它源补齐空台标。
 *
 * 为什么需要它：TXT 源是「名称,地址」两列，格式里没有台标字段，
 * 导入后整批是空的；而同一个台在 m3u 源里带 tvg-logo。
 * 服务端只填空值，不会覆盖已经手动上传或缓存过的台标。
 */
async function backfill(): Promise<void> {
  if (!canWrite.value) return
  busy.value = true
  try {
    // library=true：跨源继承之后，再按频道名去公共台标库探测一轮。
    // 卫视、地方台在 m3u 源里常常没有对应项，只能靠这一步。
    const st = await logosApi.backfillLogos({ library: true })
    const total = st.filled + st.library_filled
    if (total > 0) {
      const parts: string[] = []
      if (st.filled > 0) parts.push(`${st.filled} 个从其它源继承`)
      if (st.library_filled > 0) parts.push(`${st.library_filled} 个从台标库补上`)
      const tail = st.unmatched > 0 ? `，还有 ${st.unmatched} 个找不到` : ''
      toast.success(`按名补全：${parts.join('、')}${tail}`)
      await load()
    } else if (st.scanned === 0) {
      toast.info('没有空台标需要补')
    } else {
      toast.warning(`检查了 ${st.scanned} 个空台标，别的源和台标库里都没有，一个也没补上`)
    }
  } catch (e) {
    toast.error(toErrorMessage(e))
  } finally {
    busy.value = false
  }
}

function kindTag(kind: logosApi.LogoItem['kind']): { text: string; type: 'default' | 'warning' | 'success' } {
  switch (kind) {
    case 'local':
      return { text: '已本地化', type: 'success' }
    case 'remote':
      return { text: '外链', type: 'warning' }
    default:
      return { text: '无台标', type: 'default' }
  }
}

const columns = computed<DataTableColumns<logosApi.LogoItem>>(() => [
  { type: 'selection', width: 36 },
  {
    title: '台标',
    key: 'logo',
    width: 92,
    // ★ 样式必须内联：NDataTable 的 render 生成的节点不带 scoped 的 data-v 属性，
    // 写在 <style scoped> 里的 .thumb 选择器对它们不生效，图片会按原始尺寸铺满
    // 整行（一张二维码能撑到 300px 高，整个表格跟着变形）。
    render: (row) =>
      h(
        'div',
        { style: 'display:flex;align-items:center;justify-content:center;height:28px' },
        row.logo
          ? h('img', {
              src: row.logo,
              alt: row.name,
              style:
                'height:28px;width:auto;max-width:84px;object-fit:contain;border-radius: 2px;' +
                'background:rgba(255,255,255,0.04);display:block',
            })
          : h(
              'span',
              {
                style:
                  'display:inline-flex;align-items:center;justify-content:center;width:44px;height:28px;' +
                  'font-size:12px;color:#6c746d;border-radius: 2px;background:rgba(255,255,255,0.04)',
              },
              row.name.slice(0, 1),
            ),
      ),
  },
  {
    title: '频道',
    key: 'name',
    minWidth: 160,
    render: (row) => h('span', { class: row.enabled ? '' : 'muted' }, row.name),
  },
  { title: '分组', key: 'group', width: 140, ellipsis: { tooltip: true } },
  {
    title: '台标状态',
    key: 'kind',
    width: 110,
    render: (row) => {
      const k = kindTag(row.kind)
      return h(NTag, { size: 'small', bordered: false, type: k.type }, { default: () => k.text })
    },
  },
  {
    title: '操作',
    key: 'ops',
    width: 110,
    render: (row) =>
      h(
        NButton,
        {
          size: 'tiny',
          secondary: true,
          disabled: !canWrite.value || running.value || row.kind !== 'remote',
          loading: oneBusy.value === row.channel_id,
          onClick: () => void cacheOne(row),
        },
        { default: () => '缓存这张' },
      ),
  },
])

const srcColumns = computed<DataTableColumns<logosApi.LogoSource>>(() => [
  { title: '名称', key: 'name', width: 150, ellipsis: { tooltip: true } },
  {
    title: '地址模板',
    key: 'url_template',
    minWidth: 240,
    ellipsis: { tooltip: true },
    // 同样必须内联样式：render 出来的节点不带 scoped 的 data-v
    render: (row) => h('code', { style: 'font-size:12px;color:#6c746d' }, row.url_template),
  },
  { title: '优先级', key: 'priority', width: 80 },
  { title: '命中', key: 'hit_count', width: 70 },
  {
    title: '启用',
    key: 'enabled',
    width: 70,
    render: (row) =>
      h(NSwitch, {
        size: 'small',
        value: row.enabled,
        disabled: !canWrite.value,
        'onUpdate:value': (v: boolean) => void toggleSource(row, v),
      }),
  },
  {
    title: '操作',
    key: 'ops',
    width: 130,
    render: (row) =>
      h('div', { style: 'display:flex;gap:6px' }, [
        h(
          NButton,
          { size: 'tiny', secondary: true, disabled: !canWrite.value, onClick: () => openEdit(row) },
          { default: () => '编辑' },
        ),
        h(
          NPopconfirm,
          { onPositiveClick: () => void removeSource(row) },
          {
            trigger: () =>
              h(NButton, { size: 'tiny', quaternary: true, disabled: !canWrite.value }, { default: () => '删除' }),
            default: () => `删除「${row.name}」？已补上的台标不受影响。`,
          },
        ),
      ]),
  },
])

function onPage(p: number): void {
  page.value = p
  void load()
}

function onFilter(v: string | number): void {
  filter.value = String(v) as 'all' | 'remote' | 'local' | 'none'
  resetAndLoad()
}

onMounted(() => {
  void load()
  void loadSources()
  document.addEventListener('visibilitychange', onVisibilityChange)
  void logosApi
    .logoCacheStatus()
    .then((s) => {
      status.value = s
      if (s.running) startPolling()
    })
    .catch(() => {})
})

onUnmounted(() => {
  stopPolling()
  document.removeEventListener('visibilitychange', onVisibilityChange)
})
</script>

<template>
  <div class="page">
    <PageHeader
      title="台标"
      subtitle="按台标状态筛频道，批量把外链图标缓存到本机。缓存后电视不再直连图床，加载更快也更稳。"
    >
      <template #actions>
        <NButton secondary :loading="loading" @click="load()">
          <template #icon><Icon name="refresh" :size="15" /></template>
          刷新
        </NButton>
      </template>
    </PageHeader>

    <NCard size="small" :bordered="false">
      <template #header>
        <span class="cardTitle">台标源</span>
      </template>
      <template #header-extra>
        <NButton size="tiny" type="primary" :disabled="!canWrite" @click="openCreate">新增</NButton>
      </template>
      <div class="srcHint">
        按优先级从高到低依次探测，命中即停。模板里的 <code>%s</code> 会换成频道名（URL 编码）；不用的库停用即可，不必删。
      </div>
      <NDataTable
        :columns="srcColumns"
        :data="sources"
        :loading="srcLoading"
        :row-key="(r: logosApi.LogoSource) => r.id"
        :bordered="false"
        size="small"
      />
    </NCard>

    <div class="toolbar">
      <NRadioGroup :value="filter" size="small" @update:value="onFilter">
        <NRadioButton value="all">全部</NRadioButton>
        <NRadioButton value="remote">外链</NRadioButton>
        <NRadioButton value="local">已本地化</NRadioButton>
        <NRadioButton value="none">无台标</NRadioButton>
      </NRadioGroup>

      <NInput
        v-model:value="keyword"
        size="small"
        clearable
        placeholder="搜频道名 / 分组"
        class="search"
        @keyup.enter="resetAndLoad"
        @clear="resetAndLoad"
      >
        <template #prefix><Icon name="search" :size="14" /></template>
      </NInput>

      <div class="grow" />

      <NButton
        v-if="selected.length > 0"
        size="small"
        type="primary"
        :disabled="!canWrite || running"
        :loading="busy"
        @click="cacheSelected"
      >
        缓存选中（{{ selected.length }}）
      </NButton>
      <NButton size="small" secondary :disabled="!canWrite || running" :loading="busy" @click="backfill">
        按名补全
      </NButton>
      <NButton size="small" secondary :disabled="!canWrite || running" :loading="busy" @click="cacheAll">
        缓存全部外链
      </NButton>
    </div>

    <div v-if="running && status" class="progress">
      <NProgress
        type="line"
        :percentage="status.total > 0 ? Math.round((status.done / status.total) * 100) : 0"
        :status="status.failed > 0 ? 'warning' : 'default'"
        :height="6"
      />
      <span class="pi">
        进行中 {{ status.done }}/{{ status.total }} · 成功 {{ status.cached }} · 失败 {{ status.failed }} ·
        跳过 {{ status.skipped }}
      </span>
    </div>

    <StateBlock
      :loading="loading && items.length === 0"
      :error="error"
      :stale-error="refreshError"
      :empty="!loading && !error && items.length === 0"
      empty-title="没有符合条件的频道"
      empty-hint="换个筛选条件或清掉搜索词试试。"
      @retry="load()"
    >
      <NDataTable
        :columns="columns"
        :data="items"
        :row-key="(r: logosApi.LogoItem) => r.channel_id"
        :checked-row-keys="selected"
        :bordered="false"
        size="small"
        :scroll-x="720"
        @update:checked-row-keys="(keys: Array<string | number>) => (selected = keys as number[])"
      />
    </StateBlock>

    <div v-if="pageCount > 1" class="pager">
      <NPagination
        :page="page"
        :page-count="pageCount"
        :page-size="pageSize"
        :item-count="total"
        size="small"
        @update:page="onPage"
      />
    </div>

    <NModal
      v-model:show="srcOpen"
      preset="card"
      style="width: 560px"
      :title="srcEditId > 0 ? '编辑台标源' : '新增台标源'"
    >
      <NForm label-placement="top" size="small">
        <NFormItem label="名称">
          <NInput v-model:value="srcForm.name" placeholder="比如 CCSH 通用" />
        </NFormItem>
        <NFormItem label="地址模板（%s 是频道名的位置）">
          <NInput v-model:value="srcForm.url_template" placeholder="https://.../%s.png" />
        </NFormItem>
        <NFormItem label="优先级（0~100，越大越先试）">
          <NInputNumber
            :value="srcForm.priority"
            :min="0"
            :max="100"
            style="width: 160px"
            @update:value="(v: number | null) => (srcForm.priority = v ?? 0)"
          />
        </NFormItem>
        <NFormItem label="启用">
          <NSwitch v-model:value="srcForm.enabled" />
        </NFormItem>
      </NForm>
      <template #footer>
        <div style="display: flex; justify-content: flex-end; gap: 8px">
          <NButton size="small" @click="srcOpen = false">取消</NButton>
          <NButton size="small" type="primary" :loading="srcSaving" :disabled="!canWrite" @click="saveSource">
            保存
          </NButton>
        </div>
      </template>
    </NModal>
  </div>
</template>

<style scoped>
.page {
  display: flex;
  flex-direction: column;
  gap: 14px;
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
.search {
  width: 240px;
}
.progress {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.pi {
  font-size: 12.5px;
  color: #6c746d;
}
.pager {
  display: flex;
  justify-content: flex-end;
}
.muted {
  color: #6c746d;
}
.cardTitle {
  font-size: 13.5px;
  font-weight: 600;
}
.srcHint {
  margin-bottom: 8px;
  font-size: 12.5px;
  color: #6c746d;
}
.srcHint code {
  padding: 1px 4px;
  border-radius: 2px;
  background: rgba(255, 255, 255, 0.06);
}
</style>
