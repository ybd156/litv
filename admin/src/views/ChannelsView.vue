<script setup lang="ts">
import { computed, h, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import {
  NButton,
  NCheckbox,
  NCheckboxGroup,
  NDataTable,
  NDropdown,
  NInput,
  NModal,
  NPopover,
  NSelect,
  NSpace,
  NTag,
  NTooltip,
  type DataTableColumns,
  type DataTableRowKey,
} from 'naive-ui'
import type { HTMLAttributes } from 'vue'
import PageHeader from '@/components/PageHeader.vue'
import StateBlock from '@/components/StateBlock.vue'
import ChannelFormModal from '@/components/ChannelFormModal.vue'
import ChannelStreamsPanel from '@/components/ChannelStreamsPanel.vue'
import Icon from '@/components/Icon.vue'
import { useDragSort } from '@/composables/useDragSort'
import * as channelsApi from '@/api/modules/channels'
import * as sourcesApi from '@/api/modules/sources'
import * as logosApi from '@/api/modules/logos'
import { clientGroupStats, mergeClientChannels, type ClientChannelRow } from '@/utils/clientChannels'
import type { Channel, ClientParsePolicy, GroupStat } from '@/api/types'
import { toErrorMessage } from '@/api/errors'
import { confirmDanger, toast } from '@/utils/feedback'
import { useNarrowScreen } from '@/composables/useNarrow'
import { canWrite } from '@/session'

// ---------- 台标批量缓存 ----------
// 服务端异步跑：POST 起任务，GET 轮询到 running=false。
// 不能同步等：几百张图，每张最多 15 秒。
const logoBusy = ref(false)
const logoStatus = ref<logosApi.LogoCacheStatus | null>(null)
let logoPoll: number | undefined
let logoPollBusy = false
let disposed = false

function clearLogoPoll(): void {
  if (logoPoll !== undefined) {
    window.clearInterval(logoPoll)
    logoPoll = undefined
  }
}

/** 轮询函数：页面隐藏时跳过本轮，且同一时刻最多一个状态请求在飞（避免慢请求叠加）。 */
async function pollLogoStatus(): Promise<void> {
  if (logoPollBusy || document.hidden || disposed) return
  logoPollBusy = true
  try {
    const s = await logosApi.logoCacheStatus()
    if (disposed) return
    logoStatus.value = s
    if (s.running) return
    clearLogoPoll()
    logoBusy.value = false
    if (s.failed > 0) {
      toast.warning(`台标缓存完成：本地化 ${s.cached}，失败 ${s.failed}（${s.last_err || '见日志'}）`)
    } else {
      toast.success(`台标缓存完成：本地化 ${s.cached} 个，跳过 ${s.skipped} 个`)
    }
    void reloadAll()
  } catch {
    clearLogoPoll()
    logoBusy.value = false
  } finally {
    logoPollBusy = false
  }
}

async function startLogoCache() {
  if (!canWrite.value) {
    toast.warning('当前账号没有管理权限，不能缓存台标')
    return
  }
  logoBusy.value = true
  try {
    await logosApi.startLogoCache()
    if (disposed) return
    clearLogoPoll()
    logoPoll = window.setInterval(() => void pollLogoStatus(), 2000)
  } catch (e) {
    logoBusy.value = false
    toast.error(toErrorMessage(e))
  }
}

const groups = ref<GroupStat[]>([])
const rows = ref<Channel[]>([])
/** 服务端处于客户端解析模式：列表由边缘现拉现解析，改名/隐藏/删线路等写操作不可用 */
const clientParse = ref(false)
/**
 * 客户端解析模式的本地数据集。
 *
 * 解析一次、之后筛选与翻页都在本地做——不能每次改关键词都重新拉一遍整包源
 * （那既有流量又慢，源大时还会让输入框卡顿）。
 */
const clientAll = ref<ClientChannelRow[]>([])
/** 当前页要显示的行 */
const clientRows = ref<ClientChannelRow[]>([])
/** 拉取/解析失败的源，界面要如实说明覆盖率 */
const clientFailed = ref<string[]>([])
/** 成功解析的源数量 */
const clientLoaded = ref(0)
const clientParsing = ref(false)
const total = ref(0)
const loading = ref(false)
const error = ref('')
const loaded = ref(false)

// B05：查询代号。快速切分组/翻页/搜索时，先发出的查询可能后返回，
// 把界面覆盖成上一次的结果。响应回来时对不上号就丢弃。
let queryGeneration = 0

const group = ref('')
const keyword = ref('')
const page = ref(1)
// 按源筛选：sourceFilter 为 null 表示全部来源
const sources = ref<Array<{ id: number; name: string }>>([])
const sourceFilter = ref<number | null>(null)
const sourceNameOf = (id?: number): string =>
  sources.value.find((s) => s.id === id)?.name ?? (id ? `源 #${id}` : '—')
const pageSize = ref(20)
const checkedKeys = ref<DataTableRowKey[]>([])

const formShow = ref(false)
const editing = ref<Channel | null>(null)

const batchGroupShow = ref(false)
const batchGroupValue = ref('')

const ALL_COLUMN_KEYS = ['logo', 'number', 'name', 'group', 'source', 'streams', 'epg', 'status'] as const
const COLUMN_LABELS: Record<string, string> = {
  logo: '台标',
  number: '频道号',
  name: '名称',
  group: '分组',
  source: '来源',
  streams: '线路数',
  epg: 'EPG',
  status: '状态',
}
const visibleColumns = ref<string[]>([...ALL_COLUMN_KEYS])

/**
 * 窄屏（<1280）自动收起次要列。
 *
 * 为什么不是"按屏幕宽度改样式"：这张表最宽时有 8 列 + 操作列，
 * 在 1024～1280 的分屏/笔记本上，横向滚动条会压住最右边的操作按钮。
 * 约定是：窄屏只留「名称 / 状态 / 主操作」，其余靠展开行看——
 * 展开行里已经有线路面板，缺的信息都在那儿。
 *
 * 用户手动在「列」菜单里选过的，以用户为准（只在窄屏时叠加收窄，
 * 宽屏立刻恢复用户的选择，不做持久化改写）。
 */
const isNarrow = useNarrowScreen()
const NARROW_HIDE = ['logo', 'number', 'group', 'source', 'epg'] as const

const effectiveColumns = computed<string[]>(() => {
  if (!isNarrow.value) return visibleColumns.value
  return visibleColumns.value.filter((k) => !(NARROW_HIDE as readonly string[]).includes(k))
})

const totalAll = computed(() => groups.value.reduce((sum, g) => sum + g.count, 0))
const groupNames = computed(() => groups.value.map((g) => g.name))
const selectedIds = computed(() => checkedKeys.value.map((k) => Number(k)))

async function loadGroups(): Promise<void> {
  try {
    groups.value = await channelsApi.listGroups()
  } catch {
    // 分组侧栏失败不阻塞主表
    groups.value = []
  }
}

/** 拉源列表：按源筛选和「来源」列都要用 */
async function loadSources(): Promise<void> {
  try {
    const list = await sourcesApi.listSources()
    sources.value = list.map((s) => ({ id: s.id, name: s.name || `源 #${s.id}` }))
  } catch {
    sources.value = []
  }
}

async function loadChannels(silent = false, force = false): Promise<void> {
  // 客户端解析模式：数据在浏览器里。已经解析过一次就直接本地筛选，
  // 不再把整包源重新拉一遍（force=true 才重新解析，用于「刷新」）。
  if (clientParse.value && !force) {
    applyClientFilter()
    return
  }

  // B05：查询序列保护。
  //
  // 快速连续切分组/翻页/改关键词时，先发出的查询可能后返回，
  // 把界面覆盖成上一次的结果——用户看到"切了分组但列表没变"。
  const gen = ++queryGeneration
  loading.value = true
  if (!silent) error.value = ''
  try {
    const res = await channelsApi.listChannels({
      group: group.value || undefined,
      q: keyword.value.trim() || undefined,
      sourceId: sourceFilter.value ?? undefined,
      page: page.value,
      size: pageSize.value,
    })
    // 过期响应：不要动 rows/total/error，也别关 loading（那是新请求的事）
    if (gen !== queryGeneration) return
    clientParse.value = res.clientParse === true
    if (clientParse.value) {
      // 服务端只给「源原文入口 + 屏蔽规则」，列表要在浏览器里解析
      await loadClientChannels(res.rawPaths ?? [], res.policy)
      return
    }
    rows.value = res.items
    total.value = res.total
    loaded.value = true
    error.value = ''
  } catch (e) {
    if (gen !== queryGeneration) return
    error.value = toErrorMessage(e)
  } finally {
    if (gen === queryGeneration) loading.value = false
  }
}

/**
 * 客户端解析模式：拉各源原文 → 在浏览器里解析合并。
 *
 * `mergeClientChannels` 的规则与电视端 `M3uClient.build()` 一致，
 * 所以这里算出来的就是「电视上到底有哪些台」。
 */
async function loadClientChannels(rawPaths: string[], policy?: ClientParsePolicy): Promise<void> {
  clientParsing.value = true
  try {
    const texts = await Promise.all(
      rawPaths.map(async (rawPath) => {
        try {
          return { rawPath, text: await sourcesApi.fetchSourceText(rawPath) }
        } catch {
          // 单个源失败不该把整页打死；交给 mergeClientChannels 记进 failed
          return { rawPath, text: '' }
        }
      }),
    )
    const res = mergeClientChannels(texts, policy)
    clientAll.value = res.rows
    clientFailed.value = res.failed
    clientLoaded.value = res.loaded
    // 客户端解析模式下 D1 里没有频道表，分组侧栏也只能由解析结果算
    groups.value = clientGroupStats(res.rows)
    loaded.value = true
    error.value = ''
    checkedKeys.value = []
    page.value = 1
    applyClientFilter()
  } finally {
    clientParsing.value = false
  }
}

/** 本地筛选（分组 / 关键词 / 按源，与查询接口同义）。分页交给表格自己切 */
function applyClientFilter(): void {
  const kw = keyword.value.trim().toLowerCase()
  const g = group.value
  const sid = sourceFilter.value
  clientRows.value = clientAll.value.filter((row) => {
    if (g && row.group !== g) return false
    if (sid !== null && row.sourceId !== sid) return false
    if (!kw) return true
    return row.name.toLowerCase().includes(kw) || row.tvgId.toLowerCase().includes(kw)
  })
  total.value = clientRows.value.length
}

async function reloadAll(): Promise<void> {
  checkedKeys.value = []
  if (clientParse.value) {
    // 重新拉源并解析（分组侧栏由解析结果重算）
    await loadChannels(true, true)
    return
  }
  await Promise.all([loadGroups(), loadChannels(true)])
}

let searchTimer: number | undefined
watch(keyword, () => {
  window.clearTimeout(searchTimer)
  searchTimer = window.setTimeout(() => {
    if (page.value === 1) void loadChannels()
    else page.value = 1
  }, 320)
})

watch(group, () => {
  if (page.value === 1) void loadChannels()
  else page.value = 1
})

watch([page, pageSize], () => void loadChannels(true))

function selectGroup(name: string): void {
  if (group.value === name) return
  group.value = name
}

// ---------- 拖拽排序 ----------
const { dragKey, overKey, start, over, end, drop, move } = useDragSort<Channel>({
  items: rows,
  keyOf: (c) => c.id,
  onDrop: async (next) => {
    try {
      await channelsApi.reorderChannels(next.map((c) => c.id))
      toast.success('顺序已保存')
      await loadChannels(true)
    } catch (e) {
      toast.error(toErrorMessage(e))
      await loadChannels(true)
    }
  },
})

function rowProps(row: Channel): HTMLAttributes {
  const isDragging = dragKey.value === row.id
  const isOver = overKey.value === row.id && dragKey.value !== null && !isDragging
  return {
    draggable: canWrite.value,
    class: isDragging ? 'dragging' : isOver ? 'drag-over' : '',
    onDragstart: (e: Event) => start(row.id, e as DragEvent),
    onDragover: (e: Event) => over(row.id, e as DragEvent),
    onDrop: (e: Event) => {
      e.preventDefault()
      void drop(row.id)
    },
    onDragend: () => end(),
  }
}

// ---------- 批量操作 ----------
async function batch(
  action: 'enable' | 'disable' | 'delete' | 'set_group',
  value?: string,
): Promise<void> {
  if (!canWrite.value) {
    toast.warning('当前账号没有管理权限，不能批量修改频道')
    return
  }
  const ids = selectedIds.value
  if (!ids.length) return
  try {
    await channelsApi.batchChannels(ids, action, value)
    toast.success(`已处理 ${ids.length} 个频道`)
    await reloadAll()
  } catch (e) {
    toast.error(toErrorMessage(e))
  }
}

function confirmBatchDelete(): void {
  const ids = selectedIds.value
  if (!ids.length) return
  // 线路数是当前页已知的：只统计选中行的 stream_count，不假装知道全量
  const streams = rows.value
    .filter((r) => ids.includes(r.id))
    .reduce((sum, r) => sum + (r.stream_count ?? 0), 0)
  confirmDanger({
    action: `删除选中的 ${ids.length} 个频道`,
    count: ids.length,
    unit: `个频道（含 ${streams} 条线路）`,
    cascade: ['这些台的收藏', '续播进度', '节目提醒'],
    note: '电视上会立刻看不到这些台。',
    onConfirm: () => batch('delete'),
    confirmText: '删除',
  })
}

async function applyBatchGroup(): Promise<void> {
  if (!canWrite.value) {
    toast.warning('当前账号没有管理权限，不能修改分组')
    return
  }
  const name = batchGroupValue.value.trim()
  if (!name) {
    toast.warning('先填一个分组名')
    return
  }
  await batch('set_group', name)
  batchGroupShow.value = false
  batchGroupValue.value = ''
}

// ---------- 单条操作 ----------
function openCreate(): void {
  if (!canWrite.value) {
    toast.warning('当前账号没有管理权限，不能新增频道')
    return
  }
  editing.value = null
  formShow.value = true
}

function openEdit(row: Channel): void {
  if (!canWrite.value) {
    toast.warning('当前账号没有管理权限，不能编辑频道')
    return
  }
  editing.value = row
  formShow.value = true
}

function remove(row: Channel): void {
  if (!canWrite.value) {
    toast.warning('当前账号没有管理权限，不能删除频道')
    return
  }
  confirmDanger({
    action: `删除频道「${row.name}」`,
    count: row.stream_count ?? 0,
    unit: '条线路',
    cascade: ['这个台的收藏', '续播进度', '节目提醒'],
    note: '频道本身也会被删除，电视上立刻看不到。',
    onConfirm: async () => {
      await channelsApi.deleteChannel(row.id)
      toast.success('已删除')
      await reloadAll()
    },
    confirmText: '删除',
  })
}

/**
 * 真正执行启用/停用切换。
 *
 * ★ 必须走 `patchChannel`（部分更新），只发 `{enabled}`：
 * 旧服务端把这个接口当**全量覆盖**，只发一个字段会把没提到的
 * name/group/logo/tvg_id/number 全写成空值——点一下「停用」，频道名就没了。
 * 服务端已改成按需更新，前端这里也只说「我要改什么」，两边都收窄。
 */
async function applyToggle(row: Channel): Promise<void> {
  if (!canWrite.value) {
    toast.warning('当前账号没有管理权限，不能启用或停用频道')
    return
  }
  const next = !row.enabled
  try {
    await channelsApi.patchChannel(row.id, { enabled: next })
    row.enabled = next
    toast.success(next ? `「${row.name}」已启用` : `「${row.name}」已停用`)
  } catch (e) {
    toast.error(toErrorMessage(e))
  }
}

function toggleEnabled(row: Channel): void {
  if (row.enabled) {
    confirmDanger({
      action: `停用频道「${row.name}」`,
      count: 1,
      unit: '个频道',
      cascade: ['电视上这个台'],
      note: '只切换启用状态：名称 / 分组 / 台标 / 频道号 / EPG 映射都不会改。',
      reversible: true,
      onConfirm: () => applyToggle(row),
      confirmText: '停用',
    })
    return
  }
  // 启用是恢复动作、没有数据风险，不再弹确认框。
  // 全都弹确认的结果是用户对确认框麻木，连「删除」也会条件反射点确定。
  void applyToggle(row)
}

function markRowChanged(): void {
  void loadChannels(true)
  void loadGroups()
}

// ---------- 列 ----------
/**
 * 台标格子：点一下出菜单，可以「抓取到本地 / 上传 / 清除」。
 *
 * 为什么要有"抓取到本地"：源里的 tvg-logo 大多是外链，挂了或防盗链时
 * 电视上就是一片空白。抓到本地之后统一由服务端 /logo/{id} 出图，
 * 所有终端都稳定。
 */
function logoCell(row: Channel) {
  const inner = row.logo
    ? h('img', { src: row.logo, class: 'logo-thumb', alt: row.name, loading: 'lazy' })
    : h('span', { class: 'logo-fallback' }, row.name.slice(0, 2))

  const isLocal = (row.logo ?? '').startsWith('/logo/')
  const options = [
    { label: isLocal ? '重新抓取外链' : '抓取外链到本地', key: 'fetch' },
    { label: '上传图片…', key: 'upload' },
    { label: '清除台标', key: 'clear' },
  ]
  return h(
    NDropdown,
    {
      options,
      trigger: 'click',
      disabled: !canWrite.value,
      onSelect: (k: string) => void handleLogoAction(row, k),
    },
    { default: () => inner },
  )
}

async function handleLogoAction(row: Channel, key: string): Promise<void> {
  if (!canWrite.value) {
    toast.warning('当前账号没有管理权限，不能修改台标')
    return
  }
  if (key === 'fetch') {
    try {
      await channelsApi.fetchLogo(row.id)
      toast.success('台标已抓到本地')
      await loadChannels(true)
    } catch (e) {
      toast.error(toErrorMessage(e))
    }
    return
  }
  if (key === 'clear') {
    try {
      await channelsApi.deleteLogo(row.id)
      toast.success('已清除')
      await loadChannels(true)
    } catch (e) {
      toast.error(toErrorMessage(e))
    }
    return
  }
  if (key === 'upload') {
    const input = document.createElement('input')
    input.type = 'file'
    input.accept = 'image/png,image/jpeg,image/webp,image/gif,image/bmp'
    input.onchange = async () => {
      const f = input.files?.[0]
      if (!f) return
      try {
        await channelsApi.uploadLogoFile(row.id, f)
        toast.success('台标已更新')
        await loadChannels(true)
      } catch (e) {
        toast.error(toErrorMessage(e))
      }
    }
    input.click()
  }
}

const allColumns = computed<Record<string, DataTableColumns<Channel>[number]>>(() => ({
  logo: {
    title: '台标',
    key: 'logo',
    width: 60,
    render: (row) => logoCell(row),
  },
  number: {
    title: '号',
    key: 'number',
    width: 56,
    render: (row) => h('span', { class: 'mono muted' }, row.number ?? '—'),
  },
  name: {
    title: '频道名',
    key: 'name',
    minWidth: 168,
    ellipsis: { tooltip: true },
    render: (row) =>
      h('div', { class: 'name-cell' }, [
        h('span', { class: 'nm' }, row.name),
        row.tvg_id ? h('span', { class: 'tid mono' }, row.tvg_id) : null,
      ]),
  },
  group: {
    title: '分组',
    key: 'group',
    width: 100,
    render: (row) =>
      h(NTag, { size: 'small', bordered: false }, { default: () => row.group || '未分组' }),
  },
  source: {
    title: '来源',
    key: 'source_id',
    width: 130,
    ellipsis: { tooltip: true },
    // Channel.source_id 现在在类型里了（服务端一直有这个字段），不用再强转
    render: (row) => h('span', { class: 'muted' }, sourceNameOf(row.source_id)),
  },
  streams: {
    title: '线路',
    key: 'stream_count',
    width: 76,
    render: (row) => {
      const n = row.stream_count ?? 0
      return h(
        NTag,
        { size: 'small', bordered: false, type: n === 0 ? 'error' : n > 1 ? 'success' : 'default' },
        { default: () => (n === 0 ? '无线路' : `${n} 条`) },
      )
    },
  },
  epg: {
    title: 'EPG 匹配',
    key: 'epg_id',
    width: 132,
    render: (row) =>
      row.epg_id
        ? h('span', { class: 'mono', style: 'color:#6c746d' }, row.epg_id)
        : h(NTag, { size: 'small', bordered: false, type: 'warning' }, { default: () => '未匹配' }),
  },
  status: {
    title: '状态',
    key: 'enabled',
    width: 104,
    render: (row) => {
      // ★ 三态，不是两态：上游已移除 ≠ 用户手动停用。
      // 服务端用独立列 `channels.src_missing` 记（不复用 enabled=0），**下发的是
      // `missing_since`（Unix 秒，0 = 仍在）**，不是布尔 `missing`——曾经按
      // `row.missing === true` 判，那个字段服务端从来不发，于是这个标签从未显示过。
      // 这里如果只显示「已停用」，用户会以为是自己关的，永远找不到「为什么少了一个台」。
      if ((row.missing_since ?? 0) > 0) {
        return h(
          NTooltip,
          null,
          {
            trigger: () =>
              h(
                NTag,
                { size: 'small', bordered: false, type: 'error' },
                { default: () => '上游已移除' },
              ),
            default: () =>
              '最近一轮源解析里已经没有这个台了，所以它不再出现在电视端。' +
              '线路已被清空；源里重新出现后刷新源即可恢复，也可以手动补一条线路。',
          },
        )
      }
      return h(
        NTag,
        { size: 'small', bordered: false, type: row.enabled ? 'success' : 'default' },
        { default: () => (row.enabled ? '启用中' : '已停用') },
      )
    },
  },
}))

const columns = computed<DataTableColumns<Channel>>(() => {
  const list: DataTableColumns<Channel> = [
    { type: 'selection' },
    {
      type: 'expand',
      renderExpand: (row) =>
        h(ChannelStreamsPanel, {
          channelId: row.id,
          channelName: row.name,
          // 上游已移除的频道要在线路面板顶部说明一句，否则用户只看到「还没有线路」，
          // 以为是自己配错了。判据同上一处：`missing_since > 0`。
          channelMissing: (row.missing_since ?? 0) > 0,
          onChanged: markRowChanged,
        }),
    },
    {
      title: '',
      key: 'drag',
      width: 36,
      render: () => h('span', { class: 'drag-handle', title: '按住这一行拖动排序' }, [h(Icon, { name: 'grip', size: 15 })]),
    },
  ]
  for (const key of ALL_COLUMN_KEYS) {
    if (effectiveColumns.value.includes(key)) list.push(allColumns.value[key])
  }
  list.push({
    title: '操作',
    key: 'actions',
    width: 204,
    fixed: 'right',
    render: (row) =>
      h(NSpace, { size: 2, wrap: false, align: 'center' }, {
        default: () => [
          h(
            NButton,
            {
              size: 'tiny',
              quaternary: true,
              type: 'primary',
              disabled: !canWrite.value,
              onClick: () => openEdit(row),
            },
            { default: () => '编辑' },
          ),
          h(NTooltip, null, {
            trigger: () =>
              h(
                NButton,
                {
                  size: 'tiny',
                  quaternary: true,
                  disabled: !canWrite.value,
                  'aria-label': '上移频道',
                  onClick: () => void move(row.id, -1),
                },
                { icon: () => h(Icon, { name: 'up', size: 14 }) },
              ),
            default: () => '上移',
          }),
          h(NTooltip, null, {
            trigger: () =>
              h(
                NButton,
                {
                  size: 'tiny',
                  quaternary: true,
                  disabled: !canWrite.value,
                  'aria-label': '下移频道',
                  onClick: () => void move(row.id, 1),
                },
                { icon: () => h(Icon, { name: 'down', size: 14 }) },
              ),
            default: () => '下移',
          }),
          h(NTooltip, null, {
            trigger: () =>
              h(
                NButton,
                {
                  size: 'tiny',
                  quaternary: true,
                  type: row.enabled ? 'default' : 'success',
                  disabled: !canWrite.value,
                  onClick: () => toggleEnabled(row),
                },
                { default: () => (row.enabled ? '停用' : '启用') },
              ),
            default: () => (row.enabled ? '停用这个频道' : '重新启用'),
          }),
          h(
            NButton,
            {
              size: 'tiny',
              quaternary: true,
              type: 'error',
              disabled: !canWrite.value,
              'aria-label': '删除频道',
              title: '删除频道',
              onClick: () => remove(row),
            },
            { icon: () => h(Icon, { name: 'trash', size: 14 }) },
          ),
        ],
      }),
  })
  return list
})

const pagination = computed(() => ({
  page: page.value,
  pageSize: pageSize.value,
  itemCount: total.value,
  showSizePicker: true,
  pageSizes: [20, 50, 100],
  prefix: (info: { itemCount?: number }) => `共 ${info.itemCount ?? 0} 个频道`,
  onChange: (p: number) => {
    page.value = p
  },
  onUpdatePageSize: (s: number) => {
    pageSize.value = s
    page.value = 1
  },
}))

/**
 * 客户端解析模式的只读表。
 *
 * 没有「操作」列是刻意的：D1 里没有这些行，改名/停用/删线路都改不动。
 * 能改的只有「源」（源管理）和「屏蔽」（屏蔽页），提示条里写清了。
 */
const clientColumns = computed<DataTableColumns<ClientChannelRow>>(() => [
  {
    title: '台标',
    key: 'logo',
    width: 60,
    render: (row) =>
      row.logo
        ? h('img', { src: row.logo, class: 'logo-thumb', alt: row.name, loading: 'lazy' })
        : h('span', { class: 'logo-fallback' }, row.name.slice(0, 2)),
  },
  { title: '名称', key: 'name', minWidth: 180, ellipsis: { tooltip: true } },
  { title: '分组', key: 'group', width: 160, ellipsis: { tooltip: true } },
  {
    title: '来源',
    key: 'sourceId',
    width: 150,
    ellipsis: { tooltip: true },
    render: (row) => sourceNameOf(row.sourceId),
  },
  {
    title: '线路',
    key: 'streams',
    width: 80,
    render: (row) => `${row.streams} 条`,
  },
  {
    title: '状态',
    key: 'enabled',
    width: 96,
    render: () => h(NTag, { size: 'small', type: 'success', bordered: false }, { default: () => '在播' }),
  },
])

onMounted(async () => {
  // 先拉主表：它决定当前是不是客户端解析模式。那种模式下分组侧栏由解析结果
  // 算（D1 里没有频道表，分组接口只会返回空），所以分组要放在它之后。
  await loadChannels()
  await loadSources()
  if (!clientParse.value) await loadGroups()
})

watch(sourceFilter, () => {
  page.value = 1
  void loadChannels()
})

onBeforeUnmount(() => {
  disposed = true
  clearLogoPoll()
  if (searchTimer !== undefined) {
    window.clearTimeout(searchTimer)
    searchTimer = undefined
  }
  // 卸载后到达的查询响应直接作废
  queryGeneration += 1
})
</script>

<template>
  <div>
    <PageHeader
      title="频道管理"
      subtitle="这里是电视上看到的台。左边按分组筛，右边直接拖行就能调顺序（只在当前页内生效）。"
    >
      <template #actions>
        <NButton size="small" :loading="loading" @click="reloadAll">
          <template #icon><Icon name="refresh" :size="15" /></template>
          刷新
        </NButton>
        <NButton
          size="small"
          :loading="logoBusy"
          :disabled="!canWrite || clientParse || logoBusy"
          title="把频道里还是外链的台标抓下来存到 NAS，之后不再依赖源站"
          @click="startLogoCache"
        >
          缓存台标
        </NButton>
        <NTag v-if="logoBusy && logoStatus" size="small" type="info" :bordered="false">
          {{ logoStatus.done }}/{{ logoStatus.total }}
        </NTag>
        <NButton size="small" type="primary" :disabled="!canWrite || clientParse" @click="openCreate">
          <template #icon><Icon name="plus" :size="15" /></template>
          新增频道
        </NButton>
      </template>
    </PageHeader>

    <!-- 客户端解析模式：数据不在 D1 里，是浏览器现拉源解析出来的。
         写操作（改名/隐藏/删线路/探活）依赖频道表，这里如实说明。 -->
    <div v-if="clientParse" class="client-parse-tip">
      当前服务端是<b>客户端解析模式</b>：这份列表是浏览器现拉源原文解析出来的，
      不写数据库，也不占边缘的 CPU 额度。电视端同样自己拉源解析，
      合并与屏蔽规则一致，所以你看到的与电视上一致。
      <br />
      这个模式下<b>改名 / 改分组 / 停用在本页改不了</b>——那些改动存在库里的频道行上，
      而客户端解析模式不写这些行。要换台请到「源管理」改源，要隐藏分组或频道请用「屏蔽」。
      <span v-if="clientFailed.length > 0">
        <br />
        另有 {{ clientFailed.length }} 个源没解析出频道（地址可能不是订阅文件，或拉取失败），
        这部分不在下表里。
      </span>
    </div>

    <div class="layout">
      <aside class="groups">
        <div class="g-title">分组</div>
        <button class="g-item" :class="{ active: group === '' }" @click="selectGroup('')">
          <span class="g-name">全部频道</span>
          <span class="g-count">{{ totalAll }}</span>
        </button>
        <button
          v-for="g in groups"
          :key="g.name"
          class="g-item"
          :class="{ active: group === g.name }"
          @click="selectGroup(g.name)"
        >
          <span class="g-name ellipsis">{{ g.name }}</span>
          <span class="g-count">{{ g.count }}</span>
        </button>
        <p v-if="groups.length === 0" class="g-empty">还没有分组</p>
      </aside>

      <div class="main">
        <div class="toolbar">
          <NInput
            v-model:value="keyword"
            size="small"
            clearable
            placeholder="搜频道名 / tvg-id / 频道号"
            style="width: 260px"
          >
            <template #prefix><Icon name="search" :size="15" /></template>
          </NInput>

          <!-- 按源筛选：源一多，混在一起就分不清哪个台来自哪个源 -->
          <NSelect
            v-model:value="sourceFilter"
            size="small"
            clearable
            placeholder="全部来源"
            style="width: 170px"
            :options="sources.map((s) => ({ label: s.name, value: s.id }))"
          />

          <NPopover
            v-if="!clientParse"
            trigger="click"
            placement="bottom-start"
            style="max-width: 240px"
          >
            <template #trigger>
              <NButton size="small" secondary>
                <template #icon><Icon name="grip" :size="14" /></template>
                列（{{ visibleColumns.length }}）
              </NButton>
            </template>
            <NCheckboxGroup v-model:value="visibleColumns">
              <NSpace vertical :size="8">
                <NCheckbox
                  v-for="key in ALL_COLUMN_KEYS"
                  :key="key"
                  :value="key"
                  :label="COLUMN_LABELS[key]"
                />
              </NSpace>
            </NCheckboxGroup>
          </NPopover>

          <span class="spacer" />
          <span class="hint-text">
            {{ clientParse ? '客户端解析模式下这张表只读' : '拖动任意一行可以调整顺序' }}
          </span>
        </div>

        <div v-if="checkedKeys.length > 0" class="batch-bar">
          <span class="count">已选 {{ checkedKeys.length }} 个</span>
          <NButton size="tiny" secondary :disabled="!canWrite" @click="batch('enable')">批量启用</NButton>
          <NButton size="tiny" secondary :disabled="!canWrite" @click="batch('disable')">批量停用</NButton>
          <NButton size="tiny" secondary :disabled="!canWrite" @click="batchGroupShow = true">改分组</NButton>
          <NButton size="tiny" type="error" secondary :disabled="!canWrite" @click="confirmBatchDelete">删除</NButton>
          <span class="spacer" />
          <NButton size="tiny" quaternary @click="checkedKeys = []">取消选择</NButton>
        </div>

        <div v-if="!clientParse" class="card-panel table-wrap">
          <StateBlock
            :loading="loading && !loaded"
            :error="error"
            :empty="loaded && rows.length === 0"
            :min-height="360"
            @retry="loadChannels()"
          >
            <template #empty-action>
              <NSpace :size="8" justify="center">
                <NButton size="small" type="primary" :disabled="!canWrite" @click="openCreate">
                  <template #icon><Icon name="plus" :size="14" /></template>
                  手动建一个频道
                </NButton>
              </NSpace>
              <p class="hint-text" style="margin-top: 10px">
                通常是先在「源管理」导入 M3U，频道会自动出现；这里也支持手动加。
              </p>
            </template>

            <NDataTable
              v-model:checked-row-keys="checkedKeys"
              :columns="columns"
              :data="rows"
              :row-key="(row: Channel) => row.id"
              :row-props="rowProps"
              :pagination="pagination"
              :loading="loading"
              :scroll-x="1140"
              :bordered="false"
              size="small"
              remote
              striped
            />
          </StateBlock>
        </div>

        <!-- 客户端解析模式：只读表。数据是浏览器现拉源解析的，库里没有这些行，
             所以没有「操作」列，翻页/筛选也都在本地做。 -->
        <div v-else class="card-panel table-wrap">
          <StateBlock
            :loading="clientParsing || (loading && !loaded)"
            :error="error"
            :empty="loaded && clientRows.length === 0"
            :min-height="360"
            @retry="reloadAll"
          >
            <template #empty-action>
              <p class="hint-text">
                这个模式下列表由浏览器解析源得到。没有频道最常见的原因是：源地址填的是面板首页
                而不是订阅地址（播放列表），或者源里的分组全被屏蔽了。
              </p>
            </template>

            <NDataTable
              :columns="clientColumns"
              :data="clientRows"
              :row-key="(row: ClientChannelRow) => row.key"
              :pagination="pagination"
              :loading="clientParsing"
              :scroll-x="860"
              :bordered="false"
              size="small"
              striped
            />
          </StateBlock>
        </div>
      </div>
    </div>

    <ChannelFormModal
      v-model:show="formShow"
      :channel="editing"
      :groups="groupNames"
      :default-group="group"
      @saved="reloadAll"
    />

    <NModal
      v-model:show="batchGroupShow"
      preset="card"
      title="把这些频道移到哪个分组"
      style="width: 460px; max-width: 92vw"
      :bordered="false"
    >
      <NSelect
        v-model:value="batchGroupValue"
        :options="groupNames.map((g) => ({ label: g, value: g }))"
        filterable
        tag
        clearable
        placeholder="选一个已有分组，或直接输入新的分组名"
      />
      <template #footer>
        <NSpace justify="end">
          <NButton quaternary @click="batchGroupShow = false">取消</NButton>
          <NButton type="primary" :disabled="!canWrite" @click="applyBatchGroup">确定</NButton>
        </NSpace>
      </template>
    </NModal>
  </div>
</template>

<style scoped>
.client-parse-tip {
  margin: 0 0 12px;
  padding: 10px 14px;
  border-radius: 2px;
  border: 1px solid var(--n-border-color, #1a1c1a);
  background: rgba(201, 122, 30, 0.08);
      color: var(--n-text-color-2, #6c746d);
  font-size: 13px;
  line-height: 1.6;
}
.layout {
  display: flex;
  gap: 14px;
  align-items: flex-start;
}
.groups {
  width: 190px;
  flex: none;
  padding: 10px 8px;
  border-radius: 2px;
  background: var(--litv-panel);
  border: 1px solid var(--litv-border);
  max-height: calc(100vh - 190px);
  overflow: auto;
  position: sticky;
  top: 0;
}
@media (max-width: 900px) {
  .layout {
    flex-direction: column;
  }
  .groups {
    width: 100%;
    position: static;
    max-height: 180px;
  }
}
.g-title {
  font-size: 12px;
  color: #6c746d;
  padding: 4px 10px 8px;
}
.g-item {
  width: 100%;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 8px 10px;
  border: none;
  border-radius: 2px;
  background: transparent;
  color: #3f4944;
  font-size: 13px;
  cursor: pointer;
  text-align: left;
  font-family: inherit;
}
.g-item:hover {
  background: rgba(23, 107, 85, 0.08);
  color: #d7e6ee;
}
.g-item.active {
  background: rgba(23, 107, 85, 0.16);
  color: #176b55;
  font-weight: 600;
}
.g-name {
  min-width: 0;
}
.g-count {
  font-size: 11.5px;
  color: #6c746d;
  flex: none;
}
.g-item.active .g-count {
  color: #4fb6cd;
}
.g-empty {
  font-size: 12px;
  color: #6c746d;
  padding: 6px 10px;
  margin: 0;
}
.main {
  flex: 1 1 auto;
  min-width: 0;
}
.batch-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding: 9px 12px;
  margin-bottom: 10px;
  border-radius: 2px;
  background: rgba(23, 107, 85, 0.1);
  border: 1px solid rgba(23, 107, 85, 0.28);
}
.batch-bar .count {
  font-size: 12.5px;
  font-weight: 600;
  color: #176b55;
}
.batch-bar .spacer {
  flex: 1 1 auto;
}
.table-wrap {
  padding: 6px 6px 2px;
  overflow-x: auto;
}
:deep(.name-cell) {
  display: flex;
  flex-direction: column;
  gap: 1px;
  min-width: 0;
}
:deep(.name-cell .nm) {
  color: #1a1c1a;
  font-weight: 500;
}
:deep(.name-cell .tid) {
  color: #6c746d;
  font-size: 11px;
}
</style>
