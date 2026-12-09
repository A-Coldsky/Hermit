<script setup lang="ts">
import { CopyDocument, Download, Refresh } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import { computed, onMounted, reactive, ref, watch } from 'vue'
import PageHeader from '@shared/components/PageHeader.vue'
import { copyText, notifyError } from '@shared/format'
import { api } from '../api'
import { isAdmin } from '../auth'
import { setSiteMetaAuthor, siteMeta } from '../meta'

const loading = ref(true)
const loadFailed = ref(false)
const publicKey = ref('')

const settingsLoading = ref(false)
const settingsLoaded = ref(false)
const settingsLoadFailed = ref(false)
const savingSettings = ref(false)
const savedSettings = reactive({
  author: siteMeta.author ?? '',
  latestCrabVersion: '',
  minCrabVersion: '',
  offlineGraceHours: 8,
})
const form = reactive({
  author: siteMeta.author ?? '',
  latestCrabVersion: '',
  minCrabVersion: '',
  offlineGraceHours: 8,
})

const settingsDirty = computed(
  () =>
    settingsLoaded.value &&
    !settingsLoadFailed.value &&
    (form.author.trim() !== savedSettings.author ||
      form.latestCrabVersion.trim() !== savedSettings.latestCrabVersion ||
      form.minCrabVersion.trim() !== savedSettings.minCrabVersion ||
      form.offlineGraceHours !== savedSettings.offlineGraceHours),
)

async function loadSettings() {
  if (!isAdmin.value || typeof api.siteSettings !== 'function') return
  settingsLoading.value = true
  try {
    const data = await api.siteSettings()
    savedSettings.author = data.author ?? ''
    savedSettings.latestCrabVersion = data.latestCrabVersion ?? ''
    savedSettings.minCrabVersion = data.minCrabVersion ?? ''
    savedSettings.offlineGraceHours = typeof data.offlineGraceHours === 'number' ? data.offlineGraceHours : 8
    form.author = savedSettings.author
    form.latestCrabVersion = savedSettings.latestCrabVersion
    form.minCrabVersion = savedSettings.minCrabVersion
    form.offlineGraceHours = savedSettings.offlineGraceHours
    setSiteMetaAuthor(data.author)
    settingsLoaded.value = true
    settingsLoadFailed.value = false
  } catch (error) {
    settingsLoadFailed.value = true
    notifyError(error)
  } finally {
    settingsLoading.value = false
  }
}

async function load() {
  loading.value = true
  const settingsTask = loadSettings()
  try {
    publicKey.value = (await api.signingKey()).publicKey
    loadFailed.value = false
  } catch (error) {
    loadFailed.value = true
    notifyError(error)
  } finally {
    await settingsTask
    loading.value = false
  }
}

async function saveSettings() {
  if (!settingsLoaded.value || settingsLoadFailed.value || savingSettings.value || !settingsDirty.value) return
  const trimmedAuthor = form.author.trim()
  const trimmedVersion = form.latestCrabVersion.trim()
  const trimmedMinVersion = form.minCrabVersion.trim()
  const graceHours = Math.trunc(Number(form.offlineGraceHours))
  if (trimmedAuthor.length > 64) {
    ElMessage.warning('作者署名最多 64 个字符')
    return
  }
  if (!Number.isInteger(graceHours) || graceHours < 1 || graceHours > 720) {
    ElMessage.warning('离线最大宽限时间必须是 1 到 720 之间的整数（小时）')
    return
  }
  savingSettings.value = true
  try {
    const saved = await api.updateSiteSettings({
      author: trimmedAuthor || null,
      latestCrabVersion: trimmedVersion || null,
      minCrabVersion: trimmedMinVersion || null,
      offlineGraceHours: graceHours,
    })
    savedSettings.author = saved.author ?? ''
    savedSettings.latestCrabVersion = saved.latestCrabVersion ?? ''
    savedSettings.minCrabVersion = saved.minCrabVersion ?? ''
    savedSettings.offlineGraceHours = typeof saved.offlineGraceHours === 'number' ? saved.offlineGraceHours : graceHours
    form.author = savedSettings.author
    form.latestCrabVersion = savedSettings.latestCrabVersion
    form.minCrabVersion = savedSettings.minCrabVersion
    form.offlineGraceHours = savedSettings.offlineGraceHours
    setSiteMetaAuthor(saved.author)
    ElMessage.success('设置已保存')
  } catch (error) {
    notifyError(error)
  } finally {
    savingSettings.value = false
  }
}

function download() {
  const url = URL.createObjectURL(new Blob([publicKey.value], { type: 'application/x-pem-file' }))
  const link = document.createElement('a')
  link.href = url
  link.download = 'reef-signing-public.pem'
  link.click()
  URL.revokeObjectURL(url)
}

watch(isAdmin, (admin) => {
  if (admin) {
    void loadSettings()
  }
})

onMounted(load)
</script>

<template>
  <div>
    <PageHeader
      :title="isAdmin ? '系统设置' : '签名公钥'"
      :description="
        isAdmin
          ? '管理站点署名、客户端升级策略与受控租约宽限期，查看用于规则包验签的 Ed25519 公钥'
          : 'Reef 用 Ed25519 私钥为每个发布的规则包签名，Crab 用这把公钥验签'
      "
    >
      <el-button :icon="Refresh" :loading="loading" @click="load">刷新</el-button>
    </PageHeader>

    <div v-if="isAdmin" v-loading="settingsLoading" class="hm-card" data-test="site-settings-card">
      <div class="hm-card-title">
        <span>站点与客户端管控设置</span>
      </div>
      <el-alert
        v-if="settingsLoadFailed"
        type="error"
        show-icon
        :closable="false"
        class="load-failed"
        title="站点设置读取失败，请先重试加载后再修改保存"
        data-test="site-settings-load-failed"
      >
        <el-button size="small" :loading="settingsLoading" @click="loadSettings">重试</el-button>
      </el-alert>
      <el-form
        v-if="settingsLoaded"
        class="settings-form"
        label-position="top"
        :disabled="settingsLoadFailed"
        @submit.prevent="saveSettings"
      >
        <el-form-item label="作者署名">
          <el-input
            v-model="form.author"
            maxlength="64"
            show-word-limit
            clearable
            placeholder="例如：你的名字或团队名，留空则不展示"
            class="setting-input"
            data-test="author-input"
          />
          <div class="field-hint">
            展示在登录页、侧边栏底部与右上角「关于 Hermit」弹窗中；留空并保存即隐藏，立即生效无需重启。
          </div>
        </el-form-item>

        <el-form-item label="客户端最新版本提示">
          <el-input
            v-model="form.latestCrabVersion"
            maxlength="64"
            clearable
            placeholder="例如：1.18.0，留空则不提示升级"
            class="setting-input mono"
            data-test="latest-version-input"
          />
          <div class="field-hint">
            填写语义化版本号（如 <code class="mono">1.18.0</code> 或 <code class="mono">1.18.0-alpha.1</code>），高于本机版本时在 Crab 控制台提示升级，「下载 Crab」页也会显示推荐版本；留空并保存即关闭提示。
          </div>
        </el-form-item>

        <el-form-item label="最低要求 Crab 版本（强制更新门禁）">
          <el-input
            v-model="form.minCrabVersion"
            maxlength="64"
            clearable
            placeholder="例如：1.18.0，留空表示不强制限制"
            class="setting-input mono"
            data-test="min-version-input"
          />
          <div class="field-hint">
            受控模式下的 Crab 若低于此版本，将自动停用业务调用与本地开发能力，并引导前往「下载 Crab」页面更新替换；若同时填写了上方最新版本，不能高于推荐版本。
          </div>
        </el-form-item>

        <el-form-item label="离线最大宽限时间（小时）">
          <el-input-number
            v-model="form.offlineGraceHours"
            :min="1"
            :max="720"
            :step="1"
            :precision="0"
            data-test="offline-grace-input"
          />
          <div class="field-hint">
            受控模式下的 Crab 若超过该时长无法连上 Reef 续期签名租约（默认 8 小时，范围 1–720 小时），将自动停用业务调用与本地开发能力，重新连上 Reef 后自动恢复。
          </div>
        </el-form-item>

        <div class="form-actions">
          <el-button
            type="primary"
            native-type="submit"
            :loading="savingSettings"
            :disabled="!settingsDirty || settingsLoadFailed"
            data-test="settings-save"
          >
            保存设置
          </el-button>
        </div>
      </el-form>
    </div>

    <el-alert
      v-if="loadFailed"
      type="error"
      show-icon
      :closable="false"
      class="load-failed"
      :title="publicKey ? '签名公钥刷新失败，下面是上一次读到的内容' : '签名公钥读取失败'"
      data-test="signing-key-load-failed"
    >
      <el-button size="small" :loading="loading" @click="load">重试</el-button>
    </el-alert>

    <div v-loading="loading" class="hm-card">
      <div class="hm-card-title">
        <span>签名公钥（PEM）</span>
        <div>
          <el-button :icon="CopyDocument" :disabled="!publicKey" @click="copyText(publicKey, '公钥已复制')">复制</el-button>
          <el-button :icon="Download" :disabled="!publicKey" @click="download">下载</el-button>
        </div>
      </div>
      <pre class="hm-pre">{{ publicKey }}</pre>
    </div>

    <div class="hm-card">
      <div class="hm-card-title"><span>在 Crab 上使用</span></div>
      <ol class="steps">
        <li>把公钥保存到 Crab 机器的 <code>HERMIT_HOME</code> 下，例如 <code>~/.hermit/reef.pub</code>。公钥应走带外渠道分发，Crab 不会从 Reef 自动拉取。</li>
        <li>在 <code>~/.hermit/config.yml</code> 里设置 <code>reef.url</code> 和 <code>reef.public_key: reef.pub</code>（也可以直接写 PEM 文本）。</li>
        <li>Crab 同步时会拒绝签名不匹配的规则包，并继续使用本地已安装的版本。</li>
      </ol>
    </div>
  </div>
</template>

<style scoped>
.load-failed {
  margin-bottom: 16px;
}

.settings-form {
  max-width: 560px;
}

.setting-input {
  max-width: 420px;
}

.field-hint {
  margin-top: 6px;
  font-size: 12.5px;
  line-height: 1.6;
  color: var(--hm-muted);
}

.form-actions {
  margin-top: 4px;
}

.steps {
  margin: 0;
  padding-left: 20px;
  line-height: 2;
}
</style>
