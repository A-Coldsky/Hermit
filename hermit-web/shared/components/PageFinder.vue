<script setup lang="ts">
import { Search } from '@element-plus/icons-vue'
import { computed, nextTick, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import type { NavItem } from './AppLayout.vue'

// 只索引当前角色已有的导航。无额外请求，也不读取本机业务数据。
const props = defineProps<{ items: NavItem[] }>()
const router = useRouter()
const dialog = ref<HTMLDialogElement>()
const input = ref<HTMLInputElement>()
const visible = ref(false)
const query = ref('')
const index = ref(0)
const matches = computed(() => {
  const words = query.value.toLowerCase().trim().split(/\s+/)
  return props.items.filter(item => {
    const text = [item.label, item.section, item.to].join(' ').toLowerCase()
    return words.every(word => text.includes(word))
  })
})
watch(query, () => { index.value = 0 })
watch(() => props.items, () => { index.value = 0 })

function show() {
  const el = dialog.value
  if (!el || el.open) return
  query.value = ''
  index.value = 0
  visible.value = true
  el.showModal()
  input.value?.focus()
}

async function move(delta: number) {
  const count = matches.value.length
  if (!count) return
  index.value = (index.value + count + delta) % count
  await nextTick()
  dialog.value?.querySelector('[aria-selected="true"]')?.scrollIntoView?.({ block: 'nearest' })
}

function go(item?: NavItem) {
  if (!item) return
  dialog.value?.close()
  void router.push(item.to)
}

defineExpose({ show })
</script>

<template>
  <dialog ref="dialog" aria-label="快速跳转" @close="visible = false" @click.self="dialog?.close()">
    <div class="finder">
      <div class="field">
        <el-icon :size="20"><Search /></el-icon>
        <input
          ref="input" v-model="query" autofocus autocomplete="off" role="combobox" aria-label="查找页面"
          aria-expanded="true" aria-controls="hm-pages" :aria-activedescendant="matches.length ? 'hm-page-' + index : undefined"
          placeholder="查找页面或输入路径"
          @keydown.down.prevent="move(1)" @keydown.up.prevent="move(-1)"
          @keydown.enter.prevent="!$event.isComposing && go(matches[index])"
        />
        <button aria-label="关闭快速跳转" @click="dialog?.close()">Esc</button>
      </div>
      <div v-if="visible" id="hm-pages" role="listbox" aria-label="可访问页面" class="results">
        <div
          v-for="(item, i) in matches" :id="'hm-page-' + i" :key="item.to" role="option"
          :aria-selected="index === i" @click="go(item)" @mousemove="index = i"
        >
          <el-icon :size="17"><component :is="item.icon" /></el-icon>
          {{ item.label }}
          <span>{{ item.section }}</span>
        </div>
        <p v-if="!matches.length">没有匹配的页面</p>
      </div>
    </div>
  </dialog>
</template>

<style scoped>
dialog {
  margin: 12vh auto auto;
  padding: 0;
  width: min(510px, 92vw);
  border-radius: var(--hm-radius);
  border: 1px solid var(--hm-border);
  background: var(--hm-surface);
  color: var(--hm-text);
  box-shadow: var(--hm-shadow-lg);
}
dialog::backdrop { background: rgb(7 19 32 / 42%); }
.field, [role=option] { display: flex; align-items: center; gap: 12px; }
.field { padding: 15px 18px; border-bottom: 1px solid var(--hm-border); color: var(--hm-muted); }
input { flex: 1; min-width: 0; font: inherit; font-size: 16px; background: none; border: 0; color: var(--hm-text); outline: none; }
button { padding: 4px 7px; background: var(--hm-subtle); border: 1px solid var(--hm-border); border-radius: 6px; color: inherit; cursor: pointer; }
.results { padding: 8px; max-height: 55vh; overflow-y: auto; }
[role=option] { cursor: pointer; padding: 12px; border-radius: 8px; }
[role=option] span { margin-left: auto; font-size: 12px; color: var(--hm-muted); }
[aria-selected=true] { background: var(--el-color-primary-light-9); color: var(--el-color-primary); }
p { text-align: center; padding: 12px; color: var(--hm-muted); }
</style>
