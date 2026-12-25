<script setup lang="ts">
import { computed, ref } from 'vue'

export interface HmSegmentOption<T extends string | number = string> {
  value: T
  label: string
  count?: number
  dot?: 'ok' | 'warn' | 'danger' | 'brand' | 'neutral'
  disabled?: boolean
}

const props = withDefaults(
  defineProps<{
    modelValue: string | number
    options: HmSegmentOption<string | number>[]
    size?: 'sm' | 'md'
    ariaLabel?: string
  }>(),
  {
    size: 'md',
    ariaLabel: undefined,
  },
)

const emit = defineEmits<{
  'update:modelValue': [value: string | number]
  change: [value: string | number]
}>()

const btnRefs = ref<HTMLButtonElement[]>([])

const enabledIndices = computed(() =>
  props.options
    .map((o, i) => (o.disabled ? -1 : i))
    .filter((i) => i >= 0),
)

function select(opt: HmSegmentOption<string | number>) {
  if (opt.disabled || opt.value === props.modelValue) return
  emit('update:modelValue', opt.value)
  emit('change', opt.value)
}

function onKeydown(event: KeyboardEvent, index: number) {
  const list = enabledIndices.value
  if (list.length === 0) return
  const pos = list.indexOf(index)
  let nextIdx: number | undefined
  if (event.key === 'ArrowRight') {
    nextIdx = list[(pos + 1) % list.length]
  } else if (event.key === 'ArrowLeft') {
    nextIdx = list[(pos - 1 + list.length) % list.length]
  } else if (event.key === 'Home') {
    nextIdx = list[0]
  } else if (event.key === 'End') {
    nextIdx = list[list.length - 1]
  }
  if (nextIdx === undefined) return
  event.preventDefault()
  const target = props.options[nextIdx]
  if (target) {
    select(target)
    btnRefs.value[nextIdx]?.focus()
  }
}
</script>

<template>
  <div
    class="hm-segmented"
    :class="`size-${size}`"
    role="tablist"
    :aria-label="ariaLabel"
  >
    <button
      v-for="(opt, idx) in options"
      :key="String(opt.value)"
      :ref="(el) => { if (el) btnRefs[idx] = el as HTMLButtonElement }"
      type="button"
      role="tab"
      class="hm-seg-btn"
      :class="{ active: opt.value === modelValue, disabled: opt.disabled }"
      :aria-selected="opt.value === modelValue"
      :tabindex="opt.value === modelValue ? 0 : -1"
      :disabled="opt.disabled"
      :data-value="String(opt.value)"
      @click="select(opt)"
      @keydown="onKeydown($event, idx)"
    >
      <span v-if="opt.dot" class="hm-seg-dot" :class="`dot-${opt.dot}`" aria-hidden="true" />
      <span class="hm-seg-label">{{ opt.label }}</span>
      <span v-if="opt.count !== undefined" class="hm-seg-count">{{ opt.count }}</span>
    </button>
  </div>
</template>

<style scoped>
.hm-segmented {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  padding: 3px;
  border-radius: 10px;
  background: var(--hm-seg-track);
  border: 1px solid var(--hm-border-subtle);
  max-width: 100%;
  overflow-x: auto;
}

.hm-seg-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  height: 30px;
  padding: 0 12px;
  border: none;
  border-radius: 7.5px;
  background: transparent;
  color: var(--hm-muted);
  font-family: inherit;
  font-size: 13px;
  font-weight: 500;
  line-height: 1;
  white-space: nowrap;
  cursor: pointer;
  transition: background-color 0.16s var(--hm-ease), color 0.16s var(--hm-ease), box-shadow 0.16s var(--hm-ease);
}

.size-sm .hm-seg-btn {
  height: 26px;
  padding: 0 10px;
  font-size: 12px;
  border-radius: 6.5px;
}

.hm-seg-btn:hover:not(:disabled):not(.active) {
  color: var(--hm-text);
}

.hm-seg-btn.active {
  background: var(--hm-seg-active-bg);
  color: var(--hm-seg-active-text);
  font-weight: 600;
  box-shadow: var(--hm-seg-active-shadow);
}

.hm-seg-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.hm-seg-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  flex-shrink: 0;
}

.dot-ok {
  background: var(--hm-success);
}

.dot-warn {
  background: var(--hm-accent);
}

.dot-danger {
  background: var(--hm-danger);
}

.dot-brand {
  background: var(--hm-brand);
}

.dot-neutral {
  background: var(--hm-muted);
}

.hm-seg-count {
  font-size: 11px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
  padding: 1px 6px;
  border-radius: 999px;
  background: color-mix(in srgb, var(--hm-muted) 12%, transparent);
  color: var(--hm-muted);
  line-height: 1.35;
}

.hm-seg-btn.active .hm-seg-count {
  background: var(--el-color-primary-light-9);
  color: var(--el-color-primary);
}
</style>
