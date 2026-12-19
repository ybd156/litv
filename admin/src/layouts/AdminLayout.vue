<script setup lang="ts">
import { computed, ref } from 'vue'
import { NButton, useMessage } from 'naive-ui'
import { useRoute, useRouter } from 'vue-router'
import { mockEnabled } from '@/api/mockMode'
import { adminToken, setAdminToken } from '@/api/http'
import { logoutAdmin } from '@/api/modules/system'
import { canWrite, markUnauthenticated, session } from '@/session'
import { isEdge } from '@/deploy'

const route = useRoute()
const router = useRouter()
const message = useMessage()

const isMock = mockEnabled()
// 只有「密码/应急登录」才有可注销的服务端会话。
// 从飞牛桌面进来的身份由网关注入，本应用既拿不到也注销不了它。
const hasPasswordSession = ref(!!adminToken())
const loggingOut = ref(false)

interface NavItem {
  key: string
  label: string
  /** 边缘部署里没有对应物，直接不显示（路由那边也会拦） */
  edgeUnsupported?: boolean
  /** 反过来：只有边缘部署才有（NAS 上没有这个接口） */
  edgeOnly?: boolean
}

const navItems: NavItem[] = [
  { key: 'dashboard', label: '概览' },
  { key: 'sources', label: '源管理' },
  { key: 'channels', label: '频道管理' },
  { key: 'blocked', label: '屏蔽', edgeOnly: true },
  { key: 'epg', label: 'EPG 管理' },
  { key: 'logos', label: '台标' },
  { key: 'logs', label: '日志', edgeUnsupported: true },
  { key: 'live', label: '直播预览', edgeUnsupported: true },
  { key: 'devices', label: '终端设备' },
  { key: 'settings', label: '系统设置', edgeUnsupported: true },
]

const visibleNav = computed(() =>
  navItems
    .filter((i) => !(isEdge() && i.edgeUnsupported))
    .filter((i) => !(!isEdge() && i.edgeOnly)),
)

const activeKey = computed(() => (typeof route.name === 'string' ? route.name : 'dashboard'))

const hour = new Date().getHours()
const greeting = hour < 5 ? '夜深了' : hour < 11 ? '早上好' : hour < 13 ? '中午好' : hour < 18 ? '下午好' : '晚上好'
const userName = computed(() => session.me?.username ?? '未登录')
const avatarText = computed(() => (userName.value.trim()[0] ?? 'L').toUpperCase())

function onSelect(key: string): void {
  if (key !== activeKey.value) void router.push({ name: key })
}

/**
 * 退出应急登录。
 *
 * 必须先让服务端吊销会话，再清本地 token——顺序反了的话，
 * 请求还没发出去 token 就已经没了，服务端那行只能等 TTL 过期。
 * 服务端不可达时仍然退出本地，但如实提示会话可能还没撤销。
 */
async function logout(): Promise<void> {
  if (loggingOut.value) return
  loggingOut.value = true
  let revoked = true
  try {
    await logoutAdmin()
  } catch {
    revoked = false
  }
  setAdminToken('')
  hasPasswordSession.value = false
  markUnauthenticated()
  loggingOut.value = false
  void router.replace({ name: 'login' })
  if (revoked) message.success('已退出登录')
  else message.warning('本地已退出；服务端会话可能仍然有效，请检查网络后再退出一次')
}
</script>

<template>
  <div class="shell">
    <header class="topbar">
      <div class="topbar-inner">
        <button type="button" class="brand" aria-label="LITV 概览" @click="onSelect('dashboard')">
          <span class="brand-mark" aria-hidden="true">
            <span class="brand-dot" />
            <span class="brand-dot small" />
          </span>
          <span class="brand-text">
            <span class="brand-name">LITV</span>
            <span class="brand-sub">私人电视</span>
          </span>
        </button>

        <nav class="nav" aria-label="主导航">
          <button
            v-for="item in visibleNav"
            :key="item.key"
            type="button"
            class="nav-item"
            :class="{ active: activeKey === item.key }"
            :aria-current="activeKey === item.key ? 'page' : undefined"
            @click="onSelect(item.key)"
          >
            {{ item.label }}
          </button>
        </nav>

        <div class="right">
          <span v-if="isMock" class="mock-pill">Mock 数据</span>
          <span class="greet">{{ greeting }}，{{ userName }}</span>
          <span class="avatar" aria-hidden="true">{{ avatarText }}</span>
          <NButton
            v-if="hasPasswordSession"
            quaternary
            size="small"
            :loading="loggingOut"
            @click="logout"
          >
            退出
          </NButton>
        </div>
      </div>
    </header>

    <!--
      只读提示：非管理员在服务端是「GET 放行、非 GET 403」，
      所以页面看得见、按钮点下去才报错。这条横幅把那句话提前说出来，
      并且各页面的写操作按钮已经 :disabled="!canWrite"。
      权限判定仍然只认服务端，前端不拦路由。
    -->
    <div v-if="session.state === 'ready' && !canWrite" class="readonly-wrap">
      <div class="readonly-bar" role="status">
        <span class="readonly-dot" aria-hidden="true" />
        <span>
          当前账号不是管理员：只能查看。保存 / 删除 / 停用这类操作会被服务端拒绝（403），
          请用管理员账号从飞牛桌面进入。
        </span>
      </div>
    </div>

    <main class="content">
      <router-view v-slot="{ Component }">
        <component :is="Component" />
      </router-view>
    </main>
  </div>
</template>

<style scoped>
.shell {
  min-height: 100vh;
  background: var(--litv-bg);
}

.topbar {
  position: sticky;
  top: 0;
  z-index: 30;
  background: rgba(255, 255, 255, 0.92);
  border-bottom: 1px solid var(--litv-border);
  backdrop-filter: saturate(1.15) blur(12px);
}
.topbar-inner {
  max-width: 1320px;
  margin: 0 auto;
  min-height: 68px;
  padding: 0 28px;
  display: flex;
  align-items: center;
  gap: 20px;
}

.brand {
  flex: none;
  display: inline-flex;
  align-items: center;
  gap: 11px;
  padding: 0;
  border: 0;
  background: transparent;
  cursor: pointer;
  color: var(--litv-text);
  text-align: left;
}
.brand-mark {
  position: relative;
  width: 36px;
  height: 36px;
  flex: none;
  border-radius: 11px;
  background: var(--litv-brand);
  box-shadow: 0 6px 14px -8px rgba(23, 107, 85, 0.7);
}
.brand-dot {
  position: absolute;
  left: 10px;
  top: 10px;
  width: 9px;
  height: 9px;
  border-radius: 50%;
  background: #ffffff;
}
.brand-dot.small {
  left: 21px;
  top: 17px;
  width: 5px;
  height: 5px;
  opacity: 0.72;
}
.brand-text {
  display: flex;
  align-items: baseline;
  gap: 8px;
  white-space: nowrap;
}
.brand-name {
  font-size: 21px;
  font-weight: 800;
  letter-spacing: -0.02em;
  line-height: 1;
  color: var(--litv-text);
}
.brand-sub {
  font-size: 12px;
  color: var(--litv-muted);
}

.nav {
  flex: 1 1 auto;
  min-width: 0;
  display: flex;
  align-items: center;
  justify-content: flex-start;
  gap: 4px;
  overflow-x: auto;
  scrollbar-width: none;
}
.nav-item:first-child {
  margin-left: auto;
}
.nav-item:last-child {
  margin-right: auto;
}
.nav::-webkit-scrollbar {
  display: none;
}
.nav-item {
  flex: none;
  padding: 8px 14px;
  border: 0;
  border-radius: 999px;
  background: transparent;
  color: var(--litv-text-2);
  font-size: 14px;
  font-weight: 550;
  line-height: 1.2;
  white-space: nowrap;
  cursor: pointer;
  transition:
    background-color 150ms var(--litv-ease),
    color 150ms var(--litv-ease);
}
.nav-item:hover {
  background: var(--litv-panel-2);
  color: var(--litv-text);
}
.nav-item.active {
  background: var(--litv-brand-soft);
  color: var(--litv-brand);
  font-weight: 650;
}

.right {
  flex: none;
  display: flex;
  align-items: center;
  gap: 10px;
}
.mock-pill {
  display: inline-flex;
  align-items: center;
  height: 26px;
  padding: 0 10px;
  border-radius: 999px;
  background: var(--litv-warning-soft);
  color: #9a5a12;
  font-size: 12px;
  font-weight: 600;
  white-space: nowrap;
}
.greet {
  font-size: 13px;
  color: var(--litv-text-2);
  white-space: nowrap;
}
.avatar {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 32px;
  height: 32px;
  border-radius: 50%;
  background: var(--litv-brand-soft);
  color: var(--litv-brand);
  font-size: 13px;
  font-weight: 700;
  flex: none;
}

.readonly-wrap {
  max-width: 1320px;
  margin: 16px auto 0;
  padding: 0 28px;
}
.readonly-bar {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 11px 15px;
  border-radius: 14px;
  background: var(--litv-warning-soft);
  border: 1px solid rgba(201, 122, 30, 0.2);
  color: #9a5a12;
  font-size: 13px;
  line-height: 1.6;
}
.readonly-dot {
  flex: none;
  width: 7px;
  height: 7px;
  margin-top: 6px;
  border-radius: 50%;
  background: var(--litv-warning);
}

.content {
  max-width: 1320px;
  margin: 0 auto;
  padding: 26px 28px 64px;
  animation: litv-rise 380ms var(--litv-ease) both;
}

@media (max-width: 1080px) {
  .greet {
    display: none;
  }
}
@media (max-width: 1120px) {
  .topbar-inner {
    gap: 12px;
    padding: 0 20px;
  }
  .brand-sub {
    display: none;
  }
  .nav-item {
    padding: 8px 11px;
    font-size: 13px;
  }
}
@media (max-width: 820px) {
  .topbar-inner {
    flex-wrap: wrap;
    gap: 8px 12px;
    padding: 10px 16px 0;
  }
  .brand {
    order: 1;
  }
  .right {
    order: 2;
    margin-left: auto;
  }
  .nav {
    order: 3;
    flex: 0 0 100%;
    justify-content: flex-start;
    padding: 2px 0 8px;
  }
  .content {
    padding: 18px 16px 48px;
  }
  .readonly-wrap {
    padding: 0 16px;
  }
}
@media (max-width: 640px) {
  .brand-sub {
    display: none;
  }
}
</style>
