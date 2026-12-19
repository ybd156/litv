<script setup lang="ts">
import { NButton } from 'naive-ui'
import { loadSession } from '@/session'
import { hasGateway, isEdge, isServer } from '@/deploy'

// 三种情况说的话不一样：网关部署不该提口令，边缘/自建也不该提飞牛桌面。
const edge = isEdge()
const gateway = hasGateway()
const server = isServer()

function reload(): void {
  location.reload()
}
</script>

<template>
  <div class="unauth-page">
    <div class="unauth-glyph" aria-hidden="true">401</div>

    <section class="unauth-card">
      <div class="card-head">
        <span class="head-mark">
          <span class="head-dot" />
          <span class="head-dot small" />
        </span>
        <span class="head-name">LITV</span>
        <span class="head-tag">{{ edge ? '边缘部署' : gateway ? '飞牛网关' : '自建服务' }}</span>
      </div>

      <div class="card-body">
        <p class="eyebrow">访问受限</p>

        <template v-if="edge">
          <h1>登录已失效</h1>
          <p class="lead">
            这是 Cloudflare 边缘部署，没有飞牛网关，身份只能来自登录口令。
            重新登录一次即可；如果刚改过 <code>ADMIN_PASSWORD</code>，用新口令登录。
          </p>
        </template>
        <template v-else-if="gateway">
          <h1>请从飞牛桌面<br />打开本应用</h1>
          <p class="lead">
            管理台不设登录页——身份由飞牛网关自动注入。直接访问地址（或收藏夹里的链接）拿不到身份信息，
            所以这里需要你从飞牛桌面重新进来一次。
          </p>

          <ol class="steps">
            <li><span class="idx">01</span><span>打开飞牛 NAS 的桌面 / 应用中心</span></li>
            <li><span class="idx">02</span><span>点 LITV 图标进入（网关会自动带上当前账号）</span></li>
            <li><span class="idx">03</span><span>如果还是这一页，确认你的账号是管理员，然后刷新</span></li>
          </ol>
        </template>
        <template v-else-if="server">
          <h1>未登录或<br />登录已失效</h1>
          <p class="lead">
            这是自建服务端（Docker / 1Panel / 裸机反代），没有飞牛网关，身份来自管理密码。
            用安装时生成的管理密码登录即可；密码写在 <code>config.yaml</code> 的
            <code>auth.admin_password</code>，改了之后重启服务端生效。
          </p>
        </template>

        <div class="actions">
          <NButton v-if="edge || server" type="primary" size="large" tag="a" href="#/login">去登录</NButton>
          <NButton v-else-if="gateway" type="primary" size="large" @click="loadSession">我已经从桌面进来了，重试</NButton>
          <NButton secondary size="large" @click="reload">刷新页面</NButton>
          <NButton v-if="gateway" quaternary size="large" tag="a" href="#/login">用密码登录（应急）</NButton>
        </div>
      </div>

      <div class="card-foot">
        <span>LITV · 私人电视</span>
        <span>会话未验证</span>
      </div>
    </section>
  </div>
</template>

<style scoped>
.unauth-page {
  position: relative;
  min-height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 32px 24px;
  overflow: hidden;
  background:
    radial-gradient(820px 480px at 88% -10%, rgba(23, 107, 85, 0.1), transparent 62%),
    radial-gradient(720px 420px at 4% 108%, rgba(201, 122, 30, 0.07), transparent 62%),
    var(--litv-bg);
}
.unauth-glyph {
  position: absolute;
  right: -24px;
  bottom: -90px;
  font-size: clamp(220px, 34vw, 520px);
  font-weight: 800;
  line-height: 1;
  letter-spacing: -0.06em;
  color: rgba(23, 107, 85, 0.06);
  pointer-events: none;
  user-select: none;
}
.unauth-card {
  position: relative;
  z-index: 1;
  width: min(100%, 660px);
  border-radius: 26px;
  overflow: hidden;
  background: var(--litv-panel);
  border: 1px solid var(--litv-border);
  box-shadow: 0 40px 90px -55px rgba(15, 40, 30, 0.45);
  animation: litv-rise 420ms var(--litv-ease) both;
}
.card-head {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 20px 28px;
  border-bottom: 1px solid var(--litv-border);
}
.head-mark {
  position: relative;
  width: 30px;
  height: 30px;
  border-radius: 10px;
  background: var(--litv-brand-soft);
}
.head-dot {
  position: absolute;
  left: 8px;
  top: 8px;
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--litv-brand);
}
.head-dot.small {
  left: 18px;
  top: 14px;
  width: 5px;
  height: 5px;
  opacity: 0.55;
}
.head-name {
  font-size: 16px;
  font-weight: 800;
  color: var(--litv-text);
}
.head-tag {
  margin-left: auto;
  font-size: 12px;
  color: var(--litv-muted);
}
.card-body {
  padding: 30px 32px 32px;
}
.eyebrow {
  margin: 0;
  font-size: 12.5px;
  font-weight: 600;
  color: var(--litv-brand);
}
h1 {
  margin: 10px 0 0;
  font-size: clamp(26px, 4vw, 32px);
  font-weight: 700;
  line-height: 1.25;
  letter-spacing: -0.025em;
  color: var(--litv-text);
}
.lead {
  margin: 14px 0 0;
  font-size: 14px;
  line-height: 1.8;
  color: var(--litv-text-2);
}
.lead code {
  padding: 1px 5px;
  border-radius: 5px;
  background: var(--litv-panel-3);
  font-size: 12.5px;
}
.steps {
  list-style: none;
  margin: 22px 0 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.steps li {
  display: flex;
  gap: 12px;
  padding: 11px 14px;
  border-radius: var(--litv-radius-sm);
  background: var(--litv-panel-2);
  font-size: 13.5px;
  line-height: 1.6;
  color: var(--litv-text-2);
}
.idx {
  font-size: 12px;
  font-weight: 700;
  color: var(--litv-brand);
  flex: none;
  padding-top: 2px;
}
.actions {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  margin-top: 26px;
}
.card-foot {
  display: flex;
  justify-content: space-between;
  gap: 10px;
  padding: 14px 28px;
  border-top: 1px solid var(--litv-border);
  background: var(--litv-panel-2);
  font-size: 12px;
  color: var(--litv-muted);
}
</style>
