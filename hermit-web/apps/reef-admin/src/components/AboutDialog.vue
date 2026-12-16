<script setup lang="ts">
import { Connection, DataLine, Stamp } from '@element-plus/icons-vue'
import HermitMark from '@shared/components/HermitMark.vue'
import { siteMeta } from '../meta'

const open = defineModel<boolean>({ required: true })
</script>

<template>
  <el-dialog v-model="open" title="关于 Hermit" width="460px" append-to-body>
    <div class="about">
      <div class="head">
        <HermitMark variant="reef" :size="44" />
        <div class="title-block">
          <div class="name">Hermit</div>
          <div class="tagline">让存量业务系统安全接入 AI 与 OpenAPI</div>
        </div>
      </div>

      <ul class="highlights">
        <li>
          <el-icon><Connection /></el-icon>
          <div>
            <b>零改造封装 MCP 与 OpenAPI</b>
            <span>通过声明式规则对接老旧系统与多站单点登录</span>
          </div>
        </li>
        <li>
          <el-icon><Stamp /></el-icon>
          <div>
            <b>签名分发与本地托管</b>
            <span>统一审核签名发布、客户端验签安装，凭证只保存在本地</span>
          </div>
        </li>
        <li>
          <el-icon><DataLine /></el-icon>
          <div>
            <b>轻量可观测</b>
            <span>仅聚合调用量、耗时与异常告警，不采集业务内容与敏感数据</span>
          </div>
        </li>
      </ul>

      <div v-if="siteMeta.author" class="author" data-test="about-author">
        <span class="author-label">作者</span>
        <span class="author-value">{{ siteMeta.author }}</span>
      </div>
    </div>

    <template #footer>
      <el-button type="primary" @click="open = false">知道了</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.about {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.head {
  display: flex;
  align-items: center;
  gap: 14px;
}

.title-block {
  min-width: 0;
}

.name {
  font-size: 18px;
  font-weight: 700;
  color: var(--hm-text);
  line-height: 1.25;
}

.tagline {
  margin-top: 2px;
  font-size: 13px;
  color: var(--hm-muted);
}

.intro {
  margin: 0;
  font-size: 13px;
  line-height: 1.7;
  color: var(--hm-text);
}

.highlights {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.highlights li {
  display: flex;
  gap: 10px;
  align-items: flex-start;
  padding: 10px 12px;
  border-radius: 10px;
  background: var(--hm-surface-2);
  border: 1px solid var(--hm-border);
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--hm-muted);
}

.highlights .el-icon {
  flex-shrink: 0;
  margin-top: 2px;
  font-size: 16px;
  color: var(--el-color-primary);
}

.highlights b {
  display: block;
  font-weight: 600;
  color: var(--hm-text);
}

.author {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 12px;
  border-radius: 10px;
  background: var(--el-color-primary-light-9);
  border: 1px solid var(--hm-border);
  font-size: 13px;
}

.author-label {
  color: var(--hm-muted);
  flex-shrink: 0;
}

.author-value {
  color: var(--hm-text);
  font-weight: 600;
  word-break: break-word;
  text-align: right;
}
</style>
