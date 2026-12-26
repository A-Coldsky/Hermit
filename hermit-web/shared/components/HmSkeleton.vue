<script setup lang="ts">
/**
 * 轻量纯 CSS 骨架屏组件，用于页面首屏加载替代突兀空白或旋转遮罩。
 * 自动遵循 prefers-reduced-motion。
 */
withDefaults(
  defineProps<{
    variant?: 'cards' | 'list' | 'table'
    count?: number
    columns?: number
  }>(),
  {
    variant: 'cards',
    count: 4,
    columns: 4,
  },
)
</script>

<template>
  <div
    class="hm-skeleton"
    :class="`variant-${variant}`"
    :style="variant === 'cards' ? { '--sk-cols': String(columns) } : undefined"
    aria-busy="true"
    aria-label="加载中"
  >
    <template v-if="variant === 'cards'">
      <div v-for="i in count" :key="i" class="sk-card">
        <div class="sk-row">
          <span class="sk-bone sk-label" />
          <span class="sk-bone sk-icon" />
        </div>
        <span class="sk-bone sk-value" />
        <span class="sk-bone sk-hint" />
      </div>
    </template>

    <template v-else-if="variant === 'table'">
      <div class="sk-table-head">
        <span v-for="c in columns" :key="c" class="sk-bone sk-th" />
      </div>
      <div v-for="i in count" :key="i" class="sk-table-row">
        <span v-for="c in columns" :key="c" class="sk-bone sk-td" :class="{ wide: c === 1 }" />
      </div>
    </template>

    <template v-else>
      <div v-for="i in count" :key="i" class="sk-list-item">
        <span class="sk-bone sk-avatar" />
        <div class="sk-list-body">
          <span class="sk-bone sk-title" />
          <span class="sk-bone sk-sub" />
        </div>
        <span class="sk-bone sk-pill" />
      </div>
    </template>
  </div>
</template>

<style scoped>
.hm-skeleton.variant-cards {
  display: grid;
  grid-template-columns: repeat(var(--sk-cols, 4), minmax(0, 1fr));
  gap: 14px;
}

.sk-card {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 18px 20px 16px;
  border-radius: var(--hm-radius);
  border: 1px solid var(--hm-border);
  background: var(--hm-surface);
}

.sk-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.sk-bone {
  display: block;
  border-radius: 6px;
  background: linear-gradient(
    90deg,
    var(--hm-subtle) 25%,
    color-mix(in srgb, var(--hm-border) 55%, var(--hm-surface)) 50%,
    var(--hm-subtle) 75%
  );
  background-size: 200% 100%;
  animation: hm-sk-shimmer 1.5s var(--hm-ease) infinite;
}

.sk-label {
  width: 72px;
  height: 12px;
}

.sk-icon {
  width: 28px;
  height: 28px;
  border-radius: 8px;
}

.sk-value {
  width: 92px;
  height: 26px;
  border-radius: 7px;
}

.sk-hint {
  width: 60%;
  height: 11px;
}

.hm-skeleton.variant-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.sk-list-item {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 14px 16px;
  border-radius: var(--hm-radius-sm);
  border: 1px solid var(--hm-border);
  background: var(--hm-surface);
}

.sk-avatar {
  width: 36px;
  height: 36px;
  border-radius: 10px;
  flex-shrink: 0;
}

.sk-list-body {
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.sk-title {
  width: 38%;
  height: 13px;
}

.sk-sub {
  width: 64%;
  height: 11px;
}

.sk-pill {
  width: 64px;
  height: 22px;
  border-radius: 999px;
}

.hm-skeleton.variant-table {
  border-radius: var(--hm-radius);
  border: 1px solid var(--hm-border);
  background: var(--hm-surface);
  overflow: hidden;
}

.sk-table-head,
.sk-table-row {
  display: grid;
  grid-auto-flow: column;
  grid-auto-columns: minmax(0, 1fr);
  gap: 16px;
  align-items: center;
  padding: 13px 16px;
}

.sk-table-head {
  background: var(--hm-surface-2);
  border-bottom: 1px solid var(--hm-border);
}

.sk-table-row + .sk-table-row {
  border-top: 1px solid var(--hm-border-subtle);
}

.sk-th {
  width: 55%;
  height: 11px;
}

.sk-td {
  width: 68%;
  height: 13px;
}

.sk-td.wide {
  width: 86%;
}

@keyframes hm-sk-shimmer {
  0% {
    background-position: 200% 0;
  }
  100% {
    background-position: -200% 0;
  }
}

@media (max-width: 900px) {
  .hm-skeleton.variant-cards {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

@media (prefers-reduced-motion: reduce) {
  .sk-bone {
    animation: none;
    background: var(--hm-subtle);
  }
}
</style>
