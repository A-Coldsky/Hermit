<script setup lang="ts">
import { Delete, Download, Refresh, Upload } from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { computed, onMounted, reactive, ref } from 'vue'
import PageHeader from '@shared/components/PageHeader.vue'
import TimeText from '@shared/components/TimeText.vue'
import { ApiError } from '@shared/http'
import { copyText, notifyError } from '@shared/format'
import { useNarrow } from '@shared/narrow'
import { api, type FileStageSettings, type FileStageView, type StagedFile } from '../api'

const narrow = useNarrow()
const MIB = 1024 * 1024
const loading = ref(true)
const loadFailed = ref(false)
const saving = ref(false)
const uploading = ref(false)
const downloadingIds = reactive<Record<string, boolean>>({})
const view = ref<FileStageView | null>(null)
const fileInput = ref<HTMLInputElement>()
/** 页面上按分钟和 MiB 填，保存时换算成秒和字节。 */
const draft = reactive({ ttlMinutes: 60, maxFileMib: 50, maxTotalMib: 1024 })

const changed = computed(() => {
  const saved = view.value?.settings
  return !!saved && (
    saved.ttlSeconds !== draft.ttlMinutes * 60
    || saved.maxFileBytes !== draft.maxFileMib * MIB
    || saved.maxTotalBytes !== draft.maxTotalMib * MIB
  )
})

const usagePercent = computed(() => {
  const v = view.value
  if (!v || !v.settings.maxTotalBytes) return 0
  return Math.min(100, Math.round((v.usage.bytes / v.settings.maxTotalBytes) * 100))
})

function size(bytes: number): string {
  if (bytes >= MIB) return `${(bytes / MIB).toFixed(1)} MiB`
  if (bytes >= 1024) return `${(bytes / 1024).toFixed(1)} KiB`
  return `${bytes} 字节`
}

function fill(settings: FileStageSettings) {
  draft.ttlMinutes = Math.max(1, Math.round(settings.ttlSeconds / 60))
  draft.maxFileMib = Math.max(1, Math.round(settings.maxFileBytes / MIB))
  draft.maxTotalMib = Math.max(1, Math.round(settings.maxTotalBytes / MIB))
}

async function load() {
  loading.value = true
  try {
    const loaded = await api.files()
    view.value = { settings: loaded.settings, usage: loaded.usage, files: loaded.files ?? [] }
    fill(loaded.settings)
    loadFailed.value = false
  } catch (error) {
    loadFailed.value = true
    notifyError(error)
  } finally {
    loading.value = false
  }
}

async function save() {
  saving.value = true
  try {
    await api.updateFileSettings({
      ttlSeconds: draft.ttlMinutes * 60,
      maxFileBytes: draft.maxFileMib * MIB,
      maxTotalBytes: draft.maxTotalMib * MIB,
    })
    ElMessage.success('已保存')
    await load()
  } catch (error) {
    notifyError(error)
  } finally {
    saving.value = false
  }
}

async function picked(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file) return
  uploading.value = true
  try {
    const staged = await api.uploadFile(file)
    await copyText(staged.fileId, 'fileId 已复制，把它交给 Agent 填进文件参数')
    await load()
  } catch (error) {
    notifyError(error)
  } finally {
    uploading.value = false
  }
}

async function download(file: StagedFile) {
  if (downloadingIds[file.fileId]) return
  downloadingIds[file.fileId] = true
  try {
    const blob = await api.downloadFile(file.fileId)
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.download = file.name || file.fileId
    document.body.appendChild(link)
    link.click()
    link.remove()
    window.setTimeout(() => URL.revokeObjectURL(url), 10_000)
  } catch (error) {
    notifyError(error)
    if (error instanceof ApiError && error.status === 404) {
      void load()
    }
  } finally {
    delete downloadingIds[file.fileId]
  }
}

async function remove(file: StagedFile) {
  try {
    await ElMessageBox.confirm(`删除后用到「${file.name}」的调用和下载链接都会失败。`, '删除这个文件？', {
      confirmButtonText: '删除',
      cancelButtonText: '取消',
      type: 'warning',
    })
  } catch {
    return
  }
  try {
    await api.deleteFile(file.fileId)
    await load()
  } catch (error) {
    notifyError(error)
  }
}

onMounted(load)
</script>

<template>
  <div v-loading="loading" class="files">
    <PageHeader
      title="文件暂存区"
      description="能力下载或待上传的临时文件；到期自动删除，重启清空"
    >
      <el-button :icon="Refresh" @click="load">刷新</el-button>
      <el-button type="primary" :icon="Upload" :loading="uploading" data-test="file-upload" @click="fileInput?.click()">
        上传文件
      </el-button>
      <input ref="fileInput" type="file" hidden data-test="file-input" @change="picked" />
    </PageHeader>

    <el-alert
      v-if="loadFailed"
      type="error"
      show-icon
      :closable="false"
      :title="view ? '文件暂存区刷新失败，下面是上一次读到的内容' : '文件暂存区读取失败'"
      data-test="files-load-failed"
    >
      <el-button size="small" :loading="loading" @click="load">重试</el-button>
    </el-alert>

    <div class="hm-card">
      <div class="hm-card-title">
        <span>暂存文件</span>
        <span v-if="view" class="hm-muted usage" data-test="file-usage">
          {{ view.usage.files }} 个，共 {{ size(view.usage.bytes) }} / {{ size(view.settings.maxTotalBytes) }}
        </span>
      </div>
      <div v-if="view" class="usage-bar-track" :title="`已使用 ${usagePercent}%`">
        <div
          class="usage-bar-fill"
          :class="{ warn: usagePercent >= 80, danger: usagePercent >= 95 }"
          :style="{ width: `${usagePercent}%` }"
        />
      </div>
      <el-table :data="view?.files ?? []" row-key="fileId">
        <template #empty>{{ loading ? '' : loadFailed ? '没有读到文件列表' : '暂存区是空的' }}</template>
        <el-table-column label="文件名" min-width="180">
          <template #default="{ row }"><span class="file-name" :title="row.name">{{ row.name }}</span></template>
        </el-table-column>
        <el-table-column label="fileId" min-width="220">
          <template #default="{ row }">
            <button type="button" class="id mono" title="复制 fileId" @click="copyText(row.fileId, 'fileId 已复制')">
              {{ row.fileId }}
            </button>
          </template>
        </el-table-column>
        <el-table-column label="大小" width="110">
          <template #default="{ row }">{{ size(row.size) }}</template>
        </el-table-column>
        <el-table-column label="可见范围" width="170">
          <template #default="{ row }">
            {{ row.shared ? '所有 API Key' : row.apiKeyId === '__console_trial__' ? '控制台试跑（仅控制台）' : '创建它的 Key' }}
          </template>
        </el-table-column>
        <el-table-column label="到期" width="230">
          <template #default="{ row }"><TimeText :value="row.expiresAt" /></template>
        </el-table-column>
        <el-table-column label="操作" width="108" align="right" :fixed="narrow ? false : 'right'">
          <template #default="{ row }">
            <div class="row-actions">
              <el-button
                link
                type="primary"
                :icon="Download"
                :loading="Boolean(downloadingIds[row.fileId])"
                :aria-label="`下载 ${row.name}`"
                title="下载"
                data-test="file-download"
                @click="download(row)"
              />
              <el-button
                link
                type="danger"
                :icon="Delete"
                :aria-label="`删除 ${row.name}`"
                title="删除"
                data-test="file-delete"
                @click="remove(row)"
              />
            </div>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <div class="hm-card" data-test="file-settings">
      <div class="hm-card-title"><span>配额与有效期</span></div>
      <div class="settings-row">
        <label class="field">
          <span class="hm-muted">有效期（分钟）</span>
          <el-input-number v-model="draft.ttlMinutes" :min="1" :max="10080" controls-position="right" data-test="file-ttl" />
        </label>
        <label class="field">
          <span class="hm-muted">单个文件上限（MiB）</span>
          <el-input-number v-model="draft.maxFileMib" :min="1" :max="1024" controls-position="right" data-test="file-max" />
        </label>
        <label class="field">
          <span class="hm-muted">总容量（MiB）</span>
          <el-input-number v-model="draft.maxTotalMib" :min="1" :max="102400" controls-position="right" data-test="file-total" />
        </label>
        <el-button type="primary" :disabled="!changed" :loading="saving" data-test="file-save" @click="save">保存</el-button>
      </div>
      <p class="hm-muted hint">
        新有效期仅对之后存入的文件生效。下载链接自带令牌，有效期内免 API Key 可下载；文件内容不脱敏，记录仅留元信息。
      </p>
    </div>
  </div>
</template>

<style scoped>
/* 长文件名最多两行，完整名字在悬停提示里。 */
.file-name {
  display: -webkit-box;
  -webkit-box-orient: vertical;
  -webkit-line-clamp: 2;
  overflow: hidden;
  word-break: break-all;
}
.files {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.files .hm-card + .hm-card {
  margin-top: 0;
}

.settings-row {
  display: flex;
  align-items: flex-end;
  gap: 20px;
  flex-wrap: wrap;
}

.field {
  display: flex;
  flex-direction: column;
  gap: 6px;
  font-size: 12.5px;
}

.hint {
  margin: 12px 0 0;
  font-size: 12.5px;
  line-height: 1.6;
}

.usage {
  font-weight: 400;
  font-size: 12.5px;
}

.usage-bar-track {
  height: 5px;
  border-radius: 999px;
  background: var(--hm-bar-track);
  overflow: hidden;
  margin-bottom: 14px;
}

.usage-bar-fill {
  height: 100%;
  border-radius: 999px;
  background: var(--el-color-primary);
  transition: width 0.25s var(--hm-ease);
}

.usage-bar-fill.warn {
  background: var(--hm-accent);
}

.usage-bar-fill.danger {
  background: var(--hm-danger);
}

.id {
  padding: 0;
  border: 0;
  background: none;
  color: inherit;
  cursor: pointer;
  text-align: left;
  word-break: break-all;
}

.id:hover {
  color: var(--el-color-primary);
}

.row-actions {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}
</style>
