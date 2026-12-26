<script setup lang="ts">
import type { Component } from 'vue'
import { RouterLink, type RouteLocationRaw } from 'vue-router'

defineProps<{
  label: string
  value: string | number
  hint?: string
  tone?: 'default' | 'info' | 'neutral' | 'warn' | 'danger' | 'ok'
  icon?: Component
  to?: RouteLocationRaw
}>()
</script>

<template>
  <component :is="to ? RouterLink : 'div'" :to="to" class="stat hm-card" :class="[tone ?? 'default', { clickable: to }]">
    <div class="head">
      <span class="label-wrap">
        <span class="label">{{ label }}</span>
      </span>
      <span class="chip">
        <el-icon v-if="icon" :size="18"><component :is="icon" /></el-icon>
        <span v-else class="dot" />
      </span>
    </div>
    <div class="value-row">
      <div class="value hm-num" :title="String(value)">{{ value }}</div>
      <span v-if="to" class="go-arrow" aria-hidden="true">→</span>
    </div>
    <div v-if="hint" class="hint">{{ hint }}</div>
  </component>
</template>

<style scoped>
.stat {
  display: flex;
  flex-direction: column;
  color: inherit;
  --tone: var(--el-color-primary);
  --tone-soft: var(--hm-data-soft);
  --tone-fg: var(--hm-data);
  position: relative;
  overflow: hidden;
  padding: 16px 19px 17px;
  min-width: 0;
}

.stat.ok {
  --tone: var(--hm-success);
  --tone-soft: var(--el-color-success-light-9);
  --tone-fg: var(--hm-success);
}

.stat.info {
  --tone: var(--hm-info);
  --tone-fg: var(--hm-info);
  --tone-soft: var(--hm-info-soft);
}

.stat.neutral {
  --tone: var(--hm-muted);
  --tone-soft: var(--hm-subtle);
  --tone-fg: var(--hm-muted);
}

.stat.warn {
  --tone: var(--el-color-warning-dark-2);
  --tone-soft: var(--el-color-warning-light-9);
  --tone-fg: var(--hm-warning);
}

.stat.danger {
  --tone: var(--hm-danger);
  --tone-soft: var(--el-color-danger-light-9);
  --tone-fg: var(--hm-danger);
}

.head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  min-width: 0;
}

.label-wrap {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}

.label {
  color: var(--hm-muted);
  font-size: 13px;
  font-weight: 500;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.chip {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  width: 34px;
  height: 34px;
  border-radius: 11px;
  color: var(--tone-fg);
  background: var(--tone-soft);
  border: none;
  transition: transform 0.18s var(--hm-ease), color 0.18s var(--hm-ease), background-color 0.18s var(--hm-ease);
}

.stat.clickable:hover .chip {
  color: var(--tone);
  background: color-mix(in srgb, var(--tone) 10%, var(--hm-surface));
  transform: scale(1.04);
}

.dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--tone);
}

.stat.clickable:focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: 2px; }

.value-row {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
  margin-top: 4px;
}

.value {
  font-size: 31px;
  font-weight: 650;
  line-height: 1.12;
  letter-spacing: -0.04em;
  color: var(--hm-text);
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
}

.go-arrow {
  color: var(--hm-muted);
  font-size: 14px;
  line-height: 1;
  opacity: 0;
  transform: translateX(-3px);
  transition: opacity 0.16s var(--hm-ease), transform 0.16s var(--hm-ease), color 0.16s var(--hm-ease);
}

.stat.clickable:hover .go-arrow {
  opacity: 1;
  color: var(--tone);
  transform: translateX(0);
}

.stat.danger .value {
  color: var(--hm-danger);
}

.hint {
  color: var(--hm-muted);
  font-size: 12px;
  margin-top: 6px;
  line-height: 1.45;
  overflow-wrap: anywhere;
}

@media (max-width: 640px) {
  .stat {
    padding: 14px 15px;
  }

  .value {
    font-size: 24px;
    margin-top: 8px;
  }
}
</style>
