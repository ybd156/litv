<script setup lang="ts">
import { computed } from 'vue'
import { NSkeleton } from 'naive-ui'
import Icon from './Icon.vue'
import type { IconName } from './icons'

const props = withDefaults(
  defineProps<{
    label: string
    value: string | number
    unit?: string
    hint?: string
    icon?: IconName
    tone?: 'primary' | 'success' | 'warning' | 'danger' | 'neutral'
    loading?: boolean
  }>(),
  { unit: '', hint: '', icon: 'dashboard', tone: 'primary', loading: false },
)

const toneClass = computed(() => `tone-${props.tone}`)
</script>

<template>
  <div class="stat-card" :class="toneClass">
    <div class="head">
      <span class="label"><span class="dot" aria-hidden="true" />{{ label }}</span>
      <span class="icon">
        <Icon :name="icon" :size="18" />
      </span>
    </div>
    <div class="value">
      <NSkeleton v-if="loading" text style="width: 84px; height: 36px" />
      <template v-else>
        <span class="num">{{ value }}</span>
        <span v-if="unit" class="unit">{{ unit }}</span>
      </template>
    </div>
    <p v-if="hint" class="hint">{{ hint }}</p>
  </div>
</template>

<style scoped>
.stat-card {
  --tone: var(--litv-brand);
  --tone-soft: var(--litv-brand-soft);
  position: relative;
  padding: 18px 20px 17px;
  border-radius: 18px;
  background: var(--litv-panel);
  border: 1px solid var(--litv-border);
  box-shadow: var(--litv-shadow-sm);
  transition:
    transform 180ms var(--litv-ease),
    box-shadow 180ms var(--litv-ease),
    border-color 180ms var(--litv-ease);
}
.stat-card:hover {
  transform: translateY(-2px);
  border-color: var(--litv-border-strong);
  box-shadow: var(--litv-shadow-md);
}
.tone-primary {
  --tone: var(--litv-brand);
  --tone-soft: var(--litv-brand-soft);
}
.tone-success {
  --tone: var(--litv-success);
  --tone-soft: var(--litv-success-soft);
}
.tone-warning {
  --tone: #9a5a12;
  --tone-soft: var(--litv-warning-soft);
}
.tone-danger {
  --tone: var(--litv-danger);
  --tone-soft: var(--litv-danger-soft);
}
.tone-neutral {
  --tone: #7a8580;
  --tone-soft: #eef3ef;
}
.head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.label {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
  font-weight: 550;
  color: var(--litv-muted);
}
.dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--tone);
}
.icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 34px;
  height: 34px;
  flex: none;
  border-radius: 11px;
  color: var(--tone);
  background: var(--tone-soft);
}
.value {
  display: flex;
  align-items: baseline;
  gap: 6px;
  margin-top: 8px;
  min-height: 40px;
}
.num {
  font-family: var(--litv-font-sans);
  font-size: 38px;
  font-weight: 700;
  line-height: 1;
  letter-spacing: -0.03em;
  color: var(--litv-text);
  font-variant-numeric: tabular-nums;
}
.unit {
  font-size: 12.5px;
  color: var(--litv-muted);
}
.hint {
  margin: 10px 0 0;
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--litv-muted);
}
</style>
