<script setup lang="ts">
import { computed, ref } from 'vue'
import { NButton, NInput, useMessage } from 'naive-ui'
import { authApi, setAdminToken } from '@/api'

/**
 * 首次初始化：这台实例还没有管理口令，让用户自己设一个。
 */

const message = useMessage()
const password = ref('')
const confirm = ref('')
const loading = ref(false)
const error = ref('')

const canSubmit = computed(() => password.value.length > 0 && confirm.value.length > 0)

async function submit(): Promise<void> {
  if (password.value.length < 8) {
    error.value = '密码至少 8 位'
    return
  }
  if (password.value !== confirm.value) {
    error.value = '两次输入的密码不一样'
    return
  }
  loading.value = true
  error.value = ''
  try {
    const r = await authApi.setupAdmin(password.value)
    if (r.need_login || !r.token) {
      message.success('管理密码已设置，请用它登录')
      location.hash = '#/login'
      location.reload()
      return
    }
    setAdminToken(r.token)
    message.success('管理密码已设置，正在进入')
    location.hash = '#/'
    location.reload()
  } catch (e) {
    error.value = e instanceof Error ? e.message : '设置失败'
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="setup-page">
    <div class="setup-card">
      <section class="setup-brand">
        <div class="brand-top">
          <span class="brand-mark"><span class="brand-dot" /><span class="brand-dot small" /></span>
          <span class="brand-name">LITV</span>
          <span class="brand-tag">私人电视</span>
        </div>

        <div class="brand-copy">
          <p class="eyebrow">第一次启动</p>
          <h1>先给家里这台<br />电视管家设个口令。</h1>
          <p class="lead">
            设好之后用它登录管理台；电视绑定页的 6 位绑定码是另一回事。
          </p>
        </div>

        <ul class="rules">
          <li><span class="rule-dot" /><span>至少 8 位字符</span></li>
          <li><span class="rule-dot" /><span>建议存进密码管理器</span></li>
          <li><span class="rule-dot" /><span>公网部署时，这是唯一入口</span></li>
        </ul>

        <div class="brand-foot">
          <span>PRIVATE IPTV</span>
          <span>STEP 01 / 01</span>
        </div>
      </section>

      <section class="setup-form-panel">
        <div class="form-inner">
          <p class="eyebrow">设置管理密码</p>
          <h2>只差这一步</h2>
          <p class="form-desc">口令只保存在这台服务器上，之后随时可以在设置里修改。</p>

          <div class="form">
            <NInput
              v-model:value="password"
              size="large"
              type="password"
              placeholder="设置管理密码（至少 8 位）"
              show-password-on="click"
              :input-props="{ autocomplete: 'new-password' }"
            />
            <NInput
              v-model:value="confirm"
              size="large"
              type="password"
              placeholder="再输入一次"
              show-password-on="click"
              :input-props="{ autocomplete: 'new-password' }"
              @keyup.enter="submit"
            />

            <p v-if="error" class="err" role="alert">{{ error }}</p>

            <NButton
              type="primary"
              size="large"
              block
              :loading="loading"
              :disabled="!canSubmit"
              @click="submit"
            >
              设置并进入
            </NButton>

            <p class="tip">
              这个口令用来登录管理台（公网部署时它也是唯一入口），请设完存进密码管理器。
              电视绑定页填的 6 位绑定码是<b>另一回事</b>，不能登录这里。
            </p>
          </div>
        </div>
      </section>
    </div>
  </div>
</template>

<style scoped>
.setup-page {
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
.setup-card {
  width: min(100%, 960px);
  display: grid;
  grid-template-columns: minmax(0, 0.95fr) minmax(0, 1.05fr);
  border-radius: 28px;
  overflow: hidden;
  background: var(--litv-panel);
  border: 1px solid var(--litv-border);
  box-shadow: 0 40px 90px -50px rgba(15, 40, 30, 0.45);
  animation: litv-rise 420ms var(--litv-ease) both;
}
.setup-brand {
  position: relative;
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  gap: 26px;
  padding: 34px 34px 28px;
  color: #ffffff;
  background:
    radial-gradient(420px 280px at 96% 0%, rgba(255, 255, 255, 0.14), transparent 62%),
    linear-gradient(150deg, #176b55 0%, #115343 58%, #0c4133 100%);
  overflow: hidden;
}
.setup-brand::before {
  content: '';
  position: absolute;
  width: 360px;
  height: 360px;
  right: -160px;
  bottom: -200px;
  border-radius: 50%;
  border: 1px solid rgba(255, 255, 255, 0.1);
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
.brand-copy .eyebrow {
  color: #d7efe3;
}
.brand-copy h1 {
  margin: 10px 0 0;
  font-size: clamp(26px, 3vw, 34px);
  font-weight: 700;
  line-height: 1.26;
  letter-spacing: -0.025em;
  color: #ffffff;
}
.lead {
  margin: 14px 0 0;
  max-width: 330px;
  font-size: 13.5px;
  line-height: 1.75;
  color: rgba(236, 248, 242, 0.76);
}
.rules {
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
.rules li {
  display: flex;
  align-items: center;
  gap: 10px;
}
.rule-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: #d7efe3;
  flex: none;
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
.setup-form-panel {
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
h2 {
  margin: 10px 0 0;
  font-size: 28px;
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
.err {
  margin: 0;
  padding: 10px 13px;
  border-radius: 12px;
  background: var(--litv-danger-soft);
  color: #8e3021;
  font-size: 13px;
  line-height: 1.55;
}
.tip {
  margin: 4px 0 0;
  font-size: 12.5px;
  line-height: 1.75;
  color: var(--litv-muted);
}

@media (max-width: 820px) {
  .setup-card {
    grid-template-columns: minmax(0, 1fr);
    max-width: 520px;
  }
  .setup-brand {
    gap: 18px;
    padding: 24px 24px 22px;
  }
  .rules,
  .brand-foot {
    display: none;
  }
  .setup-form-panel {
    padding: 28px 24px 30px;
  }
}
</style>
