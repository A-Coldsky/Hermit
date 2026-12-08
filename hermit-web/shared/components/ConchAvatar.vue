<script setup lang="ts">
import { computed, inject, ref, watch } from 'vue'
import { CONCH_ICON_LOADER } from '../conch-icon'

/** 头像只表示这一个规则包；有自定义图标时展示位图，加载中或无图标时回退到彩色首字。 */
const props = defineProps<{
  name: string
  title?: string
  size?: number
  iconPath?: string | null
  iconHash?: string | null
  /** 本地待上传文件的直接预览地址（objectURL）；优先于 iconPath/iconHash。 */
  src?: string | null
}>()

const loader = inject(CONCH_ICON_LOADER, null)
const palette = ['#0f766e', '#1d4ed8', '#7c3aed', '#b45309', '#be185d', '#0369a1', '#4d7c0f']

const color = computed(() => {
  let hash = 0
  for (const ch of props.name) {
    hash = (hash * 31 + ch.charCodeAt(0)) >>> 0
  }
  return palette[hash % palette.length]
})

const letter = computed(() => (props.title?.trim() || props.name).slice(0, 1).toUpperCase())

const resolvedUrl = ref<string | null>(null)
const broken = ref(false)
let seq = 0

watch(
  () => [props.src, props.iconPath, props.iconHash] as const,
  ([direct, path, hash]) => {
    const current = ++seq
    broken.value = false
    if (direct) {
      resolvedUrl.value = direct
      return
    }
    if (!path || !hash || !loader) {
      resolvedUrl.value = null
      return
    }
    const cached = loader.peek(path, hash)
    if (cached) {
      resolvedUrl.value = cached
      return
    }
    resolvedUrl.value = null
    void loader.load(path, hash).then((url) => {
      if (current === seq) {
        resolvedUrl.value = url
      }
    })
  },
  { immediate: true },
)

const imageSrc = computed(() => (!broken.value ? resolvedUrl.value : null))
</script>

<template>
  <span
    class="avatar"
    :class="{ 'has-image': Boolean(imageSrc) }"
    aria-hidden="true"
    :style="{
      '--tint': color,
      width: `${size ?? 40}px`,
      height: `${size ?? 40}px`,
      fontSize: `${Math.round((size ?? 40) * 0.42)}px`,
    }"
  >
    <img
      v-if="imageSrc"
      :src="imageSrc"
      alt=""
      class="avatar-img"
      decoding="async"
      draggable="false"
      data-test="conch-avatar-img"
      @error="broken = true"
    />
    <template v-else>{{ letter }}</template>
  </span>
</template>

<style scoped>
.avatar {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  border-radius: 11px;
  font-weight: 700;
  color: var(--tint);
  background: var(--hm-subtle);
  background: color-mix(in srgb, var(--tint) 13%, var(--hm-surface));
  box-shadow: inset 0 0 0 1px var(--hm-border);
  box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--tint) 12%, transparent);
  overflow: hidden;
}

.avatar.has-image {
  background: var(--hm-surface);
  box-shadow: inset 0 0 0 1px var(--hm-border);
}

.avatar-img {
  width: 100%;
  height: 100%;
  object-fit: contain;
  display: block;
}

:global(html.dark) .avatar {
  color: var(--hm-text);
  color: color-mix(in srgb, var(--tint) 45%, #ffffff);
  background: var(--hm-surface-2);
  background: color-mix(in srgb, var(--tint) 28%, var(--hm-surface));
}

:global(html.dark) .avatar.has-image {
  background: var(--hm-surface-2);
  box-shadow: inset 0 0 0 1px var(--hm-border);
}
</style>
