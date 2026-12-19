<script setup lang="ts">
/**
 * 页面头（标题 + 说明 + 右侧操作区）。
 *
 * `desc` 和 `#extra` 必须保留：直播预览页用 `desc` 与 `#extra` 放搜索框。
 */
withDefaults(defineProps<{ title: string; subtitle?: string; desc?: string }>(), {
  subtitle: '',
  desc: '',
})
</script>

<template>
  <header class="page-header">
    <div class="row">
      <div class="text">
        <h1>{{ title }}</h1>
        <p v-if="subtitle || desc">{{ subtitle || desc }}</p>
      </div>
      <div v-if="$slots.extra || $slots.actions" class="actions">
        <slot name="extra" />
        <slot name="actions" />
      </div>
    </div>
  </header>
</template>

<style scoped>
.page-header {
  margin-bottom: 24px;
  animation: litv-rise 380ms var(--litv-ease) both;
}
.row {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: 18px;
  flex-wrap: wrap;
}
h1 {
  margin: 0;
  font-family: var(--litv-font-sans);
  font-size: clamp(28px, 2.8vw, 38px);
  font-weight: 700;
  line-height: 1.16;
  letter-spacing: -0.025em;
  color: var(--litv-text);
}
p {
  margin: 8px 0 0;
  max-width: 720px;
  font-size: 14px;
  line-height: 1.7;
  color: var(--litv-muted);
}
.actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding-bottom: 2px;
}
@media (max-width: 640px) {
  .row {
    align-items: flex-start;
    flex-direction: column;
    gap: 12px;
  }
}
</style>
