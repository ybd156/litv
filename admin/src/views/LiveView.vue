<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import type HlsType from 'hls.js'
import { NInput, NSpin, NTag, useMessage } from 'naive-ui'
import { channelsApi, playApi } from '@/api'
import PageHeader from '@/components/PageHeader.vue'
import StateBlock from '@/components/StateBlock.vue'

/**
 * Web 端直接看：浏览器里直接播直播，不用装 App。
 *
 * 技术约束（很重要）：
 *   浏览器**播不了裸 MPEG-TS**，只认 HLS（m3u8）或 MP4。
 *   所以这个页面拿到的地址一定是 HLS：
 *     - 上游本来就是 m3u8 → 直接代理
 *     - 上游是裸 TS → 服务端用 ffmpeg 转封装成 HLS（只转封装不转码）
 *   服务端没配 ffmpeg 时，裸 TS 频道会明确报错而不是黑屏。
 */

interface Channel {
  id: number
  name: string
  group: string
  logo: string
  stream_count: number
}

const message = useMessage()

const PAGE_SIZE = 80
const MAX_NETWORK_RETRIES = 3
const MAX_MEDIA_RETRIES = 2

const channels = ref<Channel[]>([])
/** 频道没拉全时的提示文案；空串表示覆盖完整。 */
const coverageWarning = ref("")
const keyword = ref('')
const loading = ref(true)
/** 频道列表本身的加载错误（和 playError 分开：一个是「列表没拉到」，一个是「这个台放不出来」） */
const listError = ref('')
const playing = ref<Channel | null>(null)
const playError = ref('')
const buffering = ref(false)
const muted = ref(true)
const fullscreen = ref(false)

const videoEl = ref<HTMLVideoElement | null>(null)
const stageEl = ref<HTMLElement | null>(null)
const hls = shallowRef<HlsType | null>(null)

// B05：播放请求的代号。每点一次台就 +1，响应回来时对不上号就丢弃。
// 用一个普通变量而不是 ref：它只用于判定"这份响应是否还有效"，不需要响应式。
let playGeneration = 0
let retryTimer: ReturnType<typeof setTimeout> | null = null

const filtered = computed(() => {
  const k = keyword.value.trim().toLowerCase()
  if (!k) return channels.value
  return channels.value.filter(
    (c) => c.name.toLowerCase().includes(k) || c.group.toLowerCase().includes(k),
  )
})

/** 列表分页渲染：避免一次把几千个频道按钮全部挂进 DOM 拖慢首帧与滚动 */
const channelLimit = ref(PAGE_SIZE)
const displayed = computed(() => filtered.value.slice(0, channelLimit.value))
const hiddenChannelCount = computed(() => Math.max(0, filtered.value.length - displayed.value.length))

const grouped = computed(() => {
  const m = new Map<string, Channel[]>()
  for (const c of displayed.value) {
    const g = c.group || '未分组'
    if (!m.has(g)) m.set(g, [])
    m.get(g)!.push(c)
  }
  return [...m.entries()]
})

function showMoreChannels() {
  channelLimit.value += PAGE_SIZE
}

watch(keyword, () => {
  channelLimit.value = PAGE_SIZE
})

async function loadChannels() {
  loading.value = true
  listError.value = ''
  try {
    // silent：错误由 StateBlock 在页内显示（带「重试」按钮），
    // 再来一条全局红条就是双份报错。
    //
    // ★ 分页拉全量。以前固定 limit=500 且忽略 total：导入 501 个频道后，
    //   第 501 个在预览里根本不存在，搜索也搜不到。
    const PAGE = 500
    const all: Channel[] = []
    let offset = 0
    let total = 0
    // 上限只是防止服务端 total 异常时死循环，正常不会触发
    for (let guard = 0; guard < 40; guard++) {
      // 走 api 模块（门禁禁止在视图里直接 request）。
      // 字段在这里显式映射：接口类型里 logo / stream_count 是可选的，
      // 而本页模板把它们当必有值用。
      const r = await channelsApi.listChannelWindow({
        limit: PAGE,
        offset,
        enabled: true,
      })
      total = r.total ?? 0
      const items = r.items ?? []
      for (const it of items) {
        all.push({
          id: it.id,
          name: it.name,
          group: it.group,
          logo: it.logo ?? '',
          stream_count: it.stream_count ?? 0,
        })
      }
      if (items.length === 0 || all.length >= total) break
      offset += items.length
    }
    channels.value = all
    // 覆盖口径要说清楚：真没拉全时不能假装是全量
    coverageWarning.value = all.length < total ? `仅加载了 ${all.length}/${total} 个频道` : ''
  } catch (e) {
    listError.value = e instanceof Error ? e.message : '加载频道失败'
  } finally {
    loading.value = false
  }
}

function clearRetryTimer() {
  if (retryTimer !== null) {
    clearTimeout(retryTimer)
    retryTimer = null
  }
}

function destroyPlayer() {
  clearRetryTimer()
  if (hls.value) {
    hls.value.destroy()
    hls.value = null
  }
  if (videoEl.value) {
    videoEl.value.removeAttribute('src')
    videoEl.value.load()
  }
}

async function play(ch: Channel) {
  // B05：请求序列保护。
  //
  // 连续点 A、B 时，A 的响应可能比 B 晚到（服务端要拉上游清单），
  // 后到的旧响应会把新选的频道覆盖掉——用户看到的是"点 B 却放了 A"。
  // 每发起一次播放就递增 generation，回来时对不上号就直接丢弃。
  const gen = ++playGeneration
  playing.value = ch
  playError.value = ''
  buffering.value = true
  destroyPlayer()

  try {
    const info = await playApi.webPlay(ch.id)
    // 回来时已经切到别的台了：这份响应作废，绝不能碰播放器。
    if (gen !== playGeneration) return
    // hls.js 按需加载：只有真正点播时才下载播放器内核，首屏不再背着整包 hls.js
    const { default: Hls } = await import('hls.js')
    if (gen !== playGeneration) return
    const el = videoEl.value
    if (!el) return

    if (Hls.isSupported()) {
      let networkRetries = 0
      let mediaRetries = 0
      const h = new Hls({
        // 直播低延迟优先：只保留很短的回看缓冲
        liveDurationInfinity: true,
        backBufferLength: 10,
        maxBufferLength: 6,
        lowLatencyMode: true,
      })
      const fail = (msg: string) => {
        if (gen !== playGeneration) return
        clearRetryTimer()
        playError.value = msg
        buffering.value = false
        if (hls.value === h) hls.value = null
        h.destroy()
      }
      h.on(Hls.Events.ERROR, (_evt, data) => {
        if (!data.fatal) return
        // 已经切台了：这个实例的报错不该影响当前画面
        if (gen !== playGeneration) {
          h.destroy()
          return
        }
        switch (data.type) {
          case Hls.ErrorTypes.NETWORK_ERROR: {
            if (networkRetries >= MAX_NETWORK_RETRIES) {
              fail(`播放失败：网络错误重试 ${MAX_NETWORK_RETRIES} 次后仍未恢复（${data.details}），请检查源地址或稍后重试。`)
              return
            }
            networkRetries += 1
            const delay = 1000 * 2 ** (networkRetries - 1)
            playError.value = `网络波动，${Math.round(delay / 1000)} 秒后重试（${networkRetries}/${MAX_NETWORK_RETRIES}）…`
            buffering.value = true
            clearRetryTimer()
            retryTimer = setTimeout(() => {
              retryTimer = null
              if (gen !== playGeneration || hls.value !== h) return
              playError.value = ''
              try {
                h.startLoad()
              } catch {
                fail('播放失败：无法重新连接直播流')
              }
            }, delay)
            return
          }
          case Hls.ErrorTypes.MEDIA_ERROR:
            if (mediaRetries >= MAX_MEDIA_RETRIES) {
              fail(`播放失败：解码错误重试 ${MAX_MEDIA_RETRIES} 次后仍未恢复（${data.details}）`)
              return
            }
            mediaRetries += 1
            h.recoverMediaError()
            return
          default:
            fail(`播放失败：${data.details}`)
        }
      })
      h.on(Hls.Events.MANIFEST_PARSED, () => {
        if (gen !== playGeneration) return
        el.play().catch(() => {
          /* 浏览器可能要求先点一下，忽略 */
        })
      })
      h.loadSource(info.url)
      h.attachMedia(el)
      hls.value = h
    } else if (el.canPlayType('application/vnd.apple.mpegurl')) {
      el.src = info.url
      el.play().catch(() => {})
    } else {
      playError.value = '这个浏览器不支持 HLS 播放'
      buffering.value = false
    }
  } catch (e) {
    // 失败也可能是过期的：别让旧请求的错误覆盖新台的状态
    if (gen !== playGeneration) return
    playError.value = e instanceof Error ? e.message : '获取播放地址失败'
    buffering.value = false
  }
}

function toggleMute() {
  const el = videoEl.value
  if (!el) return
  muted.value = !muted.value
  el.muted = muted.value
}

async function toggleFullscreen() {
  const el = stageEl.value
  if (!el) return
  try {
    if (document.fullscreenElement !== el) {
      await el.requestFullscreen()
    } else {
      await document.exitFullscreen()
    }
  } catch {
    message.warning('这个浏览器不支持全屏')
  } finally {
    // 以浏览器实际状态为准（用户按 Esc 退出全屏时也要同步按钮图标）
    syncFullscreen()
  }
}

/** 全屏状态由 fullscreenchange 事件驱动：Esc / 浏览器手势退出也能同步图标 */
function syncFullscreen() {
  fullscreen.value = document.fullscreenElement === stageEl.value
}

watch(playing, () => {
  buffering.value = true
})

onMounted(() => {
  void loadChannels()
  document.addEventListener('fullscreenchange', syncFullscreen)
})
onBeforeUnmount(() => {
  playGeneration += 1
  document.removeEventListener('fullscreenchange', syncFullscreen)
  destroyPlayer()
})
</script>

<template>
  <div class="live">
    <PageHeader title="直播预览" desc="在浏览器里直接看，不用装 App。裸 TS 源会由服务端自动转封装成 HLS。">
      <template #extra>
        <NInput v-model:value="keyword" placeholder="搜频道 / 分组" clearable aria-label="搜索频道或分组" style="width: 220px" />
      </template>
    </PageHeader>

    <div class="body">
      <!-- 左：频道 -->
      <aside class="channels">
        <!--
          三态统一：以前外面套了一层 NSpin、里面又放了个 StateBlock 却传错 prop
          （StateBlock 认的是 emptyTitle/emptyHint，不是 title/desc）——
          结果加载时是「转圈 + 转圈」，空的时候什么都没有。
        -->
        <StateBlock
          :loading="loading && channels.length === 0"
          :error="listError"
          :empty="!loading && channels.length === 0"
          empty-title="还没有频道"
          empty-hint="先去「源管理」导入一条 M3U / TXT 源，点「立即刷新」，频道会自动出现在这里。"
          error-hint="确认 LITV 服务在运行；如果刚改过网关配置，刷新页面再试。"
          loading-text="正在加载频道列表…"
          :min-height="160"
          @retry="loadChannels"
        >
          <div v-if="coverageWarning" class="coverage-warn">
            {{ coverageWarning }}（服务端分页上限），其余频道请到「频道管理」里操作。
          </div>

          <div class="list-summary">
            <span>{{ keyword.trim() ? `匹配 ${filtered.length} 个` : `共 ${filtered.length} 个频道` }}</span>
            <span v-if="hiddenChannelCount > 0" class="shown">已显示 {{ displayed.length }}</span>
          </div>

          <div v-if="filtered.length === 0" class="no-match">
            <p>没有匹配「{{ keyword.trim() }}」的频道</p>
            <button type="button" class="link-btn" @click="keyword = ''">清空搜索</button>
          </div>

          <template v-else>
            <div v-for="[group, list] in grouped" :key="group" class="group">
              <div class="group-title">
                {{ group }}
                <NTag size="small" :bordered="false">{{ list.length }}</NTag>
              </div>
              <button
                v-for="ch in list"
                :key="ch.id"
                type="button"
                class="ch"
                :class="{ active: playing?.id === ch.id }"
                :aria-current="playing?.id === ch.id ? 'true' : undefined"
                :title="`${ch.group || '未分组'} · ${ch.name}`"
                @click="play(ch)"
              >
                <img v-if="ch.logo" :src="ch.logo" alt="" loading="lazy" />
                <span class="name">{{ ch.name }}</span>
                <span v-if="ch.stream_count > 1" class="badge" title="可用线路数">{{ ch.stream_count }}</span>
              </button>
            </div>

            <button v-if="hiddenChannelCount > 0" type="button" class="more-ch" @click="showMoreChannels">
              显示更多（还有 {{ hiddenChannelCount }} 个）
            </button>
          </template>
        </StateBlock>
      </aside>

      <!-- 右：播放器 -->
      <section class="player">
        <div ref="stageEl" class="stage">
          <video
            ref="videoEl"
            playsinline
            muted
            @waiting="buffering = true"
            @playing="buffering = false"
            @canplay="buffering = false"
            @click="toggleMute"
          />

          <!-- 占位：绝对定位盖在画面上，不参与 flex 排版 -->
          <div v-if="!playing" class="overlay">
            <div class="ph-mark">LITV</div>
            <div class="ph-title">选一个频道开始</div>
            <div class="ph-desc">左边点任意频道即可播放</div>
          </div>

          <div v-if="playError" class="overlay err" role="alert">{{ playError }}</div>

          <div v-if="buffering && playing && !playError" class="overlay">
            <NSpin size="large" />
          </div>

          <!-- 悬浮控制条 -->
          <div v-if="playing" class="controls">
            <span class="live-dot" />
            <span class="cname">{{ playing.name }}</span>
            <span class="grow" />
            <button
              type="button"
              class="ctl"
              :title="muted ? '取消静音' : '静音'"
              :aria-label="muted ? '取消静音' : '静音'"
              :aria-pressed="muted"
              @click="toggleMute"
            >
              <svg v-if="muted" viewBox="0 0 24 24" aria-hidden="true">
                <path d="M4 9v6h4l5 4V5L8 9H4z" fill="currentColor" />
                <path d="M16.5 9.5l4 4m0-4l-4 4" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" />
              </svg>
              <svg v-else viewBox="0 0 24 24" aria-hidden="true">
                <path d="M4 9v6h4l5 4V5L8 9H4z" fill="currentColor" />
                <path d="M16 8.5a5 5 0 010 7M18.5 6a8.5 8.5 0 010 12" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" fill="none" />
              </svg>
            </button>
            <button
              type="button"
              class="ctl"
              :title="fullscreen ? '退出全屏' : '全屏'"
              :aria-label="fullscreen ? '退出全屏' : '全屏'"
              :aria-pressed="fullscreen"
              @click="toggleFullscreen"
            >
              <svg v-if="fullscreen" viewBox="0 0 24 24" aria-hidden="true">
                <path d="M9 4v5H4M15 4v5h5M9 20v-5H4M15 20v-5h5" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" fill="none" />
              </svg>
              <svg v-else viewBox="0 0 24 24" aria-hidden="true">
                <path d="M4 9V4h5M20 9V4h-5M4 15v5h5M20 15v5h-5" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" fill="none" />
              </svg>
            </button>
          </div>
        </div>

        <div v-if="playing" class="meta">
          <span class="now">{{ playing.name }}</span>
          <span class="hint">{{ playing.group || '未分组' }}</span>
          <span class="grow" />
          <span class="hint">点画面可静音 / 取消静音</span>
        </div>
      </section>
    </div>
  </div>
</template>

<style scoped>
.coverage-warn {
  margin: 0 0 8px;
  padding: 6px 10px;
  border-radius: 6px;
  background: rgba(250, 173, 20, 0.12);
  color: #d48806;
  font-size: 12px;
}
.list-summary {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 2px 8px 6px;
  font-size: 11.5px;
  color: #6b7681;
}
.list-summary .shown {
  color: #4f9a8f;
}
.no-match {
  padding: 24px 8px;
  text-align: center;
  font-size: 12.5px;
  color: #8b949e;
}
.no-match p {
  margin: 0 0 8px;
}
.link-btn {
  padding: 2px 6px;
  border: 0;
  border-radius: 5px;
  background: transparent;
  color: #2dd4bf;
  font: inherit;
  cursor: pointer;
}
.link-btn:hover {
  background: #2dd4bf18;
}
.more-ch {
  width: 100%;
  margin-top: 8px;
  padding: 7px 8px;
  border: 1px dashed #2a3440;
  border-radius: 7px;
  background: transparent;
  color: #8b949e;
  font-size: 12px;
  cursor: pointer;
}
.more-ch:hover {
  color: #c9d1d9;
  border-color: #3b4856;
  background: #1c232c;
}
.live {
  display: flex;
  flex-direction: column;
  height: 100%;
  gap: 12px;
}
.body {
  display: grid;
  grid-template-columns: 260px minmax(0, 1fr);
  gap: 16px;
  flex: 1;
  min-height: 0;
}

/* ---------------- 左侧频道 ---------------- */
.channels {
  overflow-y: auto;
  background: var(--litv-panel, #151a21);
  border-radius: 10px;
  padding: 8px;
  min-height: 0;
}
.group + .group {
  margin-top: 12px;
}
.group-title {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: #8b949e;
  padding: 6px 8px;
}
.ch {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 7px 8px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: #c9d1d9;
  font-size: 13px;
  text-align: left;
  cursor: pointer;
}
.ch:hover {
  background: #1c232c;
}
.ch:focus-visible,
.more-ch:focus-visible,
.link-btn:focus-visible,
.ctl:focus-visible {
  outline: 2px solid #35c7e6;
  outline-offset: 2px;
}
.ch.active {
  background: #2dd4bf22;
  color: #2dd4bf;
}
.ch img {
  width: 22px;
  height: 22px;
  object-fit: contain;
  flex: 0 0 auto;
}
.ch .name {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.ch .badge {
  font-size: 11px;
  color: #2dd4bf;
  opacity: 0.8;
}

/* ---------------- 右侧播放器 ---------------- */
.player {
  display: flex;
  flex-direction: column;
  min-width: 0;
  min-height: 0;
}

/*
 * ★ 这里必须是 position:relative + 绝对定位的子元素。
 *   之前用 display:flex 排版，结果 <video> 和占位文字被摆成一左一右，
 *   占位文字跑到画面外面去了。
 */
.stage {
  position: relative;
  flex: 1;
  min-height: 0;
  background: #000;
  border-radius: 10px;
  overflow: hidden;
}
.stage video {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  object-fit: contain;
  cursor: pointer;
}

/* 占位 / 报错 / 缓冲：全部盖在画面正中 */
.overlay {
  position: absolute;
  inset: 0;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 8px;
  text-align: center;
  pointer-events: none;
  padding: 0 24px;
}
.overlay.err {
  color: #ff8f88;
  font-size: 13px;
  line-height: 1.6;
  background: #000000aa;
  pointer-events: auto;
}
.ph-mark {
  font-size: 26px;
  font-weight: 800;
  letter-spacing: 6px;
  color: #ffffff22;
}
.ph-title {
  font-size: 15px;
  color: #c9d1d9;
}
.ph-desc {
  font-size: 12px;
  color: #8b949e;
}

/* 悬浮控制条 */
.controls {
  position: absolute;
  left: 0;
  right: 0;
  bottom: 0;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 10px 14px;
  background: linear-gradient(to top, #000000cc, transparent);
  opacity: 0;
  transition: opacity 0.18s;
}
.stage:hover .controls,
.stage:focus-within .controls,
.controls:focus-within {
  opacity: 1;
}
@media (hover: none) {
  .controls {
    opacity: 1;
  }
}
.live-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: #f85149;
  box-shadow: 0 0 6px #f85149;
}
.cname {
  font-size: 13px;
  color: #e6edf3;
  max-width: 50%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.ctl {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border: 0;
  background: #ffffff14;
  color: #e6edf3;
  width: 30px;
  height: 30px;
  border-radius: 7px;
  cursor: pointer;
  padding: 0;
}
.ctl svg {
  width: 17px;
  height: 17px;
  display: block;
}
.ctl:hover {
  background: #ffffff26;
}
.grow {
  flex: 1;
}

.meta {
  display: flex;
  gap: 12px;
  align-items: baseline;
  padding: 8px 4px 0;
}
.meta .now {
  font-size: 15px;
  color: #e6edf3;
}
.meta .hint {
  font-size: 12px;
  color: #8b949e;
}

/* ---------------- 窄屏适配 ----------------
 *
 * 原来 .body 是固定 260px 频道列 + 自适应视频列，且没有任何 media query。
 * 360~390px 的窄屏上，扣掉固定列、间距和内容边距，视频列接近零宽。
 *
 * 窄屏改成上下排：频道列变成一条高度受限的横向列表（能滚动），
 * 视频占满剩余宽度并锁 16:9，不再被固定列挤压。
 */
@media (max-width: 900px) {
  .body {
    grid-template-columns: minmax(0, 1fr);
    grid-template-rows: auto minmax(0, 1fr);
    gap: 10px;
  }
  .channels {
    /* 横条：只占一小段高度，不跟视频抢空间 */
    max-height: 180px;
  }
  .player {
    min-width: 0;
  }
  .stage {
    /* 竖屏/窄屏下按 16:9 锁比例，避免 flex 撑成奇怪的高宽比 */
    aspect-ratio: 16 / 9;
    flex: none;
  }
}

/* 更窄（手机竖屏）：频道横条再压一点，把高度让给视频 */
@media (max-width: 480px) {
  .channels {
    max-height: 140px;
  }
}

</style>
