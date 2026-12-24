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
      <span class="label">{{ label }}</span>
      <span class="chip">
        <el-icon v-if="icon" :size="16"><component :is="icon" /></el-icon>
        <span v-else class="dot" />
      </span>
    </div>
    <div class="value-row">
      <div class="value hm-num">{{ value }}</div>
      <span v-if="to" class="go-arrow" aria-hidden="true">›</span>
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
  --tone-soft: var(--hm-teal-soft);
  position: relative;
  overflow: hidden;
  padding: 18px 20px;
  min-width: 0;
}

.stat.ok {
  --tone: var(--hm-success);
  --tone-soft: var(--el-color-success-light-9);
}

.stat.neutral {
  --tone: var(--hm-muted);
  --tone-soft: var(--el-color-info-light-9);
}

.stat.warn {
  --tone: var(--el-color-warning-dark-2);
  --tone-soft: var(--el-color-warning-light-9);
}

.stat.danger {
  --tone: var(--hm-danger);
  --tone-soft: var(--el-color-danger-light-9);
}

.stat::before {
  content: '';
  position: absolute;
  inset: 0 0 auto 0;
  height: 2px;
  background: linear-gradient(90deg, var(--tone), transparent 72%);
  opacity: 0.42;
  pointer-events: none;
  transition: opacity 0.2s var(--hm-ease);
}

.stat.clickable:hover::before {
  opacity: 0.85;
}

.stat::after {
  content: '';
  position: absolute;
  right: -30px;
  top: -30px;
  width: 112px;
  height: 112px;
  border-radius: 50%;
  background: radial-gradient(circle, var(--tone-soft) 0%, transparent 72%);
  opacity: 0.9;
  pointer-events: none;
  transition: transform 0.22s var(--hm-ease);
}

.stat.clickable:hover::after {
  transform: scale(1.12);
}

.head {
  position: relative;
  z-index: 1;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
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
  width: 32px;
  height: 32px;
  border-radius: 10px;
  color: var(--tone);
  background: var(--tone-soft);
  box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--tone) 18%, transparent);
  transition: transform 0.2s var(--hm-ease);
}

.stat.clickable:hover .chip {
  transform: scale(1.06);
}

.dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--tone);
}

.value-row {
  position: relative;
  z-index: 1;
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
  margin-top: 10px;
}

.value {
  font-size: 30px;
  font-weight: 700;
  line-height: 1.15;
  letter-spacing: -0.025em;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
}

.go-arrow {
  color: var(--hm-muted);
  font-size: 18px;
  line-height: 1;
  opacity: 0.45;
  transform: translateX(0);
  transition: opacity 0.16s var(--hm-ease), transform 0.16s var(--hm-ease), color 0.16s var(--hm-ease);
}

.stat.clickable:hover .go-arrow {
  opacity: 1;
  color: var(--tone);
  transform: translateX(2px);
}

.stat.danger .value {
  color: var(--hm-danger);
}

.hint {
  position: relative;
  z-index: 1;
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
