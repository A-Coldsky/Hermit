<script setup lang="ts">
/**
 * 现代圆点状态指示器，支持行内紧凑态与软胶囊态（pill）。
 */
withDefaults(
  defineProps<{
    tone?: 'ok' | 'warn' | 'danger' | 'info' | 'brand' | 'neutral'
    label?: string
    pill?: boolean
    pulse?: boolean
  }>(),
  {
    tone: 'neutral',
    label: '',
    pill: false,
    pulse: false,
  },
)
</script>

<template>
  <span class="hm-status-dot" :class="[`tone-${tone}`, { pill, pulse }]">
    <span class="dot" aria-hidden="true" />
    <span v-if="label || $slots.default" class="text">
      <slot>{{ label }}</slot>
    </span>
  </span>
</template>

<style scoped>
.hm-status-dot {
  --dot-color: var(--hm-muted);
  --dot-text: var(--hm-muted);
  --dot-bg: var(--hm-subtle);
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  font-weight: 500;
  line-height: 1.3;
  color: var(--dot-text);
  white-space: nowrap;
}

.hm-status-dot.pill {
  padding: 2px 9px;
  border-radius: 999px;
  background: var(--dot-bg);
}

.dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--dot-color);
  flex-shrink: 0;
}

.hm-status-dot.pulse .dot {
  box-shadow: 0 0 0 3px color-mix(in srgb, var(--dot-color) 20%, transparent);
}

.tone-ok {
  --dot-color: var(--hm-success);
  --dot-text: var(--hm-success);
  --dot-bg: var(--el-color-success-light-9);
}

.tone-warn {
  --dot-color: var(--hm-accent);
  --dot-text: var(--hm-warning);
  --dot-bg: var(--el-color-warning-light-9);
}

.tone-danger {
  --dot-color: var(--hm-danger);
  --dot-text: var(--hm-danger);
  --dot-bg: var(--el-color-danger-light-9);
}

.tone-brand,
.tone-info {
  --dot-color: var(--el-color-primary);
  --dot-text: var(--el-color-primary);
  --dot-bg: var(--el-color-primary-light-9);
}

.tone-neutral {
  --dot-color: var(--hm-muted);
  --dot-text: var(--hm-muted);
  --dot-bg: var(--hm-subtle);
}
</style>
