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
 *
 * 判据见 `deploy.ts`：edge 只认 Worker 自己报的 `version: "edge"`，其余都是 Go 服务端，
 * 再由服务端的 `identity` 区分 gateway / password；不再用「静态资源 base 是不是 /」猜。
 */

const gateway = hasGateway()
const edge = isEdge()

const message = useMessage()
const REMEMBER_KEY = 'litv_admin_user'

/** localStorage 在隐私模式 / 禁用 Cookie 时读写会抛异常：登录流程不能被存储问题打断 */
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

async function submit(): Promise<void> {
  if (!password.value) {
    error.value = gateway ? '请输入密码' : '请输入管理口令'
    return
  }
  loading.value = true
  error.value = ''
  try {
    // 走 api 模块（门禁禁止在视图里直接 request）。
    // 服务端应急登录只接受 password；多传 username 会被严格 JSON 解码拒绝。
    const r = await authApi.login(password.value)
    setAdminToken(r.token)
    if (gateway && remember.value) persistRememberedUser(username.value.trim() || 'admin')
    else persistRememberedUser(null)
    message.success('登录成功')
    // ★ 必须先把 hash 从 #/login 挪走再刷新。
    //
    // reload 会原样保留 URL，而 AppShell 的模板是「bare 路由优先」：
    // `#/login` 的 meta.bare=true，所以刷新后仍然渲染登录页 —— 用户看到的是
    // 「提示登录成功 → 页面闪一下 → 还是登录页」，以为登录失败了。
    // 清掉 hash 后落到 `/`，session 会带着新 token 重新 fetchMe。
    location.hash = '#/'
    location.reload()
  } catch (e) {
    // request() 已经把服务端 msg 放在 message 里，直接显示它，
    // 不要再套一层「未认证」之类的模板（那会盖掉真正的原因）。
    error.value = e instanceof Error ? e.message : '登录失败'
  } finally {
    loading.value = false
  }
}

/** 回飞牛桌面走网关（推荐方式，不用密码）。edge 部署没有这个概念。 */
function useNasLogin(): void {
  // 网关入口就是当前站点的根，从桌面点图标进来即可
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
  <div class="login-page">
    <div class="card">
      <div class="brand">
        <div class="mark">LITV</div>
        <h1>LITV 直播管理</h1>
        <p class="nas">{{ nasName }}</p>
      </div>

      <div class="form">
        <!-- 只有网关部署才有「账号」概念；直连/边缘都只比对口令，留输入框会误导 -->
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

        <p v-if="error" class="err">{{ error }}</p>

        <NButton type="primary" size="large" block :loading="loading" @click="submit">
          登录
        </NButton>

        <template v-if="gateway">
          <NButton size="large" block quaternary class="nas-btn" @click="useNasLogin">
            使用 NAS 登录
          </NButton>

          <p class="tip">
            「使用 NAS 登录」会回到飞牛桌面，由网关自动带上你的账号——推荐用这种方式，
            不需要密码。下面的密码登录只在网关不可用时使用。
          </p>
        </template>

        <p v-else-if="edge" class="tip">
          这是 Cloudflare 边缘部署，没有飞牛网关，只能用 <code>ADMIN_PASSWORD</code> 登录。<br>
          电视绑定页填的 6 位绑定码是<b>另一回事</b>，它不能登录这里——绑定码要给家人输入，
          拿它当管理口令等于把管理权限压在一个 6 位数字上。
        </p>

        <p v-else class="tip">
          这是自建直连部署（Docker / 1Panel），没有飞牛网关，用管理密码登录。<br>
          密码在 <code>config.yaml</code> 的 <code>auth.admin_password</code>（安装脚本会随机生成并打印）；
          电视绑定页填的 6 位绑定码<b>不能</b>登录管理台。
        </p>
      </div>
    </div>
  </div>
</template>

<style scoped>
.login-page {
  min-height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  background: radial-gradient(1200px 600px at 50% -10%, #1b2a4a 0%, #0b0e11 60%);
  padding: 24px;
}
.card {
  width: 100%;
  max-width: 420px;
  background: rgba(22, 27, 34, 0.72);
  border: 1px solid #ffffff14;
  border-radius: 18px;
  padding: 36px 32px 28px;
  backdrop-filter: blur(14px);
}
.brand {
  text-align: center;
  margin-bottom: 26px;
}
.mark {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 64px;
  height: 64px;
  border-radius: 16px;
  background: linear-gradient(160deg, #1e3a8a, #0f1e3d);
  color: #fff;
  font-weight: 800;
  font-size: 18px;
  letter-spacing: 1px;
  margin-bottom: 12px;
}
h1 {
  margin: 0;
  font-size: 20px;
  color: #e6edf3;
  font-weight: 600;
}
.nas {
  margin: 6px 0 0;
  font-size: 13px;
  letter-spacing: 2px;
  color: #8b949e;
}
.form {
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 13px;
}
.remember {
  display: flex;
  align-items: center;
  gap: 6px;
  color: #8b949e;
  cursor: pointer;
}
.forget {
  padding: 2px 4px;
  border: none;
  border-radius: 4px;
  background: transparent;
  font: inherit;
  color: #8b949e;
  cursor: pointer;
}
.forget:hover {
  color: #2dd4bf;
}
.forget:focus-visible {
  outline: 2px solid #35c7e6;
  outline-offset: 2px;
}
.err {
  margin: 0;
  color: #ff8f88;
  font-size: 13px;
}
.nas-btn {
  margin-top: 4px;
}
.tip {
  margin: 10px 0 0;
  font-size: 12px;
  line-height: 1.6;
  color: #6b7681;
}
.tip code {
  padding: 1px 5px;
  border-radius: 4px;
  background: #1b262e;
  color: #5fd3ea;
  font-size: 11.5px;
}
</style>
