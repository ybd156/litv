<script setup lang="ts">
import { computed, ref } from 'vue'
import { NButton, NInput, useMessage } from 'naive-ui'
import { authApi, setAdminToken } from '@/api'
import { hasGateway, isEdge } from '@/deploy'

/**
 * 登录页。
 *
 * 三种情况共用这一页，但入口完全不同：
 *
 *   - 服务端 + gateway（飞牛网关）：正常路径是「从飞牛桌面点图标」，身份由网关自动注入，
 *     根本不用登录。这一页只是**应急入口**：网关没配好、或者用 IP 直连时，用密码进来。
 *     「使用 NAS 登录」= 回飞牛桌面走网关，那才是推荐方式。
 *   - 服务端 + password（Docker / 1Panel / 裸机反代）：没有网关，管理密码是唯一入口，
 *     没有「用户名」这个概念，也不该提示「回飞牛桌面」。
 *   - edge（Cloudflare Worker）：同服务端 + password，口令来自部署时的 ADMIN_PASSWORD。
 */

const gateway = hasGateway()
const edge = isEdge()

const message = useMessage()
const REMEMBER_KEY = 'litv_admin_user'

function readRememberedUser(): string {
  try {
    return localStorage.getItem(REMEMBER_KEY) || 'admin'
  } catch {
    return 'admin'
  }
}

function persistRememberedUser(name: string | null): void {
  try {
    if (name) localStorage.setItem(REMEMBER_KEY, name)
    else localStorage.removeItem(REMEMBER_KEY)
  } catch {
    /* 存不了就只影响「记住账号」，不影响已登录状态（token 写入同样有 try/catch） */
  }
}

const username = ref(readRememberedUser())
const password = ref('')
const remember = ref(true)
const showPwd = ref(false)
const loading = ref(false)
const error = ref('')

/** 页面顶部显示的主机名（NAS 名 / worker 域名） */
const nasName = computed(() => (window.location.hostname || 'NAS').toUpperCase())
const deployLabel = computed(() => (edge ? 'EDGE WORKER' : gateway ? 'FNOS GATEWAY' : 'SELF-HOSTED'))

async function submit(): Promise<void> {
  if (!password.value) {
    error.value = gateway ? '请输入密码' : '请输入管理口令'
    return
  }
  loading.value = true
  error.value = ''
  try {
    const r = await authApi.login(password.value)
    setAdminToken(r.token)
    if (gateway && remember.value) persistRememberedUser(username.value.trim() || 'admin')
    else persistRememberedUser(null)
    message.success('登录成功')
    location.hash = '#/'
    location.reload()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '登录失败'
  } finally {
    loading.value = false
  }
}

/** 回飞牛桌面走网关（推荐方式，不用密码）。edge 部署没有这个概念。 */
function useNasLogin(): void {
  location.href = '/'
}

function showPasswordHint(): void {
  message.info(
    gateway
      ? '密码在服务端 config.yaml 的 auth.admin_password'
      : edge
        ? '口令来自部署时的 ADMIN_PASSWORD（GitHub Settings → Secrets）。绑定码不能登录管理台；没配 ADMIN_PASSWORD 时这里也登不进去。'
        : '口令来自 config.yaml 的 auth.admin_password（安装脚本会随机生成并打印）。改了它要重启容器才生效；绑定码不能登录管理台。',
  )
}
</script>

<template>
  <div class="auth-page">
    <div class="auth-card">
      <section class="auth-brand" aria-hidden="true">
        <div class="brand-top">
          <span class="brand-mark">
            <span class="brand-dot" />
            <span class="brand-dot small" />
          </span>
          <span class="brand-name">LITV</span>
          <span class="brand-tag">私人电视</span>
        </div>

        <div class="brand-copy">
          <h2>把频道排好，<br />剩下的交给电视。</h2>
          <p>直播源、频道、节目单和家里的每一块屏幕，都在一个安静的地方管好。</p>
        </div>

        <ul class="brand-points">
          <li><span class="pt-dot green" /><span>直播源与频道，一处整理</span></li>
          <li><span class="pt-dot amber" /><span>节目单与回看，自动对齐</span></li>
          <li><span class="pt-dot blue" /><span>电视与手机，同一个账号</span></li>
        </ul>

        <div class="brand-foot">
          <span>{{ deployLabel }}</span>
          <span>{{ nasName }}</span>
        </div>
      </section>

      <section class="auth-form-panel">
        <div class="form-inner">
          <p class="eyebrow">LITV 直播管理 · {{ nasName }}</p>
          <h1>{{ gateway ? '管理员登录' : '欢迎回来' }}</h1>
          <p class="form-desc">
            管理直播源、频道、节目单与绑定的终端。{{ gateway ? '网关不可用时才需要输入密码。' : '口令在部署时设置。' }}
          </p>

          <div class="form">
            <NInput
              v-if="gateway"
              v-model:value="username"
              size="large"
              placeholder="用户名"
              :input-props="{ autocomplete: 'username' }"
            />

            <NInput
              v-model:value="password"
              size="large"
              :type="showPwd ? 'text' : 'password'"
              :placeholder="gateway ? '密码' : '管理口令'"
              show-password-on="click"
              :input-props="{ autocomplete: 'current-password' }"
              @keyup.enter="submit"
            />

            <div class="row">
              <label v-if="gateway" class="remember">
                <input v-model="remember" type="checkbox" />
                <span>记住账号</span>
              </label>
              <span v-else />
              <button type="button" class="forget" @click="showPasswordHint">忘记了？</button>
            </div>

            <p v-if="error" class="err" role="alert">{{ error }}</p>

            <NButton type="primary" size="large" block :loading="loading" @click="submit">
              {{ gateway ? '用密码登录' : '登录' }}
            </NButton>

            <template v-if="gateway">
              <NButton size="large" block secondary class="nas-btn" @click="useNasLogin">
                使用 NAS 登录
              </NButton>

              <p class="tip">
                「使用 NAS 登录」会回到飞牛桌面，由网关自动带上你的账号——推荐用这种方式，
                不需要密码。上面的密码登录只在网关不可用时使用。
              </p>
            </template>

            <p v-else-if="edge" class="tip">
              这是 Cloudflare 边缘部署，没有飞牛网关，只能用 <code>ADMIN_PASSWORD</code> 登录。
              电视绑定页填的 6 位绑定码<b>不能</b>登录这里——绑定码要给家人输入，
              拿它当管理口令等于把管理权限压在一个 6 位数字上。
            </p>

            <p v-else class="tip">
              这是自建直连部署（Docker / 1Panel），没有飞牛网关，用管理密码登录。
              密码在 <code>config.yaml</code> 的 <code>auth.admin_password</code>（安装脚本会随机生成并打印）；
              电视绑定页填的 6 位绑定码<b>不能</b>登录管理台。
            </p>
          </div>
        </div>
      </section>
    </div>
  </div>
</template>

<style scoped>
.auth-page {
  min-height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 32px 24px;
  background:
    radial-gradient(820px 480px at 88% -10%, rgba(23, 107, 85, 0.1), transparent 62%),
    radial-gradient(720px 420px at 4% 108%, rgba(201, 122, 30, 0.07), transparent 62%),
    var(--litv-bg);
}
.auth-card {
  width: min(100%, 980px);
  display: grid;
  grid-template-columns: minmax(0, 0.95fr) minmax(0, 1.05fr);
  border-radius: 28px;
  overflow: hidden;
  background: var(--litv-panel);
  border: 1px solid var(--litv-border);
  box-shadow: 0 40px 90px -50px rgba(15, 40, 30, 0.45);
  animation: litv-rise 420ms var(--litv-ease) both;
}

.auth-brand {
  position: relative;
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  gap: 28px;
  padding: 34px 34px 28px;
  color: #ffffff;
  background:
    radial-gradient(420px 280px at 96% 0%, rgba(255, 255, 255, 0.14), transparent 62%),
    linear-gradient(150deg, #176b55 0%, #115343 58%, #0c4133 100%);
  overflow: hidden;
}
.auth-brand::before,
.auth-brand::after {
  content: '';
  position: absolute;
  border-radius: 50%;
  border: 1px solid rgba(255, 255, 255, 0.1);
}
.auth-brand::before {
  width: 360px;
  height: 360px;
  right: -150px;
  bottom: -180px;
}
.auth-brand::after {
  width: 230px;
  height: 230px;
  right: -86px;
  bottom: -116px;
}
.brand-top {
  position: relative;
  z-index: 1;
  display: flex;
  align-items: center;
  gap: 10px;
}
.brand-mark {
  position: relative;
  width: 34px;
  height: 34px;
  border-radius: 11px;
  background: rgba(255, 255, 255, 0.14);
  border: 1px solid rgba(255, 255, 255, 0.2);
}
.brand-dot {
  position: absolute;
  left: 9px;
  top: 9px;
  width: 9px;
  height: 9px;
  border-radius: 50%;
  background: #ffffff;
}
.brand-dot.small {
  left: 20px;
  top: 16px;
  width: 5px;
  height: 5px;
  opacity: 0.72;
}
.brand-name {
  font-size: 20px;
  font-weight: 800;
  letter-spacing: -0.02em;
}
.brand-tag {
  font-size: 12px;
  color: rgba(236, 248, 242, 0.72);
}
.brand-copy {
  position: relative;
  z-index: 1;
}
.brand-copy h2 {
  margin: 0;
  font-size: clamp(28px, 3vw, 36px);
  font-weight: 700;
  line-height: 1.24;
  letter-spacing: -0.025em;
  color: #ffffff;
}
.brand-copy p {
  margin: 14px 0 0;
  max-width: 340px;
  font-size: 13.5px;
  line-height: 1.75;
  color: rgba(236, 248, 242, 0.76);
}
.brand-points {
  position: relative;
  z-index: 1;
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 10px;
  font-size: 13px;
  color: rgba(240, 250, 245, 0.86);
}
.brand-points li {
  display: flex;
  align-items: center;
  gap: 10px;
}
.pt-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  flex: none;
}
.pt-dot.green {
  background: #d7efe3;
}
.pt-dot.amber {
  background: #c97a1e;
}
.pt-dot.blue {
  background: #b9dcf5;
}
.brand-foot {
  position: relative;
  z-index: 1;
  display: flex;
  justify-content: space-between;
  gap: 10px;
  font-size: 11.5px;
  letter-spacing: 0.08em;
  color: rgba(236, 248, 242, 0.55);
}

.auth-form-panel {
  display: flex;
  align-items: center;
  padding: 40px 44px;
}
.form-inner {
  width: 100%;
}
.eyebrow {
  margin: 0;
  font-size: 12.5px;
  font-weight: 600;
  color: var(--litv-brand);
}
h1 {
  margin: 10px 0 0;
  font-size: 30px;
  font-weight: 700;
  line-height: 1.2;
  letter-spacing: -0.025em;
  color: var(--litv-text);
}
.form-desc {
  margin: 10px 0 0;
  font-size: 13.5px;
  line-height: 1.7;
  color: var(--litv-muted);
}
.form {
  display: flex;
  flex-direction: column;
  gap: 12px;
  margin-top: 24px;
}
.row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  min-height: 24px;
}
.remember {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  font-size: 12.5px;
  color: var(--litv-text-2);
  cursor: pointer;
}
.remember input {
  accent-color: var(--litv-brand);
}
.forget {
  padding: 4px 6px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--litv-brand);
  font-size: 12.5px;
  font-weight: 600;
  cursor: pointer;
}
.forget:hover {
  background: var(--litv-brand-soft);
}
.err {
  margin: 0;
  padding: 10px 13px;
  border-radius: 12px;
  background: var(--litv-danger-soft);
  color: #8e3021;
  font-size: 13px;
  line-height: 1.55;
}
.nas-btn {
  margin-top: 2px;
}
.tip {
  margin: 4px 0 0;
  font-size: 12.5px;
  line-height: 1.75;
  color: var(--litv-muted);
}
.tip code {
  padding: 1px 5px;
  border-radius: 5px;
  background: var(--litv-panel-3);
  color: var(--litv-text-2);
  font-size: 12px;
}

@media (max-width: 820px) {
  .auth-card {
    grid-template-columns: minmax(0, 1fr);
    max-width: 520px;
  }
  .auth-brand {
    gap: 18px;
    padding: 24px 24px 22px;
  }
  .brand-points,
  .brand-foot {
    display: none;
  }
  .brand-copy p {
    margin-top: 8px;
  }
  .auth-form-panel {
    padding: 28px 24px 30px;
  }
}
</style>
