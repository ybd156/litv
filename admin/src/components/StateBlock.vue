<script setup lang="ts">
import { NButton, NEmpty, NSpin } from 'naive-ui'
import Icon from './Icon.vue'

/**
 * 列表/面板的「加载中 / 出错 / 空」三态唯一实现。
 * 空态说明为什么空；错误态给出真实原因和下一步；加载态统一文案。
 */
withDefaults(
  defineProps<{
    loading?: boolean
    error?: string
    /** 后台刷新失败但旧数据仍保留时的非阻塞提示 */
    staleError?: string
    empty?: boolean
    emptyTitle?: string
    emptyHint?: string
    /** 出错时补一句「下一步怎么做」；不传就不显示 */
    errorHint?: string
    retryText?: string
    loadingText?: string
    minHeight?: number
    compact?: boolean
  }>(),
  {
    loading: false,
    error: '',
    staleError: '',
    empty: false,
    emptyTitle: '这里还是空的',
    emptyHint: '',
    errorHint: '',
    retryText: '重新加载',
    loadingText: '正在加载…',
    minHeight: 220,
    compact: false,
  },
)

defineEmits<{ (e: 'retry'): void }>()
</script>

<template>
  <div
    class="state-block"
    :class="{ centered: loading || Boolean(error) || empty, compact }"
    :style="{ minHeight: `${minHeight}px` }"
  >
    <div v-if="loading" class="inner">
      <n-spin :size="compact ? 'small' : 'large'" />
      <p class="hint">{{ loadingText }}</p>
    </div>

    <div v-else-if="error" class="inner">
      <span class="badge danger"><Icon name="warning" :size="compact ? 16 : 22" /></span>
      <p class="title">没加载出来</p>
      <p class="hint">{{ error }}</p>
      <p v-if="errorHint" class="hint next">{{ errorHint }}</p>
      <n-button size="small" @click="$emit('retry')">{{ retryText }}</n-button>
    </div>

    <div v-else-if="empty" class="inner">
      <slot name="empty">
        <n-empty :description="emptyTitle" :size="compact ? 'medium' : 'large'">
          <template #extra>
            <p v-if="emptyHint" class="hint">{{ emptyHint }}</p>
            <slot name="empty-action" />
          </template>
        </n-empty>
      </slot>
    </div>

    <template v-else>
      <p v-if="staleError" class="stale-note" role="status">
        <Icon name="warning" :size="14" />
        <span>刷新失败，下面显示的是上次数据：{{ staleError }}</span>
      </p>
      <slot />
    </template>
  </div>
</template>

<style scoped>
.state-block {
  display: flex;
  flex-direction: column;
}
.state-block.centered {
  justify-content: center;
}
.inner {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 10px;
  padding: 42px 16px;
  text-align: center;
}
.compact .inner {
  padding: 18px 8px;
  gap: 6px;
}
.badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 54px;
  height: 54px;
  border-radius: 18px;
  border: 1px solid var(--litv-border);
  background: var(--litv-panel-2);
}
.compact .badge {
  width: 36px;
  height: 36px;
  border-radius: 12px;
}
.badge.danger {
  color: var(--litv-danger);
  border-color: transparent;
  background: var(--litv-danger-soft);
}
.title {
  margin: 2px 0 0;
  font-family: var(--litv-font-sans);
  font-size: 19px;
  font-weight: 650;
  color: var(--litv-text);
}
.compact .title {
  font-size: 14px;
}
.hint {
  margin: 0;
  max-width: 440px;
  font-size: 13.5px;
  line-height: 1.7;
  color: var(--litv-muted);
}
.compact .hint {
  font-size: 12.5px;
}
.hint.next {
  color: var(--litv-text-2);
}
.stale-note {
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 0 0 10px;
  padding: 9px 13px;
  border-radius: 12px;
  font-size: 12.5px;
  line-height: 1.5;
  color: #9a5a12;
  background: var(--litv-warning-soft);
  border: 1px solid rgba(201, 122, 30, 0.22);
}
</style>
