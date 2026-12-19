<script setup lang="ts">
import { NButton, NSpin } from 'naive-ui'
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { useRoute } from 'vue-router'
import AdminLayout from '@/layouts/AdminLayout.vue'
import LoginView from '@/views/LoginView.vue'
import NotAuthorizedView from '@/views/NotAuthorizedView.vue'
import SetupView from '@/views/SetupView.vue'
import { authApi } from '@/api'
import { installSessionSync, loadSession, markUnauthenticated, session } from '@/session'
import { setUnauthorizedHandler } from '@/api/http'
import { usesPassword } from '@/deploy'

const route = useRoute()

/**
 * 公网 / 自建服务端（以及 edge）：没登录就直接给登录表单。
 *
 * 以前这里统一显示 NotAuthorizedView，一个未登录的人要读三段解释、再点「去登录」
 * 才看到输入框——公网部署上这是纯噪音。只有飞牛网关那套（身份由网关注入、
 * 密码只是应急）才需要那段说明。
 */
const needLogin = computed(() => session.state === 'unauthenticated' && usesPassword())

/**
 * 还没设过管理口令时，直接把「设置密码」表单推上来。
 *
 * 判定必须问服务端（库里有没有哈希、配置里有没有明文），不能靠前端猜：
 * 猜错的后果是一个未初始化实例把「设密码」入口藏起来，用户只能去翻 YAML。
 * 探测失败按 false 处理——服务不可用时不该把设密码的入口摆给公网。
 */
const setupRequired = ref(false)
const needSetup = computed(
  () => session.state === 'unauthenticated' && setupRequired.value && usesPassword(),
)

let stopSessionSync: (() => void) | null = null

onMounted(async () => {
  setUnauthorizedHandler(markUnauthenticated)
  stopSessionSync = installSessionSync()
  try {
    const state = await authApi.fetchSetupState()
    setupRequired.value = state.required
  } catch {
    setupRequired.value = false
  }
  void loadSession()
})

onUnmounted(() => {
  stopSessionSync?.()
  stopSessionSync = null
})
</script>

<template>
  <!-- 登录页是独立整页，不套侧边栏 -->
  <RouterView v-if="route.meta.bare" />

  <div v-else-if="session.state === 'loading'" class="splash">
    <div class="splash-card">
      <div class="mark">
        <span class="mark-icon"><span class="mark-dot" /><span class="mark-dot small" /></span>
        <span class="mark-name">LITV</span>
        <span class="mark-tag">私人电视</span>
      </div>
      <NSpin size="large" />
      <p class="tip">正在确认你的身份…</p>
    </div>
  </div>

  <SetupView v-else-if="needSetup" />

  <LoginView v-else-if="needLogin" />

  <NotAuthorizedView v-else-if="session.state === 'unauthenticated'" />

  <div v-else-if="session.state === 'error'" class="splash">
    <div class="splash-card error">
      <div class="mark">
        <span class="mark-icon"><span class="mark-dot" /><span class="mark-dot small" /></span>
        <span class="mark-name">LITV</span>
      </div>
      <p class="tip strong">没连上 LITV 服务</p>
      <p class="tip">{{ session.error }}</p>
      <NButton type="primary" size="large" @click="loadSession">重试</NButton>
    </div>
  </div>

  <AdminLayout v-else />
</template>

<style scoped>
.splash {
  height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 24px;
  background:
    radial-gradient(820px 480px at 88% -10%, rgba(23, 107, 85, 0.1), transparent 62%),
    var(--litv-bg);
}
.splash-card {
  width: min(100%, 420px);
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 16px;
  padding: 36px 32px;
  border-radius: 24px;
  background: var(--litv-panel);
  border: 1px solid var(--litv-border);
  box-shadow: 0 32px 70px -45px rgba(15, 40, 30, 0.35);
}
.mark {
  display: flex;
  align-items: center;
  gap: 10px;
  color: var(--litv-text);
}
.mark-icon {
  position: relative;
  width: 34px;
  height: 34px;
  border-radius: 11px;
  background: var(--litv-brand-soft);
}
.mark-dot {
  position: absolute;
  left: 9px;
  top: 9px;
  width: 9px;
  height: 9px;
  border-radius: 50%;
  background: var(--litv-brand);
}
.mark-dot.small {
  left: 20px;
  top: 16px;
  width: 5px;
  height: 5px;
  opacity: 0.55;
}
.mark-name {
  font-size: 22px;
  font-weight: 800;
  letter-spacing: -0.02em;
}
.mark-tag {
  font-size: 12px;
  color: var(--litv-muted);
}
.tip {
  margin: 0;
  font-size: 13px;
  color: var(--litv-muted);
  max-width: 420px;
  text-align: center;
  line-height: 1.7;
}
.tip.strong {
  font-size: 17px;
  color: var(--litv-text);
  font-weight: 700;
}
</style>
