<script setup lang="ts">
import { computed, onMounted } from 'vue'
import { NButton } from 'naive-ui'
import { useRouter } from 'vue-router'
import PageHeader from '@/components/PageHeader.vue'
import StatCard from '@/components/StatCard.vue'
import StateBlock from '@/components/StateBlock.vue'
import Icon from '@/components/Icon.vue'
import type { IconName } from '@/components/icons'
import { useAsyncData } from '@/composables/useAsyncData'
import * as systemApi from '@/api/modules/system'
import * as sourcesApi from '@/api/modules/sources'
import * as devicesApi from '@/api/modules/devices'
import * as channelsApi from '@/api/modules/channels'
import type { Device, Source, SystemInfo } from '@/api/types'
import { fmtCount, fmtDuration, timeAgo, toMillis } from '@/utils/format'
import { derivedSourceStatus, sourceError } from '@/utils/sourceStatus'
import { toErrorMessage } from '@/api/errors'
import { session } from '@/session'
import { isEdge as isEdgeDeployment } from '@/deploy'

const router = useRouter()
const isEdge = isEdgeDeployment()

interface DashData {
  info: SystemInfo | null
  devices: Device[]
  sources: Source[]
  channelTotal: number | null
  /** 各块是否真的拿到了数据：false = 请求失败（未知），不是「0」 */
  ok: { info: boolean; devices: boolean; sources: boolean; channels: boolean }
  /** 部分失败的区块名（用于顶部提示，不把未知显示成绿色正常） */
  failed: string[]
}

const failedParts = computed(() => data.value?.failed ?? [])

const { data, loading, error, refreshError, run } = useAsyncData<DashData>(async (signal) => {
  const [info, devices, sources, channels] = await Promise.allSettled([
    systemApi.fetchSystemInfo({ signal }),
    devicesApi.listDevices({ signal }),
    sourcesApi.listSources({ signal }),
    channelsApi.listChannels({ page: 1, size: 1 }, { signal }),
  ])
  const results = [
    ['服务信息', info],
    ['终端设备', devices],
    ['直播源', sources],
    ['频道统计', channels],
  ] as const
  const failed = results.filter(([, r]) => r.status === 'rejected').map(([label]) => label)
  // 全部失败：按首屏错误处理（显示错误块 + 重试），而不是画一套全 0 的假健康面板
  if (failed.length === results.length) {
    const first = results[0][1] as PromiseRejectedResult
    throw new Error(`概览数据全部加载失败：${toErrorMessage(first.reason)}`)
  }
  return {
    info: info.status === 'fulfilled' ? info.value : null,
    devices: devices.status === 'fulfilled' ? devices.value : [],
    sources: sources.status === 'fulfilled' ? sources.value : [],
    channelTotal: channels.status === 'fulfilled' ? channels.value.total : null,
    ok: {
      info: info.status === 'fulfilled',
      devices: devices.status === 'fulfilled',
      sources: sources.status === 'fulfilled',
      channels: channels.status === 'fulfilled',
    },
    failed,
  }
})

const info = computed(() => data.value?.info ?? null)
const devices = computed(() => data.value?.devices ?? [])
const sources = computed(() => data.value?.sources ?? [])
const ok = computed(() => data.value?.ok ?? { info: false, devices: false, sources: false, channels: false })

/** undefined = 数据源失败，界面显示「—」而不是 0 / 全绿 */
const onlineDevices = computed<number | undefined>(() => {
  if (typeof info.value?.devices_online === 'number') return info.value.devices_online
  return ok.value.devices ? devices.value.filter((d) => d.online).length : undefined
})
const channelTotal = computed<number | undefined>(() => {
  if (typeof info.value?.channels_total === 'number') return info.value.channels_total
  return data.value?.channelTotal ?? undefined
})
const infoAvailable = computed(() => ok.value.info && info.value !== null)
const playsToday = computed(() => info.value?.plays_today)
const activeStreams = computed(() => (infoAvailable.value ? info.value?.active_streams : undefined))

/**
 * 失效源计数：`info.sources_failed` 优先（服务端聚合），
 * 没有就按与源管理页**同一套**推导（`utils/sourceStatus.ts`）从列表里数。
 */
const failedSources = computed<number | undefined>(() => {
  if (typeof info.value?.sources_failed === 'number') return info.value.sources_failed
  if (!ok.value.sources) return undefined
  return sources.value.filter((s) => derivedSourceStatus(s) === 'error').length
})
const pendingDevices = computed(() => devices.value.filter((d) => d.status === 'pending').length)

const hour = new Date().getHours()
const greet = hour < 5 ? '夜深了' : hour < 11 ? '早上好' : hour < 13 ? '中午好' : hour < 18 ? '下午好' : '晚上好'
const userName = computed(() => session.me?.username ?? '管理员')
const pageTitle = computed(() => `${greet}，${userName.value}`)
const dateLine = computed(() => {
  const d = new Date()
  const week = ['星期日', '星期一', '星期二', '星期三', '星期四', '星期五', '星期六'][d.getDay()]
  return `${d.getFullYear()} 年 ${d.getMonth() + 1} 月 ${d.getDate()} 日 · ${week}`
})

const healthState = computed<'ok' | 'warn' | 'alert'>(() => {
  if (!data.value) return 'alert'
  if (failedParts.value.length > 0) return 'warn'
  if ((failedSources.value ?? 0) > 0 || pendingDevices.value > 0) return 'warn'
  return 'ok'
})
const healthWord = computed(() =>
  healthState.value === 'ok' ? '家里一切正常' : healthState.value === 'warn' ? '有几件小事要处理' : '数据还没齐',
)

const heroKicker = computed(() => {
  if (!infoAvailable.value) return '实时状态暂缺'
  const n = activeStreams.value ?? 0
  if (n > 0) return `正在播出 · ${n} 路并发流`
  if ((onlineDevices.value ?? 0) > 0) return `${onlineDevices.value} 台设备在线`
  return '此刻没有直播'
})
const heroTitle = computed(() => {
  if (!infoAvailable.value) return '暂时看不清直播状态'
  const n = activeStreams.value ?? 0
  if (n > 0) return `${n} 路直播正在播放`
  if ((onlineDevices.value ?? 0) > 0) return `${onlineDevices.value} 台电视在线`
  return '电视现在很安静'
})
const heroDesc = computed(() => {
  if (!infoAvailable.value) return '服务信息没有加载出来，其余区块仍在正常工作。稍后刷新一次即可。'
  const n = activeStreams.value ?? 0
  if (n > 0) return `共 ${channelTotal.value ?? '—'} 个频道待命，客厅的电视应该正在放节目。`
  if ((onlineDevices.value ?? 0) > 0) return `终端在线，但此刻没有直播流。共 ${channelTotal.value ?? '—'} 个频道，可以去直播预览挑一个。`
  return '还没有终端起播。可以先去直播预览看看频道，或在电视上打开 LITV。'
})

interface AlertItem {
  key: string
  tone: 'warning' | 'danger' | 'info'
  icon: IconName
  title: string
  desc: string
  action: string
  routeName: string
}
const alerts = computed<AlertItem[]>(() => {
  const list: AlertItem[] = []
  if (failedParts.value.length > 0) {
    list.push({
      key: 'partial',
      tone: 'warning',
      icon: 'warning',
      title: '部分概览数据没加载出来',
      desc: `${failedParts.value.join('、')}暂缺，对应指标显示为「—」。`,
      action: '重试',
      routeName: '',
    })
  }
  if ((failedSources.value ?? 0) > 0) {
    list.push({
      key: 'sources',
      tone: 'warning',
      icon: 'sources',
      title: `${failedSources.value} 个源拉取失败`,
      desc: '有源最近一次拉取没有成功，去源管理看看原因并重试。',
      action: '去看看',
      routeName: 'sources',
    })
  }
  if (pendingDevices.value > 0) {
    list.push({
      key: 'devices',
      tone: 'info',
      icon: 'devices',
      title: `${pendingDevices.value} 台新电视等待批准`,
      desc: '批准后终端才能拉取节目单并开始播放。',
      action: '批准',
      routeName: 'devices',
    })
  }
  return list
})

const dateCard = computed(() => {
  const d = new Date()
  return {
    day: String(d.getDate()).padStart(2, '0'),
    month: `${d.getMonth() + 1} 月`,
    weekday: ['星期日', '星期一', '星期二', '星期三', '星期四', '星期五', '星期六'][d.getDay()],
  }
})

interface Activity {
  key: string
  /** 服务端是 Unix 秒；mock 是 ISO 字符串。排序统一走 toMillis() */
  time?: string | number | null
  title: string
  desc: string
  tone: 'primary' | 'success' | 'warning' | 'danger' | 'neutral'
  icon: 'sources' | 'devices' | 'channels' | 'epg'
}

/** 最近活动：没有专门的接口，就用源拉取时间 + 设备心跳合成一条时间线 */
const activities = computed<Activity[]>(() => {
  const list: Activity[] = []
  for (const s of sources.value) {
    if (!s.last_fetch_at) continue
    const st = derivedSourceStatus(s)
    list.push({
      key: `src-${s.id}`,
      time: s.last_fetch_at,
      title: `源「${s.name}」拉取完成`,
      desc: st === 'error' ? sourceError(s) || '拉取失败，详见源管理页' : `解析出 ${s.channel_count ?? 0} 个频道`,
      tone: st === 'error' ? 'danger' : 'success',
      icon: 'sources',
    })
  }
  for (const d of devices.value) {
    if (!d.last_heartbeat_at) continue
    list.push({
      key: `dev-${d.id}`,
      time: d.last_heartbeat_at,
      title: `${d.name} ${d.online ? '在线心跳' : '最后一次心跳'}`,
      desc: `${d.platform}${d.model ? ` · ${d.model}` : ''}${d.ip ? ` · ${d.ip}` : ''}`,
      tone: d.online ? 'primary' : 'neutral',
      icon: 'devices',
    })
  }
  return list.sort((a, b) => toMillis(b.time) - toMillis(a.time)).slice(0, 8)
})

function onAlert(item: AlertItem): void {
  if (item.key === 'partial') {
    void run(true)
    return
  }
  if (item.routeName) void router.push({ name: item.routeName })
}

onMounted(() => void run())
</script>

<template>
  <div class="dashboard">
    <PageHeader :title="pageTitle" :subtitle="`${dateLine} · ${healthWord}`">
      <template #actions>
        <NButton size="small" secondary :loading="loading" @click="data ? run(true) : run()">
          <template #icon><Icon name="refresh" :size="15" /></template>
          刷新
        </NButton>
        <NButton size="small" type="primary" @click="router.push({ name: 'sources' })">
          <template #icon><Icon name="plus" :size="15" /></template>
          导入源
        </NButton>
      </template>
    </PageHeader>

    <StateBlock
      :loading="loading && !data"
      :error="error"
      :stale-error="refreshError"
      :min-height="320"
      @retry="run()"
    >
      <div v-if="failedParts.length > 0" class="partial-note" role="status">
        <Icon name="warning" :size="15" />
        <span>部分数据暂未加载出来（{{ failedParts.join('、') }}），对应指标显示为「—」而不是 0；其余数据正常。</span>
        <NButton size="tiny" secondary :loading="loading" @click="run(true)">重试</NButton>
      </div>

      <section class="hero-grid" aria-label="直播状态与待处理事项">
        <article class="live-card">
          <div class="live-copy">
            <p class="live-kicker">
              <span class="live-dot" aria-hidden="true" />
              {{ heroKicker }}
            </p>
            <h2>{{ heroTitle }}</h2>
            <p class="live-desc">{{ heroDesc }}</p>
          </div>

          <div class="signal-bars" aria-hidden="true">
            <span v-for="n in 36" :key="n" :style="{ '--n': n }" />
          </div>

          <div class="live-foot">
            <div class="live-facts">
              <span>今日已起播 {{ playsToday === undefined ? '—' : fmtCount(playsToday) }} 次</span>
              <span>在线 {{ onlineDevices === undefined ? '—' : onlineDevices }} / {{ devices.length }} 台</span>
            </div>
            <div class="live-actions">
              <button type="button" class="ghost-pill" @click="router.push({ name: 'live' })">看看直播</button>
              <button type="button" class="ghost-pill" @click="router.push({ name: 'devices' })">终端</button>
            </div>
          </div>
        </article>

        <div class="side-stack">
          <article v-for="a in alerts" :key="a.key" class="alert-card" :class="`is-${a.tone}`">
            <span class="alert-icon" aria-hidden="true"><Icon :name="a.icon" :size="20" /></span>
            <div class="alert-body">
              <p class="alert-title">{{ a.title }}</p>
              <p class="alert-desc">{{ a.desc }}</p>
            </div>
            <button type="button" class="text-link" @click="onAlert(a)">{{ a.action }}</button>
          </article>

          <article v-if="alerts.length === 0" class="alert-card is-ok">
            <span class="alert-icon" aria-hidden="true"><Icon name="play" :size="20" /></span>
            <div class="alert-body">
              <p class="alert-title">没有需要处理的事</p>
              <p class="alert-desc">服务端、源拉取与终端心跳都在正常工作。</p>
            </div>
          </article>

          <article v-if="alerts.length < 2" class="date-card">
            <div class="date-num" aria-hidden="true">{{ dateCard.day }}</div>
            <div class="date-meta">
              <p class="date-main">{{ dateCard.month }} · {{ dateCard.weekday }}</p>
              <p class="date-sub">
                共 {{ ok.devices ? devices.length : '—' }} 台设备已绑定，{{ channelTotal === undefined ? '—' : channelTotal }} 个频道待命。
              </p>
            </div>
          </article>
        </div>
      </section>

      <div class="grid">
        <StatCard
          label="在线终端"
          :value="onlineDevices === undefined ? '—' : fmtCount(onlineDevices)"
          unit="台"
          icon="devices"
          tone="primary"
          :hint="
            !ok.devices && !infoAvailable
              ? '终端数据暂缺（加载失败），可稍后重试'
              : `共 ${devices.length} 台已绑定${pendingDevices ? `，${pendingDevices} 台待批准` : ''}`
          "
        />
        <StatCard
          label="频道总数"
          :value="channelTotal === undefined ? '—' : fmtCount(channelTotal)"
          unit="个"
          icon="channels"
          tone="success"
          :hint="channelTotal === undefined ? '频道统计暂缺（加载失败）' : '含所有分组，已禁用的也计算在内'"
        />
        <StatCard
          label="今日起播次数"
          :value="playsToday === undefined ? '—' : fmtCount(playsToday)"
          unit="次"
          icon="play"
          tone="neutral"
          :hint="
            playsToday !== undefined
              ? '今天所有终端切台/起播的累计次数'
              : !infoAvailable
                ? '服务信息暂缺（加载失败），暂时确认不了该统计'
                : '服务端暂未提供该统计（见下方说明）'
          "
        />
        <StatCard
          label="失效源"
          :value="failedSources === undefined ? '—' : fmtCount(failedSources)"
          unit="个"
          icon="warning"
          :tone="failedSources === undefined ? 'neutral' : failedSources > 0 ? 'danger' : 'success'"
          :hint="
            failedSources === undefined
              ? '源状态暂缺（加载失败）'
              : failedSources > 0
                ? '这些源最近一次拉取失败，去源管理看看'
                : '所有源最近一次拉取都正常'
          "
        />
      </div>

      <div class="panels">
        <section class="panel">
          <div class="panel-head">
            <h2>最近活动</h2>
            <button v-if="!isEdge" type="button" class="text-link" @click="router.push({ name: 'logs' })">全部</button>
          </div>
          <StateBlock
            :empty="activities.length === 0"
            empty-title="还没有活动记录"
            empty-hint="导入一个源、或绑一台电视，这里就会有动静了"
            :min-height="200"
          >
            <ul class="timeline">
              <li v-for="a in activities" :key="a.key">
                <span class="act-icon" :class="`tone-${a.tone}`">
                  <Icon :name="a.icon" :size="16" />
                </span>
                <div class="act-body">
                  <p class="act-title">{{ a.title }}</p>
                  <p class="act-desc">{{ a.desc }}</p>
                </div>
                <span class="act-time">{{ a.time && a.time !== '0' ? timeAgo(a.time) : '—' }}</span>
              </li>
            </ul>
          </StateBlock>
        </section>

        <section class="panel">
          <div class="panel-head">
            <h2>服务状态</h2>
            <button v-if="!isEdge" type="button" class="text-link" @click="router.push({ name: 'settings' })">详情</button>
          </div>
          <dl class="kv">
            <div><dt>运行时长</dt><dd>{{ infoAvailable ? fmtDuration(info?.uptime_seconds) : '—' }}</dd></div>
            <div>
              <dt>当前并发流</dt>
              <dd>{{ infoAvailable && info?.active_streams != null ? `${info.active_streams} 路` : '—' }}</dd>
            </div>
            <div><dt>系统架构</dt><dd class="mono">{{ infoAvailable ? (info?.arch ?? '—') : '—' }}</dd></div>
            <div><dt>源数量</dt><dd>{{ ok.sources ? `${sources.length} 个` : '—' }}</dd></div>
          </dl>

          <div class="quick">
            <NButton size="small" secondary @click="router.push({ name: 'sources' })">
              <template #icon><Icon name="plus" :size="14" /></template>
              导入源
            </NButton>
            <NButton size="small" secondary @click="router.push({ name: 'channels' })">
              <template #icon><Icon name="channels" :size="14" /></template>
              排频道
            </NButton>
            <NButton size="small" secondary @click="router.push({ name: 'devices' })">
              <template #icon><Icon name="key" :size="14" /></template>
              绑电视
            </NButton>
          </div>

          <p v-if="playsToday === undefined && infoAvailable" class="note">
            <Icon name="warning" :size="14" />
            <span>
              「今日起播次数」需要服务端在
              <code class="mono">GET /api/v1/system/info</code> 里带上
              <code class="mono">plays_today</code>，目前没拿到，所以显示 “—”。
            </span>
          </p>
          <p v-if="info?.version" class="version-note">LITV {{ info.version }}</p>
        </section>
      </div>
    </StateBlock>
  </div>
</template>

<style scoped>
.dashboard {
  display: flex;
  flex-direction: column;
}

.partial-note {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 14px;
  padding: 10px 14px;
  border-radius: 14px;
  background: var(--litv-warning-soft);
  border: 1px solid rgba(201, 122, 30, 0.2);
  color: #9a5a12;
  font-size: 13px;
  line-height: 1.55;
}
.partial-note span {
  flex: 1 1 auto;
}

/* ---------- 头版：正在播放 + 待办 ---------- */
.hero-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.62fr) minmax(280px, 1fr);
  gap: 16px;
  margin-bottom: 16px;
  align-items: stretch;
}
.live-card {
  position: relative;
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  min-height: 252px;
  padding: 26px 28px 22px;
  border-radius: 22px;
  overflow: hidden;
  color: #ffffff;
  background:
    radial-gradient(520px 320px at 88% 0%, rgba(255, 255, 255, 0.13), transparent 64%),
    linear-gradient(135deg, #176b55 0%, #115343 62%, #0d4637 100%);
  box-shadow: 0 20px 40px -26px rgba(15, 72, 57, 0.75);
}
.live-card::before,
.live-card::after {
  content: '';
  position: absolute;
  border-radius: 50%;
  border: 1px solid rgba(255, 255, 255, 0.1);
  pointer-events: none;
}
.live-card::before {
  width: 330px;
  height: 330px;
  right: -70px;
  top: -150px;
}
.live-card::after {
  width: 210px;
  height: 210px;
  right: -12px;
  top: -92px;
}
.live-copy {
  position: relative;
  z-index: 1;
  max-width: 560px;
}
.live-kicker {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  margin: 0;
  font-size: 12.5px;
  font-weight: 550;
  color: rgba(240, 250, 245, 0.82);
}
.live-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: #d7efe3;
  animation: litv-blink 2.4s ease-in-out infinite;
}
.live-card h2 {
  margin: 14px 0 0;
  font-size: clamp(28px, 3.1vw, 38px);
  font-weight: 700;
  line-height: 1.18;
  letter-spacing: -0.028em;
  color: #ffffff;
}
.live-desc {
  margin: 12px 0 0;
  max-width: 480px;
  font-size: 13.5px;
  line-height: 1.7;
  color: rgba(236, 248, 242, 0.78);
}
.signal-bars {
  position: relative;
  z-index: 1;
  display: flex;
  align-items: flex-end;
  gap: 5px;
  height: 42px;
  margin: 18px 0 14px;
  max-width: 380px;
  opacity: 0.72;
}
.signal-bars span {
  flex: 1 1 0;
  height: 100%;
  border-radius: 3px;
  background: linear-gradient(180deg, rgba(216, 249, 231, 0.9), rgba(216, 249, 231, 0.28));
  transform-origin: bottom;
  animation: litv-bar 2.8s ease-in-out infinite;
  animation-delay: calc(var(--n) * -90ms);
}
.live-foot {
  position: relative;
  z-index: 1;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  margin-top: 6px;
}
.live-facts {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 16px;
  font-size: 12.5px;
  color: rgba(236, 248, 242, 0.78);
}
.live-actions {
  display: flex;
  gap: 8px;
}
.ghost-pill {
  padding: 8px 15px;
  border: 1px solid rgba(255, 255, 255, 0.28);
  border-radius: 999px;
  background: rgba(255, 255, 255, 0.1);
  color: #ffffff;
  font-size: 12.5px;
  font-weight: 600;
  cursor: pointer;
  transition:
    background-color 150ms var(--litv-ease),
    transform 150ms var(--litv-ease);
}
.ghost-pill:hover {
  background: rgba(255, 255, 255, 0.2);
  transform: translateY(-1px);
}

.side-stack {
  display: flex;
  flex-direction: column;
  gap: 14px;
  min-width: 0;
}
.alert-card,
.date-card {
  display: flex;
  align-items: center;
  gap: 14px;
  padding: 18px 20px;
  border-radius: 18px;
  background: var(--litv-panel);
  border: 1px solid var(--litv-border);
  box-shadow: var(--litv-shadow-sm);
}
.alert-card {
  flex: 1 1 0;
  min-height: 78px;
  animation: litv-rise 420ms var(--litv-ease) both;
}
.alert-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 42px;
  height: 42px;
  flex: none;
  border-radius: 13px;
  background: var(--litv-warning-soft);
  color: #9a5a12;
}
.is-info .alert-icon {
  background: var(--litv-info-soft);
  color: var(--litv-info);
}
.is-danger .alert-icon {
  background: var(--litv-danger-soft);
  color: var(--litv-danger);
}
.is-ok .alert-icon {
  background: var(--litv-success-soft);
  color: var(--litv-success);
}
.alert-body {
  flex: 1 1 auto;
  min-width: 0;
}
.alert-title {
  margin: 0;
  font-size: 14px;
  font-weight: 650;
  line-height: 1.45;
  color: var(--litv-text);
}
.alert-desc {
  margin: 4px 0 0;
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--litv-muted);
}
.text-link {
  flex: none;
  padding: 6px 8px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: var(--litv-brand);
  font-size: 12.5px;
  font-weight: 600;
  cursor: pointer;
  transition: background-color 150ms var(--litv-ease);
}
.text-link:hover {
  background: var(--litv-brand-soft);
}

.date-card {
  align-items: center;
  background: linear-gradient(180deg, #ffffff 0%, #f7f9f7 100%);
}
.date-num {
  font-size: 34px;
  font-weight: 750;
  line-height: 1;
  letter-spacing: -0.03em;
  color: var(--litv-brand);
  font-variant-numeric: tabular-nums;
}
.date-meta {
  min-width: 0;
}
.date-main {
  margin: 0;
  font-size: 13.5px;
  font-weight: 600;
  color: var(--litv-text);
}
.date-sub {
  margin: 3px 0 0;
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--litv-muted);
}

/* ---------- 4 指标 ---------- */
.grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 16px;
  margin-bottom: 16px;
}

/* ---------- 最近活动 / 服务状态 ---------- */
.panels {
  display: grid;
  grid-template-columns: minmax(0, 1.55fr) minmax(280px, 1fr);
  gap: 16px;
  align-items: start;
}
.panel {
  padding: 20px 22px 18px;
  border-radius: 20px;
  background: var(--litv-panel);
  border: 1px solid var(--litv-border);
  box-shadow: var(--litv-shadow-sm);
  min-width: 0;
}
.panel-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 8px;
}
.panel-head h2 {
  margin: 0;
  font-size: 17px;
  font-weight: 650;
  letter-spacing: -0.015em;
  color: var(--litv-text);
}

.timeline {
  list-style: none;
  margin: 0;
  padding: 0;
}
.timeline li {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 12px 0;
  border-bottom: 1px solid var(--litv-border);
}
.timeline li:last-child {
  border-bottom: 0;
  padding-bottom: 2px;
}
.act-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 34px;
  height: 34px;
  flex: none;
  border-radius: 11px;
  background: var(--litv-brand-soft);
  color: var(--litv-brand);
}
.act-icon.tone-success {
  background: var(--litv-success-soft);
  color: var(--litv-success);
}
.act-icon.tone-danger {
  background: var(--litv-danger-soft);
  color: var(--litv-danger);
}
.act-icon.tone-warning {
  background: var(--litv-warning-soft);
  color: #9a5a12;
}
.act-icon.tone-neutral {
  background: #eef3ef;
  color: #6c746d;
}
.act-body {
  flex: 1 1 auto;
  min-width: 0;
}
.act-title {
  margin: 0;
  font-size: 13.5px;
  font-weight: 600;
  line-height: 1.45;
  color: var(--litv-text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.act-desc {
  margin: 2px 0 0;
  font-size: 12.5px;
  line-height: 1.5;
  color: var(--litv-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.act-time {
  flex: none;
  font-size: 12px;
  color: var(--litv-muted);
  white-space: nowrap;
}

.kv {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
  margin: 8px 0 16px;
}
.kv > div {
  padding: 12px 14px;
  border-radius: 14px;
  background: var(--litv-panel-2);
  border: 1px solid transparent;
}
.kv dt {
  font-size: 12px;
  color: var(--litv-muted);
}
.kv dd {
  margin: 4px 0 0;
  font-size: 15px;
  font-weight: 650;
  color: var(--litv-text);
  line-height: 1.4;
  word-break: break-word;
}
.quick {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
.note {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  margin: 14px 0 0;
  padding: 10px 12px;
  border-radius: 12px;
  background: var(--litv-warning-soft);
  color: #9a5a12;
  font-size: 12px;
  line-height: 1.6;
}
.version-note {
  margin: 12px 0 0;
  font-size: 12px;
  color: var(--litv-muted);
}

@media (max-width: 1040px) {
  .hero-grid,
  .panels {
    grid-template-columns: minmax(0, 1fr);
  }
  .side-stack {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
  .grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
@media (max-width: 640px) {
  .live-card {
    padding: 22px 20px 18px;
    border-radius: 20px;
  }
  .grid,
  .side-stack {
    grid-template-columns: minmax(0, 1fr);
  }
  .panel {
    padding: 18px 16px 14px;
  }
  .act-time {
    display: none;
  }
}
</style>
