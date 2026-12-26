<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'

const props = withDefaults(
  defineProps<{
    expiresAt: string | null | undefined
    expiredText?: string
    prefix?: string
    suffix?: string
  }>(),
  {
    expiredText: '已过期，请刷新',
    prefix: '',
    suffix: '',
  },
)

const emit = defineEmits<{ expired: [] }>()
const now = ref(Date.now())
let timer: number | null = null

const targetMs = computed(() => (props.expiresAt ? Date.parse(props.expiresAt) : Number.NaN))
const remainingSec = computed(() => {
  if (!Number.isFinite(targetMs.value)) return null
  return Math.max(0, Math.ceil((targetMs.value - now.value) / 1000))
})

function syncTimer() {
  stopTimer()
  now.value = Date.now()
  const remaining = targetMs.value - now.value
  if (!Number.isFinite(remaining)) return
  if (remaining <= 0) {
    emit('expired')
  } else if (!document.hidden) {
    // 对齐下一次秒数变化，最后一次在截止时刻触发。
    timer = window.setTimeout(syncTimer, remaining % 1000 || 1000)
  }
}

function stopTimer() {
  if (timer !== null) {
    window.clearTimeout(timer)
    timer = null
  }
}

watch(() => props.expiresAt, syncTimer)

onMounted(() => {
  document.addEventListener('visibilitychange', syncTimer)
  syncTimer()
})

onBeforeUnmount(() => {
  document.removeEventListener('visibilitychange', syncTimer)
  stopTimer()
})

const label = computed(() => {
  const sec = remainingSec.value
  if (sec === null) return ''
  if (sec <= 0) return props.expiredText
  const m = Math.floor(sec / 60)
  const s = sec % 60
  const text = m > 0 ? `${m} 分 ${s.toString().padStart(2, '0')} 秒` : `${s} 秒`
  return `${props.prefix}${text}${props.suffix}`
})
</script>

<template>
  <span v-if="label" class="hm-num" :class="{ expired: remainingSec !== null && remainingSec <= 0 }">{{ label }}</span>
</template>
