<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { NButton, NForm, NFormItem, NInput, NInputNumber, NModal, NSelect, NSpace, NSwitch } from 'naive-ui'
import * as sourcesApi from '@/api/modules/sources'
import type { ProxyMode, Source, SourceInput, SourceType } from '@/api/types'
import { toErrorMessage } from '@/api/errors'
import { toast } from '@/utils/feedback'
import { canWrite } from '@/session'

const props = defineProps<{ show: boolean; source?: Source | null }>()
const emit = defineEmits<{
  (e: 'update:show', v: boolean): void
  (e: 'saved'): void
}>()

const saving = ref(false)
const form = reactive<SourceInput>({
  name: '',
  type: 'auto',
  url: '',
  enabled: true,
  user_agent: '',
  proxy_mode: 'off',
  proxy_enabled: false,
  refresh_interval_min: 0,
})
const errors = reactive<{ name: string; url: string }>({ name: '', url: '' })

const isEdit = computed(() => Boolean(props.source?.id))

/**
 * 「自动刷新」对外是开关，落地仍是 refresh_interval_min 的分钟数。
 *
 * 为什么是开关而不是裸数字框：用户的心智是"这个源要不要自己更新"，
 * 不是"填一个 cron 间隔"。直接给数字输入，0 和空白看起来一样，
 * 而且截图里那个 NInputNumber 因为漏了 import 根本没渲染出来——
 * 页面上只剩一句说明，看起来像功能没做。
 *
 * 关掉后记住上次的间隔：再打开时不用重新填，默认 30 分钟。
 */
const lastRefreshMin = ref(30)
const autoRefresh = computed(() => (form.refresh_interval_min ?? 0) > 0)
function toggleAutoRefresh(on: boolean): void {
  // 输入框允许清空，清空后值是 undefined/null，一律按 0 处理。
  const cur = form.refresh_interval_min ?? 0
  if (on) {
    form.refresh_interval_min = lastRefreshMin.value > 0 ? lastRefreshMin.value : 30
  } else {
    if (cur > 0) lastRefreshMin.value = cur
    form.refresh_interval_min = 0
  }
}

/** 常见 UA 预设：源站校验 UA 时，先试这几个基本就够 */
const uaPresets: Array<{ label: string; value: string }> = [
  { label: '不设置（用全局默认）', value: '' },
  {
    label: 'Android 手机浏览器',
    value:
      'Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36',
  },
  {
    label: 'Android 电视盒子',
    value: 'Mozilla/5.0 (Linux; Android 9; Android TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/90.0 Safari/537.36',
  },
  {
    label: 'iPhone / Safari',
    value:
      'Mozilla/5.0 (iPhone; CPU iPhone OS 16_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/16.0 Mobile/15E148 Safari/604.1',
  },
  { label: 'VLC', value: 'VLC/3.0.20 LibVLC/3.0.20' },
  { label: 'okhttp', value: 'okhttp/4.12.0' },
]

const typeOptions: Array<{ label: string; value: SourceType; tip: string }> = [
  { label: '自动识别（推荐）', value: 'auto', tip: '按内容判断格式，TXT 源不会认错' },
  { label: 'M3U / M3U8 播放列表', value: 'm3u', tip: '#EXTINF 格式，最常见' },
  { label: 'TXT 频道表', value: 'txt', tip: '「分组,#genre#」+「名称,地址」两列文本' },
  { label: 'TVBox 直播 JSON', value: 'tvbox', tip: 'TVBox 的 lives 数组配置' },
  { label: '自定义 JSON', value: 'json', tip: '自建接口返回的 JSON 列表' },
]

/**
 * 三种播放链路的代价差一个数量级，必须分开写。
 *
 * 早先只有一个「走服务端反代」开关，文案说「客户端只连 LITV，
 * 由服务端带 UA 去取，代价是源站流量走 NAS 带宽」——前半句只说中了
 * 播放列表那一跳，分片其实还是客户端直连 CDN，所以后半句是错的。
 * 用户按字面理解会发现 NAS 带宽并没有涨那么多，反而以为开关没生效。
 */
const proxyModeOptions: Array<{ label: string; value: ProxyMode; tip: string }> = [
  {
    label: '不走服务端（默认）',
    value: 'off',
    tip: '客户端直连源站，服务端不参与流量。',
  },
  {
    label: '只反代播放列表（握手）',
    value: 'handshake',
    tip: '服务端替客户端去取 .m3u8 首地址并带正确 UA；清单里的分片仍由客户端直连 CDN。适合「清单那一跳被运营商按 SNI 阻断」的源，NAS 只承担清单流量。',
  },
  {
    label: '整个链路走服务端（全中转）',
    value: 'full',
    tip: '清单与分片全部由服务端取回转发，客户端只连 LITV。适合「清单和分片都被阻断」的源；源站流量与带宽全部落在 NAS 上。',
  },
]

const proxyModeTip = computed(
  () => proxyModeOptions.find((o) => o.value === form.proxy_mode)?.tip ?? '',
)

watch(
  () => props.show,
  (open) => {
    if (!open) return
    errors.name = ''
    errors.url = ''
    const s = props.source
    form.name = s?.name ?? ''
    form.type = (s?.type as SourceType) ?? 'auto'
    form.url = s?.url ?? ''
    form.enabled = s?.enabled ?? true
    form.user_agent = s?.user_agent ?? ''
    form.proxy_mode = s?.proxy_mode ?? (s?.proxy_enabled ? 'handshake' : 'off')
    // 老字段跟新字段一起维护：老服务端只认 proxy_enabled，
    // 新服务端以 proxy_mode 为准。两边都给，升级期间都不会丢设置。
    form.proxy_enabled = form.proxy_mode === 'handshake'
    form.refresh_interval_min = s?.refresh_interval_min ?? 0
    if (form.refresh_interval_min > 0) lastRefreshMin.value = form.refresh_interval_min
  },
)

function validate(): boolean {
  errors.name = form.name.trim() ? '' : '给它起个名字，方便以后认出来'
  const url = form.url.trim()
  if (!url) errors.url = '地址不能为空'
  else if (!/^[a-zA-Z][a-zA-Z0-9+.-]*:\/\//.test(url) && !url.startsWith('/'))
    errors.url = '要填完整地址，例如 https://example.com/live.m3u'
  else errors.url = ''
  return !errors.name && !errors.url
}

async function submit(): Promise<void> {
  if (!canWrite.value) {
    toast.warning('当前为只读访问，不能保存源')
    return
  }
  if (!validate()) return
  saving.value = true
  try {
    const payload: SourceInput = {
      name: form.name.trim(),
      type: form.type,
      url: form.url.trim(),
      enabled: form.enabled,
      user_agent: (form.user_agent ?? '').trim(),
      proxy_mode: form.proxy_mode,
      proxy_enabled: form.proxy_mode === 'handshake',
      refresh_interval_min: form.refresh_interval_min ?? 0,
    }
    if (props.source?.id) {
      await sourcesApi.updateSource(props.source.id, payload)
      toast.success('已保存')
    } else {
      await sourcesApi.createSource(payload)
      toast.success('源已添加，建议先点「预览」看看解析对不对')
    }
    emit('update:show', false)
    emit('saved')
  } catch (e) {
    toast.error(toErrorMessage(e))
  } finally {
    saving.value = false
  }
}

function close(): void {
  emit('update:show', false)
}
</script>

<template>
  <NModal
    :show="show"
    preset="card"
    :title="isEdit ? '编辑源' : '添加源'"
    style="width: 620px; max-width: 94vw"
    :bordered="false"
    :mask-closable="false"
    @update:show="(v: boolean) => emit('update:show', v)"
  >
    <NForm label-placement="top" @submit.prevent>
      <NFormItem label="名称" :feedback="errors.name" :validation-status="errors.name ? 'error' : undefined">
        <NInput v-model:value="form.name" placeholder="例如：央视频道 4K 源" maxlength="40" />
      </NFormItem>

      <NFormItem label="类型">
        <div class="field">
          <NSelect v-model:value="form.type" :options="typeOptions" />
          <p class="tip">{{ typeOptions.find((t) => t.value === form.type)?.tip }}</p>
        </div>
      </NFormItem>

      <NFormItem label="地址" :feedback="errors.url" :validation-status="errors.url ? 'error' : undefined">
        <NInput
          v-model:value="form.url"
          type="textarea"
          :autosize="{ minRows: 2, maxRows: 5 }"
          placeholder="https://example.com/live.m3u"
        />
      </NFormItem>

      <NFormItem label="User-Agent（可选）">
        <div class="field">
          <NSelect
            :value="form.user_agent || ''"
            :options="uaPresets"
            @update:value="(v: string) => (form.user_agent = v)"
          />
          <NInput
            v-model:value="form.user_agent"
            placeholder="留空用全局默认；源站校验 UA 时填这里"
            maxlength="300"
          />
          <p class="tip">
            很多源站会校验 UA：不带就返回 403 或空列表（表现为「导入 0 个频道」）。
            填了之后，抓取源、服务端代理、客户端直连播放都会带这个 UA。
          </p>
        </div>
      </NFormItem>

      <NFormItem label="启用">
        <div class="field">
          <NSpace align="center" :size="10">
          <NSwitch v-model:value="form.enabled" />
          <span class="tip">关掉后不会自动刷新，但频道还在</span>
          </NSpace>
        </div>
      </NFormItem>

      <NFormItem label="自动刷新">
        <div class="field">
          <NSpace align="center" :size="10">
            <NSwitch :value="autoRefresh" @update:value="toggleAutoRefresh" />
            <span class="tip">
              {{ autoRefresh ? '到点自动重抓' : '关闭：只在你点「刷新」时拉取' }}
            </span>
          </NSpace>
          <NSpace v-if="autoRefresh" align="center" :size="10">
            <NInputNumber
              v-model:value="form.refresh_interval_min"
              :min="1"
              :max="10080"
              :step="30"
              style="width: 180px"
            >
              <template #suffix>分钟</template>
            </NInputNumber>
            <span class="tip">建议：官方源 30~60，聚合源 1440（一天一次）</span>
          </NSpace>
          <p class="tip">
            服务端每分钟检查一次，到点就把该源重抓一遍；抓完仍会按下发规则合并重复频道。
          </p>
        </div>
      </NFormItem>

      <NFormItem label="播放链路">
        <div class="field">
          <NSelect v-model:value="form.proxy_mode" :options="proxyModeOptions" />
          <p class="tip">{{ proxyModeTip }}</p>
          <p class="tip">
            源站被运营商按域名阻断时才会用到。区别在于<strong>哪一段流量落在 NAS 上</strong>：
            两种反代模式都只是把客户端和源站之间的一段换成服务端去连，
            并不都是「所有流量经 NAS」。
          </p>
        </div>
      </NFormItem>
    </NForm>

    <template #footer>
      <NSpace justify="end">
        <NButton quaternary @click="close">取消</NButton>
        <NButton type="primary" :loading="saving" :disabled="!canWrite" @click="submit">
          {{ isEdit ? '保存' : '添加' }}
        </NButton>
      </NSpace>
    </template>
  </NModal>
</template>

<style scoped>
.field {
  width: 100%;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.tip {
  margin: 0;
  font-size: 12px;
  color: #6c746d;
  line-height: 1.5;
}
</style>
