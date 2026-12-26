<script setup lang="ts">
import type { Component } from 'vue'
import { RouterLink, type RouteLocationRaw } from 'vue-router'

defineProps<{
  label: string
  value: string | number
  hint?: string
  tone?: 'default' | 'neutral' | 'warn' | 'danger' | 'ok'
  icon?: Component
  to?: RouteLocationRaw
}>()
</script>

<template>
  <component :is="to ? RouterLink : 'div'" :to="to" class="stat hm-card" :class="[tone ?? 'default', { clickable: to }]">
    <div class="head">
      <span class="label-wrap">
        <span v-if="tone && tone !== 'default' && tone !== 'neutral'" class="tone-dot" aria-hidden="true" />
        <span class="label">{{ label }}</span>
      </span>
      <span class="chip">
        <el-icon v-if="icon" :size="15"><component :is="icon" /></el-icon>
        <span v-else class="dot" />
      </span>
    </div>
    <div class="value-row">
      <div class="value hm-num">{{ value }}</div>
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
  --tone-soft: var(--hm-subtle);
  --tone-fg: var(--hm-muted);
  position: relative;
  overflow: hidden;
  padding: 16px 18px 15px;
  min-width: 0;
}

.stat.ok {
  --tone: var(--hm-success);
  --tone-soft: var(--el-color-success-light-9);
  --tone-fg: var(--hm-success);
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

.tone-dot {
  width: 6.5px;
  height: 6.5px;
  border-radius: 50%;
  background: var(--tone);
  flex-shrink: 0;
}

.label {
  color: var(--hm-muted);
  font-size: 12.5px;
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
  width: 28px;
  height: 28px;
  border-radius: 8px;
  color: var(--tone-fg);
  background: var(--tone-soft);
  border: 1px solid var(--hm-border-subtle);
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

.value-row {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
  margin-top: 10px;
}

.value {
  font-size: 28px;
  font-weight: 700;
  line-height: 1.12;
  letter-spacing: -0.03em;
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
