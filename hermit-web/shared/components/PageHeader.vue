<script setup lang="ts">
defineProps<{ title: string; description?: string }>()
</script>

<template>
  <div class="page-header">
    <div class="head">
      <div class="crumbs"><slot name="crumbs" /></div>
      <div class="title-row">
        <slot name="icon" />
        <div class="text">
          <h1>{{ title }}<slot name="badge" /></h1>
          <p v-if="description" class="hm-muted">{{ description }}</p>
        </div>
      </div>
    </div>
    <div class="actions"><slot /></div>
  </div>
</template>

<style scoped>
.page-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 20px;
  flex-wrap: wrap;
}

/* 窄屏（375 宽）时标题、徽标和说明都要能换行，不把页面撑出横向滚动。 */
.head,
.title-row,
.text {
  min-width: 0;
  max-width: 100%;
}

.head {
  flex: 1 1 220px;
}

h1 {
  margin: 0;
  font-size: clamp(22px, 2vw, 27px);
  font-weight: 700;
  letter-spacing: -0.025em;
  line-height: 1.28;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px 10px;
  overflow-wrap: anywhere;
  color: var(--hm-text);
}

.title-row {
  display: flex;
  align-items: center;
  gap: 13px;
}

p {
  margin: 5px 0 0;
  font-size: 13px;
  line-height: 1.55;
  overflow-wrap: anywhere;
}

.crumbs:empty {
  display: none;
}

.crumbs {
  overflow-wrap: anywhere;
  margin-bottom: 7px;
  font-size: 12px;
  color: var(--hm-muted);
}

.actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.actions :deep(.el-button + .el-button) {
  margin-left: 0;
}

.actions :deep(.el-button:not(.el-button--small, .is-link, .is-text)) {
  min-height: 36px;
  font-size: 13px;
  gap: 3px;
}

@media (max-width: 580px) {
  .page-header { gap: 12px; margin-bottom: 16px; }
  .actions { max-width: 100%; }
  .actions :deep(.el-button) { padding-inline: 11px; }
}
</style>
