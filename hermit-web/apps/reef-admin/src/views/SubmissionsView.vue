<script setup lang="ts">
import {
  Check,
  Close,
  CopyDocument,
  Delete,
  Document,
  Picture,
  Refresh,
  Upload,
  UploadFilled,
  View,
} from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox, type UploadFile } from 'element-plus'
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import ConchAvatar from '@shared/components/ConchAvatar.vue'
import JsonBlock from '@shared/components/JsonBlock.vue'
import MarkdownView from '@shared/components/MarkdownView.vue'
import PageHeader from '@shared/components/PageHeader.vue'
import TimeText from '@shared/components/TimeText.vue'
import {
  ICON_ACCEPT,
  reefConchIconPath as conchIconPath,
  reefSubmissionIconPath as submissionIconPath,
  validateIconFileClient,
} from '@shared/conch-icon'
import { copyText, errorText, notifyError, relativeTime } from '@shared/format'
import { ApiError } from '@shared/http'
import { useNarrow } from '@shared/narrow'
import {
  api,
  type SubmissionDetail,
  type SubmissionStatus,
  type SubmissionSummary,
  type ValidationIssue,
} from '../api'
import { isAdmin, session } from '../auth'
import DiffSummary from '../components/DiffSummary.vue'
import DriverBadge from '../components/DriverBadge.vue'
import IssueList from '../components/IssueList.vue'
import { submissionStatusLabels } from '../labels'
import { refreshPendingSubmissions } from '../submissions'

const narrow = useNarrow()
const loading = ref(true)
const loadFailed = ref(false)
const filter = ref<'ALL' | SubmissionStatus>('ALL')
const items = ref<SubmissionSummary[]>([])
const pendingBadge = ref(0)
let listSeq = 0
let detailSeq = 0
let yamlSeq = 0

// 提交弹窗状态
const submitOpen = ref(false)
const submitting = ref(false)
const selectedFile = ref<File | null>(null)
const selectedFileName = ref('')
const selectedIconFile = ref<File | null>(null)
const selectedIconName = ref('')
const selectedIconPreview = ref<string | null>(null)
const iconPickerRef = ref<HTMLInputElement | null>(null)
const submitNote = ref('')
const submitReadme = ref('')
const submitReadmeMode = ref<'write' | 'preview'>('write')
const submitFailure = ref<{ message: string; errors: ValidationIssue[]; warnings: ValidationIssue[] } | null>(null)

// 详情抽屉状态
const drawerOpen = ref(false)
const detailLoading = ref(false)
const detail = ref<SubmissionDetail | null>(null)
const submissionReadmeLoading = ref(false)
const submissionReadmeFailed = ref(false)
const submissionReadmeText = ref('')
const yamlVisible = ref(false)
const yamlLoading = ref(false)
const yamlContent = ref('')
const reviewComment = ref('')
const reviewError = ref('')
const actionBusy = ref(false)

const pageTitle = computed(() => (isAdmin.value ? '规则审批' : '规则提交'))
const pageDesc = computed(() =>
  isAdmin.value
    ? '审核成员提交的规则包，批准后签名发布'
    : '提交本地规则包供管理员审核发布',
)

function statusTagType(status: SubmissionStatus): 'warning' | 'success' | 'danger' | 'info' {
  if (status === 'PENDING') return 'warning'
  if (status === 'APPROVED') return 'success'
  if (status === 'REJECTED') return 'danger'
  return 'info'
}

function canWithdraw(row: { status: SubmissionStatus; submittedBy: string }): boolean {
  return row.status === 'PENDING' && row.submittedBy === session.user
}

function issuesOf(data: unknown, key: 'errors' | 'warnings'): ValidationIssue[] {
  if (data && typeof data === 'object' && Array.isArray((data as Record<string, unknown>)[key])) {
    return (data as Record<string, ValidationIssue[]>)[key]
  }
  return []
}

function parseIssue(data: unknown): ValidationIssue[] {
  if (data && typeof data === 'object' && 'message' in data && !('errors' in data)) {
    const d = data as { path?: string | null; message: string }
    return [{ code: 'PARSE_ERROR', path: d.path ?? '', message: d.message }]
  }
  return []
}

function clearSelectedIcon() {
  if (selectedIconPreview.value && typeof URL.revokeObjectURL === 'function') {
    URL.revokeObjectURL(selectedIconPreview.value)
  }
  selectedIconFile.value = null
  selectedIconName.value = ''
  selectedIconPreview.value = null
}

watch(submitOpen, (open) => {
  if (!open) {
    clearSelectedIcon()
  }
})

onBeforeUnmount(() => {
  clearSelectedIcon()
})

async function load() {
  const seq = ++listSeq
  const currentFilter = filter.value
  loading.value = true
  try {
    const rows = await api.submissions(currentFilter)
    if (seq !== listSeq) return
    items.value = rows
    if (currentFilter === 'ALL' || currentFilter === 'PENDING') {
      pendingBadge.value = rows.filter((r) => r.status === 'PENDING').length
    }
    loadFailed.value = false
    void refreshPendingSubmissions()
  } catch (error) {
    if (seq !== listSeq) return
    loadFailed.value = true
    notifyError(error)
  } finally {
    if (seq === listSeq) loading.value = false
  }
}

function openSubmitDialog() {
  selectedFile.value = null
  selectedFileName.value = ''
  clearSelectedIcon()
  submitNote.value = ''
  submitReadme.value = ''
  submitReadmeMode.value = 'write'
  submitFailure.value = null
  submitOpen.value = true
}

function onFileChange(file: UploadFile) {
  if (!file.raw) return
  selectedFile.value = file.raw
  selectedFileName.value = file.name
  submitFailure.value = null
}

function triggerSubmitIconPicker() {
  iconPickerRef.value?.click()
}

function onSubmitIconSelected(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file) return
  const problem = validateIconFileClient(file)
  if (problem) {
    ElMessage.warning(problem)
    return
  }
  clearSelectedIcon()
  selectedIconFile.value = file
  selectedIconName.value = file.name
  if (typeof URL.createObjectURL === 'function') {
    selectedIconPreview.value = URL.createObjectURL(file)
  }
  submitFailure.value = null
}

async function doSubmit() {
  if (!selectedFile.value) {
    submitFailure.value = { message: '请先选择要提交的规则包文件（.yaml / .yml / .zip）', errors: [], warnings: [] }
    return
  }
  if (submitNote.value.trim().length > 500) {
    submitFailure.value = { message: '提交说明不能超过 500 个字符', errors: [], warnings: [] }
    return
  }
  submitting.value = true
  submitFailure.value = null
  try {
    const created = submitReadme.value.trim()
      ? await api.submitConch(selectedFile.value, submitNote.value, selectedIconFile.value, submitReadme.value)
      : await api.submitConch(selectedFile.value, submitNote.value, selectedIconFile.value)
    ElMessage.success(`已提交 ${created.conch} v${created.version}，等待管理员审批`)
    submitOpen.value = false
    await load()
    openDetailFromValue(created)
  } catch (error) {
    if (error instanceof ApiError && error.status === 422) {
      const errors = [...issuesOf(error.data, 'errors'), ...parseIssue(error.data)]
      const warnings = issuesOf(error.data, 'warnings')
      submitFailure.value = {
        message: errors.length ? '规则包校验未通过，修正以下问题后重新提交' : errorText(error),
        errors,
        warnings,
      }
    } else {
      submitFailure.value = { message: errorText(error), errors: [], warnings: [] }
    }
  } finally {
    submitting.value = false
  }
}

async function loadSubmissionReadme(sub: SubmissionDetail) {
  submissionReadmeText.value = ''
  submissionReadmeFailed.value = false
  if (!sub.readmeSha256) return
  submissionReadmeLoading.value = true
  try {
    const res = await api.submissionReadme(sub.id)
    if (detail.value?.id === sub.id) {
      submissionReadmeText.value = res.markdown ?? ''
      submissionReadmeFailed.value = false
    }
  } catch {
    if (detail.value?.id === sub.id) {
      submissionReadmeText.value = ''
      submissionReadmeFailed.value = true
    }
  } finally {
    if (detail.value?.id === sub.id) {
      submissionReadmeLoading.value = false
    }
  }
}

function openDetailFromValue(value: SubmissionDetail) {
  detailSeq += 1
  yamlSeq += 1
  detail.value = value
  submissionReadmeFailed.value = false
  yamlVisible.value = false
  yamlContent.value = ''
  reviewComment.value = ''
  reviewError.value = ''
  drawerOpen.value = true
  void loadSubmissionReadme(value)
}

async function openDetail(id: number) {
  const seq = ++detailSeq
  yamlSeq += 1
  drawerOpen.value = true
  detailLoading.value = true
  detail.value = null
  submissionReadmeText.value = ''
  submissionReadmeFailed.value = false
  yamlVisible.value = false
  yamlContent.value = ''
  reviewComment.value = ''
  reviewError.value = ''
  try {
    const loaded = await api.submission(id)
    if (seq !== detailSeq) return
    detail.value = loaded
    void loadSubmissionReadme(loaded)
  } catch (error) {
    if (seq !== detailSeq) return
    notifyError(error)
    drawerOpen.value = false
  } finally {
    if (seq === detailSeq) detailLoading.value = false
  }
}

async function loadYaml() {
  if (!detail.value) return
  if (yamlVisible.value) {
    yamlVisible.value = false
    return
  }
  yamlVisible.value = true
  if (yamlContent.value) return
  const seq = ++yamlSeq
  const targetId = detail.value.id
  yamlLoading.value = true
  try {
    const text = await api.submissionYaml(targetId)
    if (seq !== yamlSeq || detail.value?.id !== targetId) return
    yamlContent.value = text
  } catch (error) {
    if (seq !== yamlSeq) return
    notifyError(error)
    yamlVisible.value = false
  } finally {
    if (seq === yamlSeq) yamlLoading.value = false
  }
}

async function withdraw(id: number, label: string) {
  try {
    await ElMessageBox.confirm(`确认撤回 ${label} 的审批提交？撤回后可以重新修改并提交。`, '撤回提交', {
      confirmButtonText: '撤回',
      cancelButtonText: '取消',
      type: 'warning',
    })
  } catch {
    return
  }
  actionBusy.value = true
  try {
    const updated = await api.withdrawSubmission(id)
    ElMessage.success('已撤回该提交')
    if (detail.value?.id === id) {
      detail.value = updated
    }
    await load()
  } catch (error) {
    notifyError(error)
  } finally {
    actionBusy.value = false
  }
}

async function approve() {
  if (!detail.value) return
  const current = detail.value
  const addedCreds = current.diff?.newRequiredCredentials ?? []
  const credHint = addedCreds.length
    ? `该版本新增必填凭证：${addedCreds.join('、')}。`
    : ''
  try {
    await ElMessageBox.confirm(
      `批准后将立即用 Reef 私钥签名并发布 ${current.conch} v${current.version} 到正式目录。${credHint}`,
      '批准并发布规则包',
      { confirmButtonText: '批准并发布', cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    return
  }
  reviewError.value = ''
  actionBusy.value = true
  try {
    const updated = await api.approveSubmission(current.id, reviewComment.value.trim() || undefined)
    detail.value = updated
    ElMessage.success(`${updated.conch} v${updated.version} 已批准并正式发布`)
    await load()
  } catch (error) {
    if (error instanceof ApiError && error.data && typeof error.data === 'object') {
      const errs = (error.data as { errors?: ValidationIssue[] }).errors
      if (Array.isArray(errs) && errs.length) {
        reviewError.value = errs.map((e) => (e.path ? `${e.path}：${e.message}` : e.message)).join('；')
      }
    }
    notifyError(error)
  } finally {
    actionBusy.value = false
  }
}

async function reject() {
  if (!detail.value) return
  const comment = reviewComment.value.trim()
  if (!comment) {
    reviewError.value = '驳回提交时请填写驳回原因，方便提交人修改后重新提交'
    return
  }
  if (comment.length > 500) {
    reviewError.value = '驳回原因不能超过 500 个字符'
    return
  }
  reviewError.value = ''
  actionBusy.value = true
  try {
    const updated = await api.rejectSubmission(detail.value.id, comment)
    detail.value = updated
    ElMessage.success('已驳回该提交')
    await load()
  } catch (error) {
    notifyError(error)
  } finally {
    actionBusy.value = false
  }
}

onMounted(load)
</script>

<template>
  <div>
    <PageHeader :title="pageTitle" :description="pageDesc">
      <el-button :icon="Refresh" @click="load">刷新</el-button>
      <el-button type="primary" :icon="Upload" data-test="open-submit-btn" @click="openSubmitDialog">
        提交规则包
      </el-button>
    </PageHeader>

    <el-alert
      v-if="loadFailed"
      type="error"
      show-icon
      :closable="false"
      class="gap"
      title="读取审批列表失败，请重试"
    >
      <el-button size="small" :loading="loading" @click="load">重试</el-button>
    </el-alert>

    <div class="hm-card">
      <div class="hm-toolbar">
        <el-radio-group v-model="filter" size="small" data-test="status-filter" @change="load">
          <el-radio-button value="ALL">全部</el-radio-button>
          <el-radio-button value="PENDING">待审批<template v-if="pendingBadge > 0">（{{ pendingBadge }}）</template></el-radio-button>
          <el-radio-button value="APPROVED">已批准发布</el-radio-button>
          <el-radio-button value="REJECTED">已驳回</el-radio-button>
          <el-radio-button value="WITHDRAWN">已撤回</el-radio-button>
        </el-radio-group>
        <span class="spacer" />
        <span class="hm-muted">共 {{ items.length }} 条</span>
      </div>

      <el-table
        v-loading="loading"
        :data="items"
        row-key="id"
        row-class-name="clickable"
        data-test="submissions-table"
        @row-click="(row: SubmissionSummary) => openDetail(row.id)"
      >
        <template #empty>
          {{
            loading || loadFailed
              ? ''
              : filter === 'PENDING'
                ? '当前没有待审批的规则提交'
                : '暂无规则提交记录'
          }}
        </template>
        <el-table-column prop="id" label="#" width="68" />
        <el-table-column label="规则包" min-width="220">
          <template #default="{ row }">
            <div class="sub-conch-row">
              <ConchAvatar
                :name="row.conch"
                :title="row.title"
                :size="32"
                :icon-path="row.iconSha256 ? submissionIconPath(row.id) : conchIconPath(row.conch)"
                :icon-hash="row.iconSha256"
              />
              <div>
                <div class="conch-cell">
                  <span class="mono">{{ row.conch }}</span>
                  <el-tag size="small" effect="plain" class="mono">v{{ row.version }}</el-tag>
                  <DriverBadge :driver="row.driver" />
                  <el-tag v-if="row.iconSha256" size="small" type="info" effect="plain" data-test="submission-has-icon-tag">含图标</el-tag>
                  <el-tag v-if="row.readmeSha256" size="small" type="info" effect="plain" data-test="submission-has-readme-tag">含说明</el-tag>
                </div>
                <div class="hm-muted small">{{ row.title }}</div>
              </div>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="118">
          <template #default="{ row }">
            <el-tag :type="statusTagType(row.status)" effect="plain" size="small">
              {{ submissionStatusLabels[row.status] ?? row.status }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column v-if="isAdmin" prop="submittedBy" label="提交人" width="120" />
        <el-table-column label="警告" width="76" align="center">
          <template #default="{ row }">
            <el-tag v-if="row.warningCount > 0" type="warning" size="small" effect="plain">{{ row.warningCount }}</el-tag>
            <span v-else class="hm-muted">0</span>
          </template>
        </el-table-column>
        <el-table-column label="说明 / 审批意见" min-width="220" show-overflow-tooltip>
          <template #default="{ row }">
            <span v-if="row.reviewComment" :class="row.status === 'REJECTED' ? 'reject-text' : ''">
              {{ row.reviewComment }}
            </span>
            <span v-else-if="row.submitNote">{{ row.submitNote }}</span>
            <span v-else class="hm-muted">—</span>
          </template>
        </el-table-column>
        <el-table-column label="提交时间" width="130">
          <template #default="{ row }">{{ relativeTime(row.submittedAt) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="150" align="right">
          <template #default="{ row }">
            <el-button size="small" text type="primary" :icon="View" data-test="view-submission-btn" @click.stop="openDetail(row.id)">
              {{ isAdmin && row.status === 'PENDING' ? '审批' : '详情' }}
            </el-button>
            <el-button
              v-if="canWithdraw(row)"
              size="small"
              text
              type="danger"
              data-test="withdraw-row-btn"
              @click.stop="withdraw(row.id, `${row.conch} v${row.version}`)"
            >
              撤回
            </el-button>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <!-- 提交规则包弹窗 -->
    <el-dialog v-model="submitOpen" title="提交规则包审批" width="min(680px, 94vw)" destroy-on-close>
      <el-upload
        drag
        :auto-upload="false"
        :show-file-list="false"
        accept=".yaml,.yml,.zip"
        :disabled="submitting"
        :on-change="onFileChange"
      >
        <el-icon class="el-icon--upload"><UploadFilled /></el-icon>
        <div class="el-upload__text">把规则包文件拖到这里，或 <em>点击选择文件</em></div>
        <template #tip>
          <div class="el-upload__tip">
            <span v-if="selectedFileName">已选择：<strong class="mono">{{ selectedFileName }}</strong></span>
            <span v-else>支持 .yaml / .yml / .zip（≤ 1 MB），校验通过后进入审批队列</span>
          </div>
        </template>
      </el-upload>

      <div class="icon-picker-box">
        <ConchAvatar
          :name="selectedFileName.replace(/\.(yaml|yml|zip)$/i, '') || 'conch'"
          :size="44"
          :src="selectedIconPreview"
        />
        <div class="icon-picker-body">
          <div class="icon-picker-title">规则包图标（可选）</div>
          <div class="hm-muted small">
            <span v-if="selectedIconName" class="mono">已选择：{{ selectedIconName }}</span>
            <span v-else>PNG / WebP / JPEG（≤ 64 KiB，256×256），留空保持现有图标</span>
          </div>
        </div>
        <input
          ref="iconPickerRef"
          type="file"
          :accept="ICON_ACCEPT"
          style="display: none"
          data-test="submit-icon-input"
          @change="onSubmitIconSelected"
        />
        <el-button size="small" :icon="Picture" :disabled="submitting" data-test="submit-icon-btn" @click="triggerSubmitIconPicker">
          {{ selectedIconFile ? '更换图标' : '选择图标' }}
        </el-button>
        <el-button
          v-if="selectedIconFile"
          size="small"
          plain
          :icon="Delete"
          :disabled="submitting"
          data-test="submit-icon-clear"
          @click="clearSelectedIcon"
        >
          清除
        </el-button>
      </div>

      <el-form label-position="top" class="note-form">
        <el-form-item label="提交说明（可选）">
          <el-input
            v-model="submitNote"
            type="textarea"
            :rows="2"
            maxlength="500"
            show-word-limit
            placeholder="例如：新增采购审批查询能力，已在本机验证通过"
            data-test="submit-note-input"
          />
        </el-form-item>
        <el-form-item label="使用说明（可选）">
          <div class="submit-readme-bar">
            <el-radio-group v-model="submitReadmeMode" size="small">
              <el-radio-button value="write">编写</el-radio-button>
              <el-radio-button value="preview">预览</el-radio-button>
            </el-radio-group>
          </div>
          <el-input
            v-if="submitReadmeMode === 'write'"
            v-model="submitReadme"
            type="textarea"
            :rows="5"
            maxlength="32000"
            show-word-limit
            placeholder="支持 Markdown；留空保持线上原说明不变，可写前置条件、账号申请方式等"
            data-test="submit-readme-input"
          />
          <div v-else class="submit-readme-preview">
            <MarkdownView :markdown="submitReadme" empty-text="暂未填写使用说明（留空沿用线上说明）" />
          </div>
        </el-form-item>
      </el-form>

      <div v-if="submitFailure" class="failure-box" data-test="submit-failure">
        <el-alert :title="submitFailure.message" type="error" :closable="false" show-icon />
        <template v-if="submitFailure.errors.length">
          <h4>错误（{{ submitFailure.errors.length }}）</h4>
          <IssueList :issues="submitFailure.errors" tone="error" />
        </template>
        <template v-if="submitFailure.warnings.length">
          <h4>警告（{{ submitFailure.warnings.length }}）</h4>
          <IssueList :issues="submitFailure.warnings" tone="warning" />
        </template>
      </div>

      <template #footer>
        <el-button @click="submitOpen = false">取消</el-button>
        <el-button type="primary" :loading="submitting" data-test="confirm-submit-btn" @click="doSubmit">
          校验并提交审批
        </el-button>
      </template>
    </el-dialog>

    <!-- 审批单详情抽屉 -->
    <el-drawer
      v-model="drawerOpen"
      :title="detail ? `审批单 #${detail.id} · ${detail.conch} v${detail.version}` : '审批单详情'"
      size="min(760px, 94vw)"
      destroy-on-close
    >
      <div v-loading="detailLoading" class="drawer-body">
        <template v-if="detail">
          <div class="drawer-badges">
            <el-tag :type="statusTagType(detail.status)" effect="dark">
              {{ submissionStatusLabels[detail.status] ?? detail.status }}
            </el-tag>
            <DriverBadge :driver="detail.driver" />
            <el-tag effect="plain" class="mono">最低 Crab 版本 ≥ {{ detail.minCrabVersion }}</el-tag>
            <router-link
              v-if="detail.currentPublishedVersion || detail.status === 'APPROVED'"
              :to="`/conches/${encodeURIComponent(detail.conch)}`"
              class="conch-link"
            >
              查看正式规则包 →
            </router-link>
          </div>

          <el-alert
            v-if="detail.status === 'PENDING' && detail.conchDisabled"
            type="error"
            show-icon
            :closable="false"
            class="gap"
            title="该规则包当前处于停用状态，启用前无法批准发布"
          />
          <el-alert
            v-if="detail.status === 'PENDING' && detail.ownerConflict"
            type="error"
            show-icon
            :closable="false"
            class="gap"
            data-test="submission-owner-conflict"
            :title="`作者冲突：该规则包当前负责人为 ${detail.currentOwner}，与提交人 ${detail.submittedBy} 不一致，无法批准发布；如需改由其维护，请先在规则包详情页转让负责人或驳回此提交`"
          />
          <el-alert
            v-if="detail.status === 'PENDING' && detail.versionConflict"
            type="warning"
            show-icon
            :closable="false"
            class="gap"
            :title="`版本冲突：正式目录已有同版本或更高版本（当前已发布 ${detail.currentPublishedVersion ? 'v' + detail.currentPublishedVersion : '无'}），需先处理已有版本或驳回此提交`"
          />

          <div v-if="detail.iconSha256" class="icon-review-card gap" data-test="submission-icon-preview">
            <div class="icon-compare">
              <div class="icon-slot">
                <ConchAvatar
                  :name="detail.conch"
                  :title="detail.title"
                  :size="44"
                  :icon-path="conchIconPath(detail.conch)"
                  :icon-hash="detail.currentIconSha256"
                />
                <span class="hm-muted small">当前正式图标</span>
              </div>
              <span class="hm-muted icon-arrow">→</span>
              <div class="icon-slot">
                <ConchAvatar
                  :name="detail.conch"
                  :title="detail.title"
                  :size="44"
                  :icon-path="submissionIconPath(detail.id)"
                  :icon-hash="detail.iconSha256"
                />
                <span class="small">本次提交图标</span>
              </div>
            </div>
            <span class="hm-muted small icon-review-hint">
              {{
                detail.status === 'APPROVED'
                  ? '已随本次审批同步更新为正式包图标'
                  : '批准发布后将同步更新正式包图标'
              }}
            </span>
          </div>

          <el-descriptions :column="narrow ? 1 : 2" border class="gap">
            <el-descriptions-item label="规则标题" :span="2">{{ detail.title }}</el-descriptions-item>
            <el-descriptions-item label="提交人">{{ detail.submittedBy }}</el-descriptions-item>
            <el-descriptions-item label="提交时间"><TimeText :value="detail.submittedAt" /></el-descriptions-item>
            <el-descriptions-item v-if="detail.currentOwner" label="当前负责人" :span="2">
              <span data-test="submission-current-owner">{{ detail.currentOwner }}</span>
            </el-descriptions-item>
            <el-descriptions-item v-if="detail.authUse" label="依赖授权器" :span="2">
              <code class="mono small">{{ detail.authUse }}</code>
              <span v-if="detail.authMinVersion" class="hm-muted">（最低版本 v{{ detail.authMinVersion }}）</span>
            </el-descriptions-item>
            <el-descriptions-item v-if="detail.authExports?.length" label="导出变量" :span="2">
              <code class="mono small">{{ detail.authExports.join('、') }}</code>
            </el-descriptions-item>
            <el-descriptions-item v-if="detail.authAllowHosts?.length" label="允许的业务站点" :span="2">
              <code class="mono small">{{ detail.authAllowHosts.join('、') }}</code>
            </el-descriptions-item>
            <el-descriptions-item v-if="detail.submitNote" label="提交说明" :span="2">
              <span class="pre-wrap">{{ detail.submitNote }}</span>
            </el-descriptions-item>
            <el-descriptions-item v-if="detail.reviewedBy" label="审批人">{{ detail.reviewedBy }}</el-descriptions-item>
            <el-descriptions-item v-if="detail.reviewedAt" label="处理时间">
              <TimeText :value="detail.reviewedAt" />
            </el-descriptions-item>
            <el-descriptions-item v-if="detail.reviewComment" label="审批意见" :span="2">
              <span class="pre-wrap" :class="detail.status === 'REJECTED' ? 'reject-text' : ''">
                {{ detail.reviewComment }}
              </span>
            </el-descriptions-item>
            <el-descriptions-item label="YAML SHA-256" :span="2">
              <code class="mono small">{{ detail.sha256 }}</code>
            </el-descriptions-item>
          </el-descriptions>

          <div v-if="detail.readmeSha256" v-loading="submissionReadmeLoading" class="readme-review-card gap" data-test="submission-readme-preview">
            <div class="readme-review-head">
              <strong>附带使用说明</strong>
              <span class="hm-muted small">
                {{ detail.status === 'APPROVED' ? '已随审批同步更新为正式包说明' : '批准发布后将同步更新正式包说明' }}
              </span>
            </div>
            <el-alert
              v-if="submissionReadmeFailed"
              type="warning"
              show-icon
              :closable="false"
              title="使用说明读取失败"
              data-test="submission-readme-error"
            >
              <el-button size="small" :loading="submissionReadmeLoading" @click="loadSubmissionReadme(detail)">重试</el-button>
            </el-alert>
            <MarkdownView
              v-else
              :markdown="submissionReadmeText"
              :empty-text="submissionReadmeLoading ? '说明加载中…' : '暂无使用说明'"
            />
          </div>

          <template v-if="detail.warnings.length">
            <h4>校验与安全警告（{{ detail.warnings.length }}）</h4>
            <IssueList :issues="detail.warnings" tone="warning" />
          </template>

          <h4>
            {{
              detail.currentPublishedVersion
                ? `与当前已发布版本（v${detail.currentPublishedVersion}）的差异`
                : '版本差异（首次发布的新规则包）'
            }}
          </h4>
          <DiffSummary :diff="detail.diff" />

          <div class="yaml-section">
            <div class="yaml-head">
              <h4>规则包 YAML 原文</h4>
              <div>
                <el-button v-if="yamlContent" size="small" text :icon="CopyDocument" @click="copyText(yamlContent, 'YAML 已复制')">
                  复制
                </el-button>
                <el-button size="small" plain :icon="Document" :loading="yamlLoading" data-test="toggle-yaml-btn" @click="loadYaml">
                  {{ yamlVisible ? '收起 YAML' : '查看 YAML' }}
                </el-button>
              </div>
            </div>
            <div v-if="yamlVisible" class="yaml-box" data-test="submission-yaml">
              <JsonBlock :value="yamlContent" />
            </div>
          </div>

          <div v-if="detail.status === 'PENDING'" class="review-box">
            <template v-if="isAdmin">
              <h4>管理员审批</h4>
              <el-alert v-if="reviewError" :title="reviewError" type="error" show-icon :closable="false" class="gap" />
              <el-input
                v-model="reviewComment"
                type="textarea"
                :rows="3"
                maxlength="500"
                show-word-limit
                placeholder="批准时可留空或填写备注；驳回时必填驳回原因"
                data-test="review-comment-input"
              />
              <div class="review-actions">
                <el-button
                  v-if="canWithdraw(detail)"
                  plain
                  :loading="actionBusy"
                  @click="withdraw(detail.id, `${detail.conch} v${detail.version}`)"
                >
                  撤回
                </el-button>
                <span class="spacer" />
                <el-button type="danger" plain :icon="Close" :loading="actionBusy" data-test="reject-btn" @click="reject">
                  驳回
                </el-button>
                <el-button
                  type="primary"
                  :icon="Check"
                  :loading="actionBusy"
                  :disabled="detail.conchDisabled || detail.versionConflict || detail.ownerConflict"
                  data-test="approve-btn"
                  @click="approve"
                >
                  批准并发布
                </el-button>
              </div>
            </template>
            <template v-else-if="canWithdraw(detail)">
              <div class="review-actions">
                <span class="hm-muted">等待管理员审批，修改前可先撤回。</span>
                <el-button
                  type="danger"
                  plain
                  :loading="actionBusy"
                  data-test="withdraw-drawer-btn"
                  @click="withdraw(detail.id, `${detail.conch} v${detail.version}`)"
                >
                  撤回提交
                </el-button>
              </div>
            </template>
          </div>
        </template>
      </div>
    </el-drawer>
  </div>
</template>

<style scoped>
.submit-readme-bar {
  margin-bottom: 8px;
}

.submit-readme-preview {
  width: 100%;
  min-height: 112px;
  padding: 10px 12px;
  border-radius: 8px;
  border: 1px solid var(--hm-border);
  background: var(--hm-subtle);
  box-sizing: border-box;
}

.readme-review-card {
  padding: 12px 14px;
  border-radius: 10px;
  border: 1px solid var(--hm-border);
  background: var(--hm-subtle);
}

.readme-review-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 10px;
  padding-bottom: 8px;
  border-bottom: 1px solid var(--hm-border);
}

.gap {
  margin-bottom: 14px;
}

.spacer {
  flex: 1;
}

.sub-conch-row {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}

.sub-conch-row > div {
  min-width: 0;
}

.conch-cell {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.icon-picker-box {
  margin-top: 14px;
  padding: 12px;
  border-radius: 10px;
  border: 1px solid var(--hm-border);
  background: var(--hm-subtle);
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 12px;
}

.icon-picker-body {
  flex: 1;
  min-width: 0;
}

.icon-picker-title {
  font-size: 13px;
  font-weight: 600;
  margin-bottom: 2px;
}

.icon-review-card {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px 16px;
  padding: 12px 14px;
  border-radius: 10px;
  border: 1px solid var(--hm-border);
  background: var(--hm-subtle);
}

.icon-compare {
  display: flex;
  align-items: center;
  gap: 14px;
}

.icon-slot {
  display: flex;
  align-items: center;
  gap: 8px;
}

.icon-arrow {
  font-size: 16px;
}

.icon-review-hint {
  margin-left: auto;
}

.small {
  font-size: 12px;
}

.reject-text {
  color: var(--hm-danger);
}

:deep(.clickable) {
  cursor: pointer;
}

.note-form {
  margin-top: 14px;
}

.failure-box {
  margin-top: 12px;
}

.drawer-body h4 {
  margin: 18px 0 8px;
  font-size: 14px;
}

.drawer-badges {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin-bottom: 14px;
}

.conch-link {
  margin-left: auto;
  font-size: 13px;
}

.pre-wrap {
  white-space: pre-wrap;
  word-break: break-word;
}

.yaml-section {
  margin-top: 14px;
}

.yaml-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.yaml-box {
  margin-top: 8px;
}

.yaml-box :deep(.hm-pre) {
  max-height: 360px;
}

.review-box {
  margin-top: 20px;
  padding-top: 16px;
  border-top: 1px solid var(--hm-border);
}

.review-actions {
  margin-top: 12px;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}
</style>
