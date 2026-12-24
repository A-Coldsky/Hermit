<script setup lang="ts">
import { Plus, Refresh, Search } from '@element-plus/icons-vue'
import { ElMessage, ElMessageBox, type FormInstance, type FormRules } from 'element-plus'
import { computed, onMounted, reactive, ref, watch } from 'vue'
import PageHeader from '@shared/components/PageHeader.vue'
import TimeText from '@shared/components/TimeText.vue'
import { ApiError } from '@shared/http'
import { notifyError } from '@shared/format'
import { useNarrow } from '@shared/narrow'
import { api, type AdminRole, type AdminUser } from '../api'
import { session } from '../auth'
import { roleLabels, userErrorText } from '../labels'
import { PASSWORD_TOO_LONG, passwordMaxBytesRule, passwordTooLong } from '../password'

/** 手机上不固定操作列：固定列会盖住大半张表，前面几列读不到。 */
const narrow = useNarrow()
const loading = ref(true)
const loadFailed = ref(false)
const users = ref<AdminUser[]>([])
const keyword = ref('')
const busy = ref<string | null>(null)

const adminCount = computed(() => users.value.filter((u) => u.role === 'ADMIN').length)
const restrictedCount = computed(() => users.value.filter((u) => u.disabled || u.locked).length)
const filteredUsers = computed(() => {
  const q = keyword.value.trim().toLowerCase()
  if (!q) return users.value
  return users.value.filter((u) => u.username.toLowerCase().includes(q))
})

const createRef = ref<FormInstance>()
const create = reactive({ open: false, saving: false, username: '', password: '', role: 'USER' as AdminRole })
const resetRef = ref<FormInstance>()
const reset = reactive({
  open: false,
  saving: false,
  username: '',
  disabled: false,
  locked: false,
  password: '',
  confirm: '',
  error: '',
})

const passwordRule = [
  { required: true, message: '请输入密码', trigger: 'blur' },
  { min: 8, message: '密码至少 8 个字符', trigger: 'blur' },
  passwordMaxBytesRule,
]
const createRules: FormRules = {
  username: [{ required: true, message: '请输入用户名', trigger: 'blur' }],
  password: passwordRule,
}
const resetRules: FormRules = {
  password: passwordRule,
  confirm: [
    { required: true, message: '请再次输入新密码', trigger: 'blur' },
    {
      validator: (_rule, value, callback) =>
        value === reset.password ? callback() : callback(new Error('两次输入的新密码不一致')),
      trigger: 'blur',
    },
  ],
}

function fail(error: unknown) {
  const text = error instanceof ApiError ? userErrorText(error.message) : null
  if (text) ElMessage.error(text)
  else notifyError(error)
}

async function load() {
  loading.value = true
  try {
    users.value = await api.users()
    loadFailed.value = false
  } catch (error) {
    loadFailed.value = true
    notifyError(error)
  } finally {
    loading.value = false
  }
}

function isSelf(user: AdminUser) {
  return user.username === session.user
}

function openCreate() {
  Object.assign(create, { open: true, username: '', password: '', role: 'USER' })
  createRef.value?.clearValidate()
}

async function submitCreate() {
  if (!(await createRef.value?.validate().catch(() => false))) return
  create.saving = true
  try {
    await api.createUser(create.username.trim(), create.password, create.role)
    ElMessage.success(`已新建 ${roleLabels[create.role]} ${create.username.trim()}`)
    create.open = false
    await load()
  } catch (error) {
    fail(error)
  } finally {
    create.saving = false
  }
}

async function changeRole(user: AdminUser, role: AdminRole) {
  if (role === user.role) return
  const message =
    role === 'ADMIN'
      ? `${user.username} 将可以上传、发布、停用规则包，管理用户和查看审计。`
      : `${user.username} 将转为普通用户，可浏览目录、管理个人令牌并提交规则审批。`
  try {
    await ElMessageBox.confirm(message, `设为${roleLabels[role]}`, { confirmButtonText: '确定', cancelButtonText: '取消', type: 'warning' })
  } catch {
    return
  }
  await update(user, { role }, `${user.username} 已设为${roleLabels[role]}`)
}

async function toggleDisabled(user: AdminUser) {
  if (user.disabled) {
    await update(user, { disabled: false }, `已启用 ${user.username}。禁用时吊销的令牌不会恢复，需要重新生成`)
    return
  }
  if (busy.value === user.username) return
  busy.value = user.username
  let ownsConfig = false
  try {
    ownsConfig = await ownsConfigToken(user.username)
  } finally {
    busy.value = null
  }
  const config = ownsConfig
    ? '配置令牌 HERMIT_REEF_AGENT_TOKEN 也归他，会一起作废，只有在 Reef 配置里换一串新值才能恢复。'
    : ''
  try {
    await ElMessageBox.confirm(
      `禁用后 ${user.username} 不能登录，名下 ${user.tokenCount} 把令牌会被吊销，使用这些令牌的 Crab 会停止同步和上报。${config}重新启用账号也不会恢复这些令牌，需要重新生成并在 Crab 上重新导入。`,
      `禁用 ${user.username}`,
      { confirmButtonText: '禁用并吊销令牌', cancelButtonText: '保留', type: 'warning', confirmButtonType: 'danger' },
    )
  } catch {
    return
  }
  await update(user, { disabled: true }, `已禁用 ${user.username}，名下令牌已吊销`)
}

async function ownsConfigToken(username: string): Promise<boolean> {
  try {
    return (await api.tokens(true)).some((t) => t.source === 'CONFIG' && t.owner === username && !t.revokedAt)
  } catch {
    return false
  }
}

async function update(user: AdminUser, body: { role?: AdminRole; disabled?: boolean }, success: string) {
  busy.value = user.username
  try {
    await api.updateUser(user.username, body)
    ElMessage.success(success)
    await load()
  } catch (error) {
    fail(error)
  } finally {
    busy.value = null
  }
}

function openReset(user: AdminUser) {
  Object.assign(reset, {
    open: true,
    username: user.username,
    disabled: user.disabled,
    locked: Boolean(user.locked),
    password: '',
    confirm: '',
    error: '',
  })
  resetRef.value?.clearValidate()
}

async function submitReset() {
  reset.error = ''
  if (!(await resetRef.value?.validate().catch(() => false))) return
  if (reset.password.length < 8) {
    reset.error = '密码至少 8 个字符'
    return
  }
  if (passwordTooLong(reset.password)) {
    reset.error = PASSWORD_TOO_LONG
    return
  }
  if (reset.confirm !== reset.password) {
    reset.error = '两次输入的新密码不一致'
    return
  }
  reset.saving = true
  try {
    await api.resetPassword(reset.username, reset.password)
    ElMessage.success(
      reset.disabled
        ? `已重置 ${reset.username} 的密码。该账号当前已禁用，启用后才能登录`
        : reset.locked
          ? `已重置 ${reset.username} 的密码并解除登录锁定，请把新密码告诉对方`
          : `已重置 ${reset.username} 的密码，请把新密码告诉对方`,
    )
    reset.open = false
    await load()
  } catch (error) {
    fail(error)
  } finally {
    reset.saving = false
  }
}

watch(
  () => create.open,
  (open) => {
    if (!open) {
      create.password = ''
    }
  },
)

watch(
  () => reset.open,
  (open) => {
    if (!open) {
      reset.password = ''
      reset.confirm = ''
      reset.error = ''
    }
  },
)

onMounted(load)
</script>

<template>
  <div>
    <PageHeader title="用户管理" description="管理账号与角色权限；普通用户可浏览目录、管理令牌并提交规则审批">
      <el-button :icon="Refresh" @click="load">刷新</el-button>
      <el-button type="primary" :icon="Plus" data-test="create-user" @click="openCreate">新建用户</el-button>
    </PageHeader>

    <el-alert
      v-if="loadFailed"
      type="error"
      show-icon
      :closable="false"
      class="load-failed"
      :title="users.length ? '用户列表刷新失败，下面是上一次读到的内容' : '用户列表读取失败'"
      data-test="users-load-failed"
    >
      <el-button size="small" :loading="loading" @click="load">重试</el-button>
    </el-alert>

    <div class="hm-card">
      <div v-if="users.length" class="hm-toolbar user-bar">
        <el-input v-model="keyword" :prefix-icon="Search" placeholder="按用户名筛选" clearable class="user-search" />
        <span class="spacer" />
        <div class="user-stats hm-muted">
          <span>共 <b class="num">{{ users.length }}</b> 人</span>
          <span>管理员 <b class="num">{{ adminCount }}</b></span>
          <span v-if="restrictedCount" class="warn-count">禁用/锁定 <b class="num">{{ restrictedCount }}</b></span>
        </div>
      </div>
      <el-table v-loading="loading" :data="filteredUsers" row-key="username">
        <template #empty>{{ loading || loadFailed ? '' : keyword.trim() ? `没有匹配「${keyword}」的用户` : '没有用户' }}</template>
        <el-table-column label="用户名" min-width="160">
          <template #default="{ row }">
            <span class="mono">{{ row.username }}</span>
            <el-tag v-if="isSelf(row)" size="small" effect="plain" class="tag">我</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="角色" width="150">
          <template #default="{ row }">
            <el-select
              :model-value="row.role"
              size="small"
              :disabled="isSelf(row) || busy === row.username"
              :aria-label="`${row.username} 的角色`"
              @update:model-value="(role: AdminRole) => changeRole(row, role)"
            >
              <el-option label="管理员" value="ADMIN" />
              <el-option label="普通用户" value="USER" />
            </el-select>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="90">
          <template #default="{ row }">
            <el-tag v-if="row.disabled" type="info" size="small" effect="plain">已禁用</el-tag>
            <el-tag v-else-if="row.locked" type="warning" size="small" effect="plain">已锁定</el-tag>
            <el-tag v-else type="success" size="small" effect="plain">正常</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="tokenCount" label="有效令牌" width="100" align="right" />
        <el-table-column label="创建" min-width="170">
          <template #default="{ row }"><TimeText :value="row.createdAt" /></template>
        </el-table-column>
        <el-table-column label="操作" width="160" align="right" :fixed="narrow ? false : 'right'">
          <template #default="{ row }">
            <template v-if="!isSelf(row)">
              <el-button link type="primary" @click="openReset(row)">重置密码</el-button>
              <el-button
                link
                :type="row.disabled ? 'primary' : 'danger'"
                :loading="busy === row.username"
                @click="toggleDisabled(row)"
              >
                {{ row.disabled ? '启用' : '禁用' }}
              </el-button>
            </template>
            <span v-else class="hm-muted">当前登录账号</span>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <el-dialog v-model="create.open" title="新建用户" width="440px">
      <el-form ref="createRef" :model="create" :rules="createRules" label-position="top" @submit.prevent="submitCreate">
        <el-form-item label="用户名" prop="username">
          <el-input v-model="create.username" maxlength="128" autocomplete="off" data-test="new-username" />
        </el-form-item>
        <el-form-item label="初始密码" prop="password">
          <el-input v-model="create.password" type="password" show-password autocomplete="new-password" data-test="new-password" />
        </el-form-item>
        <el-form-item label="角色">
          <el-radio-group v-model="create.role">
            <el-radio value="USER">普通用户：浏览目录、管理令牌与提交规则</el-radio>
            <el-radio value="ADMIN">管理员：后台与发布审批权限</el-radio>
          </el-radio-group>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="create.open = false">取消</el-button>
        <el-button type="primary" :loading="create.saving" data-test="submit-user" @click="submitCreate">新建</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="reset.open" :title="`重置 ${reset.username} 的密码`" width="420px">
      <el-alert
        v-if="reset.disabled"
        type="warning"
        show-icon
        :closable="false"
        class="dialog-hint"
        title="该账号当前已禁用，重置密码后仍需先启用才能登录。"
      />
      <el-alert
        v-else-if="reset.locked"
        type="info"
        show-icon
        :closable="false"
        class="dialog-hint"
        title="该账号当前处于登录锁定状态，重置密码后会同时解除锁定。"
      />
      <el-form ref="resetRef" :model="reset" :rules="resetRules" label-position="top" @submit.prevent="submitReset">
        <el-form-item label="新密码" prop="password">
          <el-input
            v-model="reset.password"
            type="password"
            show-password
            autocomplete="new-password"
            data-test="reset-password"
          />
        </el-form-item>
        <el-form-item label="再次输入新密码" prop="confirm">
          <el-input
            v-model="reset.confirm"
            type="password"
            show-password
            autocomplete="new-password"
            data-test="reset-confirm"
            @keyup.enter="submitReset"
          />
        </el-form-item>
        <el-alert v-if="reset.error" :title="reset.error" type="error" :closable="false" show-icon />
      </el-form>
      <template #footer>
        <el-button @click="reset.open = false">取消</el-button>
        <el-button type="primary" :loading="reset.saving" data-test="submit-reset" @click="submitReset">重置</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.load-failed {
  margin-bottom: 16px;
}

.dialog-hint {
  margin-bottom: 16px;
}

.tag {
  margin-left: 6px;
}

.user-bar {
  margin-bottom: 12px;
}

.user-search {
  width: 100%;
  max-width: 240px;
}

.user-stats {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 12px;
  font-size: 12.5px;
}

.user-stats b {
  color: var(--hm-text);
}

.warn-count b {
  color: var(--hm-warning);
}

.el-radio-group {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 4px;
}
</style>
