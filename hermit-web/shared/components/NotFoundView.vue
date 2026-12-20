<script setup lang="ts">
import { useRoute, useRouter } from 'vue-router'
import HermitMark from './HermitMark.vue'

const props = withDefaults(defineProps<{ home: string; homeLabel: string; mark?: 'crab' | 'reef' }>(), {
  mark: 'crab',
})
const route = useRoute()
const router = useRouter()
</script>

<template>
  <div class="hm-card not-found-card">
    <el-result icon="warning" title="页面不存在" :sub-title="`未找到 ${route.fullPath}`">
      <template #icon>
        <HermitMark :variant="props.mark" :size="88" :tile="false" intro />
      </template>
      <template #extra>
        <el-button type="primary" @click="router.push(props.home)">{{ homeLabel }}</el-button>
      </template>
    </el-result>
  </div>
</template>

<style scoped>
.not-found-card {
  max-width: 560px;
  margin: 36px auto;
  padding: 28px 24px;
}
</style>
