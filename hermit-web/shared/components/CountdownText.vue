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

const now = ref(Date.now())
let timer: ReturnType<typeof setInterval> | null = null

const targetMs = computed(() => (props.expiresAt ? Date.parse(props.expiresAt) : Number.NaN))
const remainingSec = computed(() => {
  if (!Number.isFinite(targetMs.value)) return null
  return Math.max(0, Math.floor((targetMs.value - now.value) / 1000))
})

function syncTimer() {
  const active = Number.isFinite(targetMs.value) && (remainingSec.value ?? 0) > 0 && document.visibilityState !== 'hidden'
  if (active && timer === null) {
    now.value = Date.now()
    timer = window.setInterval(() => {
      now.value = Date.now()
      if ((remainingSec.value ?? 0) <= 0) {
        stopTimer()
      }
    }, 1000)
  } else if (!active && timer !== null) {
    stopTimer()
  }
}

function stopTimer() {
  if (timer !== null) {
    window.clearInterval(timer)
    timer = null
  }
}

function onVisibility() {
  if (document.visibilityState === 'visible') {
    now.value = Date.now()
  }
  syncTimer()
}

watch(() => props.expiresAt, () => {
  now.value = Date.now()
  syncTimer()
})

onMounted(() => {
  document.addEventListener('visibilitychange', onVisibility)
  syncTimer()
})

onBeforeUnmount(() => {
  document.removeEventListener('visibilitychange', onVisibility)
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
