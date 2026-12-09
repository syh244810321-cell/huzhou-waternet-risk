<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh } from '@element-plus/icons-vue'
import { useAuthStore } from '@/stores/auth'
import {
  createKbRule,
  createKbSource,
  disableKbRule,
  fetchKbCatalogue,
  fetchKbRules,
  fetchKbSources,
  publishKbRule,
  updateKbRule,
  updateKbSource,
} from '@/api/risk'
import type { KbCatalogue, KbRule, KbRulePayload, KbSource, KbSourcePayload } from '@/api/risk'

/**
 * 风险知识库（改进设计 D5 / P1-7）。
 *
 * v0：4 种管材 × 3 个阶段 = 12 条规则；命中多条时按
 * level_hint → cost_level → window_hours 取首选，其余列为备选。
 * 规则保存后回到 draft，需发布才生效；来源可单独维护并被规则引用。
 */
const auth = useAuthStore()
const canRead = computed(() => auth.hasPerm('api:risk:read'))
const canWrite = computed(() => auth.hasPerm('api:risk:kb'))

const loading = ref(false)
const rulesLoading = ref(false)
const errorMsg = ref('')
const catalogue = ref<KbCatalogue | null>(null)
const rules = ref<KbRule[]>([])
const sources = ref<KbSource[]>([])
const sourcesExpanded = ref(true)

const filters = reactive({ material: '', status: '' })
const statusOptions = [
  { value: '', label: '全部状态' },
  { value: 'published', label: '已发布' },
  { value: 'draft', label: '草稿' },
  { value: 'disabled', label: '已停用' },
]

const materials = computed(() => catalogue.value?.materials ?? [])
const stages = computed(() => catalogue.value?.stages ?? [])
const actions = computed(() => catalogue.value?.actions ?? [])

function stageLabel(stage: number) {
  return stages.value.find((item) => item.value === stage)?.label ?? `阶段 ${stage}`
}

function ruleStatusLabel(status: KbRule['status']) {
  if (status === 'published') return '已发布'
  if (status === 'draft') return '草稿'
  return '已停用'
}

function ruleStatusType(status: KbRule['status']): 'success' | 'info' | 'danger' {
  if (status === 'published') return 'success'
  if (status === 'draft') return 'info'
  return 'danger'
}

function sourceStatusLabel(status: string) {
  return status === 'active' ? '可用' : '停用'
}

// ── 加载 ────────────────────────────────────────────────────
async function loadRules() {
  rulesLoading.value = true
  errorMsg.value = ''
  try {
    rules.value = await fetchKbRules({
      material: filters.material || undefined,
      status: filters.status || undefined,
    })
  } catch (e) {
    errorMsg.value = (e as Error).message || '规则加载失败'
  } finally {
    rulesLoading.value = false
  }
}

async function loadAll() {
  if (!canRead.value) return
  loading.value = true
  errorMsg.value = ''
  try {
    const [cat, sourceList] = await Promise.all([fetchKbCatalogue(), fetchKbSources()])
    catalogue.value = cat
    sources.value = sourceList
    await loadRules()
  } catch (e) {
    errorMsg.value = (e as Error).message || '知识库加载失败'
  } finally {
    loading.value = false
  }
}

/** 保存/发布/停用后刷新规则与来源（来源标题可能变化） */
async function reloadAfterChange() {
  try {
    const sourceList = await fetchKbSources()
    sources.value = sourceList
  } catch {
    // 来源刷新失败不阻断规则列表刷新
  }
  await loadRules()
}

// ── 规则表单 ────────────────────────────────────────────────
interface RuleForm {
  ruleId: string | null
  material: string
  ageFrom: number | undefined
  ageTo: number | undefined
  stage: number | undefined
  actionCode: string
  actionLabel: string
  levelHint: string
  windowHours: number | undefined
  reviewDays: number | undefined
  ownerRole: string
  costLevel: number | undefined
  shutdown: boolean
  evidenceTpl: string
  sourceId: string
  effectiveFrom: string | null
}

const levelOptions = ['P0', 'P1', 'P2', 'P3']
const ruleDialogVisible = ref(false)
const editingRuleId = ref<string | null>(null)
const savingRule = ref(false)
const ruleForm = reactive<RuleForm>(emptyRuleForm())

function emptyRuleForm(): RuleForm {
  return {
    ruleId: null,
    material: materials.value[0] ?? '',
    ageFrom: 0,
    ageTo: undefined,
    stage: stages.value[0]?.value ?? 1,
    actionCode: '',
    actionLabel: '',
    levelHint: 'P2',
    windowHours: undefined,
    reviewDays: undefined,
    ownerRole: '',
    costLevel: undefined,
    shutdown: false,
    evidenceTpl: '',
    sourceId: '',
    effectiveFrom: null,
  }
}

function resetRuleForm(form: RuleForm) {
  Object.assign(ruleForm, form)
}

function openCreateRule() {
  if (!materials.value.length) {
    ElMessage.warning('知识库选项尚未加载，请先刷新')
    return
  }
  editingRuleId.value = null
  resetRuleForm(emptyRuleForm())
  ruleDialogVisible.value = true
}

function openEditRule(row: KbRule) {
  editingRuleId.value = row.ruleId
  resetRuleForm({
    ruleId: row.ruleId,
    material: row.material,
    ageFrom: row.ageFrom,
    ageTo: row.ageTo ?? undefined,
    stage: row.stage,
    actionCode: row.actionCode,
    actionLabel: row.actionLabel,
    levelHint: row.levelHint,
    windowHours: row.windowHours ?? undefined,
    reviewDays: row.reviewDays ?? undefined,
    ownerRole: row.ownerRole ?? '',
    costLevel: row.costLevel ?? undefined,
    shutdown: row.shutdown,
    evidenceTpl: row.evidenceTpl ?? '',
    sourceId: row.sourceId ?? '',
    effectiveFrom: row.effectiveFrom,
  })
  ruleDialogVisible.value = true
}

function onActionChange(code: string) {
  const action = actions.value.find((item) => item.code === code)
  ruleForm.actionLabel = action?.label ?? ''
}

function validateRule(): boolean {
  if (!ruleForm.material) {
    ElMessage.warning('请选择管材')
    return false
  }
  if (typeof ruleForm.ageFrom !== 'number' || !Number.isFinite(ruleForm.ageFrom) || ruleForm.ageFrom < 0) {
    ElMessage.warning('请填写有效的管龄起始值')
    return false
  }
  if (ruleForm.ageTo != null && Number(ruleForm.ageTo) < Number(ruleForm.ageFrom)) {
    ElMessage.warning('管龄结束值不能小于起始值')
    return false
  }
  if (ruleForm.stage == null) {
    ElMessage.warning('请选择阶段')
    return false
  }
  if (!ruleForm.actionCode) {
    ElMessage.warning('请选择处置动作')
    return false
  }
  if (!ruleForm.levelHint) {
    ElMessage.warning('请选择优先级')
    return false
  }
  return true
}

function buildRulePayload(): KbRulePayload {
  return {
    material: ruleForm.material,
    ageFrom: Number(ruleForm.ageFrom),
    ageTo: ruleForm.ageTo == null ? null : Number(ruleForm.ageTo),
    stage: Number(ruleForm.stage),
    actionCode: ruleForm.actionCode,
    actionLabel: ruleForm.actionLabel || ruleForm.actionCode,
    levelHint: ruleForm.levelHint,
    windowHours: ruleForm.windowHours == null ? null : Number(ruleForm.windowHours),
    reviewDays: ruleForm.reviewDays == null ? null : Number(ruleForm.reviewDays),
    ownerRole: ruleForm.ownerRole.trim() || null,
    costLevel: ruleForm.costLevel == null ? null : Number(ruleForm.costLevel),
    shutdown: ruleForm.shutdown,
    evidenceTpl: ruleForm.evidenceTpl.trim() || null,
    sourceId: ruleForm.sourceId || null,
    effectiveFrom: ruleForm.effectiveFrom || null,
  }
}

async function saveRule() {
  if (!validateRule()) return
  savingRule.value = true
  try {
    if (editingRuleId.value) {
      const result = await updateKbRule(editingRuleId.value, buildRulePayload())
      ElMessage.success(`已保存为草稿 v${result.version}`)
    } else {
      const result = await createKbRule(buildRulePayload())
      ElMessage.success(`已新建规则草稿 ${result.ruleId}`)
    }
    ruleDialogVisible.value = false
    await reloadAfterChange()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    savingRule.value = false
  }
}

// ── 发布 / 停用 ─────────────────────────────────────────────
const busyRuleId = ref<string | null>(null)
const busyAction = ref<'publish' | 'disable' | null>(null)

async function publishRule(row: KbRule) {
  try {
    await ElMessageBox.confirm(
      `发布后规则 ${row.ruleId}（v${row.version}）将立即参与管段匹配，是否继续？`,
      '发布规则',
      { type: 'warning', confirmButtonText: '发布', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  busyRuleId.value = row.ruleId
  busyAction.value = 'publish'
  try {
    const result = await publishKbRule(row.ruleId)
    ElMessage.success(`规则 ${result.ruleId} 已发布 v${result.version}`)
    await reloadAfterChange()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    busyRuleId.value = null
    busyAction.value = null
  }
}

async function disableRule(row: KbRule) {
  try {
    await ElMessageBox.confirm(
      `停用后规则 ${row.ruleId} 将不再参与管段匹配，是否继续？`,
      '停用规则',
      { type: 'warning', confirmButtonText: '停用', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  busyRuleId.value = row.ruleId
  busyAction.value = 'disable'
  try {
    const result = await disableKbRule(row.ruleId)
    ElMessage.success(`规则 ${result.ruleId} 已停用`)
    await reloadAfterChange()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    busyRuleId.value = null
    busyAction.value = null
  }
}

// ── 标准来源 ────────────────────────────────────────────────
interface SourceForm {
  sourceId: string
  title: string
  issuer: string
  docNo: string
  version: string
  publishDate: string | null
  status: string
  note: string
}

const sourceDialogVisible = ref(false)
const editingSourceId = ref<string | null>(null)
const savingSource = ref(false)
const sourceForm = reactive<SourceForm>(emptySourceForm())

function emptySourceForm(): SourceForm {
  return {
    sourceId: '',
    title: '',
    issuer: '',
    docNo: '',
    version: '',
    publishDate: null,
    status: 'active',
    note: '',
  }
}

function openCreateSource() {
  editingSourceId.value = null
  Object.assign(sourceForm, emptySourceForm())
  sourceDialogVisible.value = true
}

function openEditSource(row: KbSource) {
  editingSourceId.value = row.sourceId
  Object.assign(sourceForm, {
    sourceId: row.sourceId,
    title: row.title,
    issuer: row.issuer ?? '',
    docNo: row.docNo ?? '',
    version: row.version ?? '',
    publishDate: row.publishDate ?? null,
    status: row.status,
    note: row.note ?? '',
  })
  sourceDialogVisible.value = true
}

async function saveSource() {
  if (!sourceForm.title.trim()) {
    ElMessage.warning('请填写来源名称')
    return
  }
  if (!editingSourceId.value && sourceForm.sourceId && !/^[A-Za-z0-9_-]+$/.test(sourceForm.sourceId.trim())) {
    ElMessage.warning('来源编号仅支持字母、数字、下划线和短横线')
    return
  }
  const payload: KbSourcePayload = {
    sourceId: editingSourceId.value ? undefined : sourceForm.sourceId.trim() || null,
    title: sourceForm.title.trim(),
    issuer: sourceForm.issuer.trim() || null,
    docNo: sourceForm.docNo.trim() || null,
    version: sourceForm.version.trim() || null,
    publishDate: sourceForm.publishDate || null,
    status: sourceForm.status,
    note: sourceForm.note.trim() || null,
  }
  savingSource.value = true
  try {
    if (editingSourceId.value) {
      await updateKbSource(editingSourceId.value, payload)
      ElMessage.success('来源已更新')
    } else {
      const result = await createKbSource(payload)
      ElMessage.success(`来源 ${result.sourceId} 已新建`)
    }
    sourceDialogVisible.value = false
    await reloadAfterChange()
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    savingSource.value = false
  }
}

onMounted(loadAll)
</script>

<template>
  <div v-loading="loading" class="page-container">
    <div class="page-header">
      <div>
        <h2>风险知识库</h2>
        <p class="page-desc">
          v0：4 材 × 3 阶段 = 12 条规则；命中多条时按 level_hint → cost_level → window_hours 取首选，其余列备选
        </p>
      </div>
      <div class="header-actions">
        <el-button :icon="Refresh" :loading="loading" @click="loadAll">刷新</el-button>
        <el-button v-if="canWrite" type="primary" @click="openCreateRule">新建规则</el-button>
      </div>
    </div>

    <el-alert
      v-if="!canRead"
      type="warning"
      :closable="false"
      show-icon
      title="当前账号没有风险知识库查看权限（api:risk:read）"
    />
    <el-alert
      v-else-if="errorMsg"
      type="error"
      :closable="false"
      show-icon
      :title="errorMsg"
    />

    <template v-if="canRead">
      <div class="page-card filter-card">
        <div class="toolbar">
          <div class="filter-item">
            <span class="filter-label">管材</span>
            <el-select
              v-model="filters.material"
              placeholder="全部管材"
              clearable
              size="small"
              class="filter-select"
              @change="loadRules"
            >
              <el-option v-for="material in materials" :key="material" :label="material" :value="material" />
            </el-select>
          </div>
          <div class="filter-item">
            <span class="filter-label">状态</span>
            <el-select v-model="filters.status" size="small" class="filter-select" @change="loadRules">
              <el-option
                v-for="option in statusOptions"
                :key="option.value"
                :label="option.label"
                :value="option.value"
              />
            </el-select>
          </div>
          <span class="filter-sum">共 {{ rules.length }} 条规则</span>
        </div>
        <p v-if="!canWrite" class="readonly-hint">
          当前账号仅可查看，新建 / 编辑 / 发布 / 停用需要「风险知识库维护」权限。
        </p>
      </div>

      <div class="page-card table-card">
        <el-table v-loading="rulesLoading" :data="rules" size="small" empty-text="暂无规则，可按筛选条件调整或新建草稿">
          <el-table-column prop="ruleId" label="规则编号" width="120" />
          <el-table-column prop="material" label="材质" width="100" />
          <el-table-column label="管龄区间" width="110">
            <template #default="{ row }">{{ row.ageFrom }}–{{ row.ageTo ?? '∞' }} 年</template>
          </el-table-column>
          <el-table-column label="阶段" width="100">
            <template #default="{ row }">
              <el-tag size="small" type="info" effect="plain">{{ stageLabel(row.stage) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="动作" min-width="150">
            <template #default="{ row }">
              <div class="action-cell">
                <span>{{ row.actionLabel }}</span>
                <span class="action-code">{{ row.actionCode }}</span>
              </div>
            </template>
          </el-table-column>
          <el-table-column prop="levelHint" label="优先级" width="80" />
          <el-table-column label="窗口小时" width="90" align="right">
            <template #default="{ row }">{{ row.windowHours ?? '—' }}</template>
          </el-table-column>
          <el-table-column label="复查天数" width="90" align="right">
            <template #default="{ row }">{{ row.reviewDays ?? '—' }}</template>
          </el-table-column>
          <el-table-column label="责任角色" width="110">
            <template #default="{ row }">{{ row.ownerRole || '—' }}</template>
          </el-table-column>
          <el-table-column label="成本等级" width="90" align="center">
            <template #default="{ row }">{{ row.costLevel ?? '—' }}</template>
          </el-table-column>
          <el-table-column label="停水" width="70" align="center">
            <template #default="{ row }">
              <el-tag v-if="row.shutdown" size="small" type="danger" effect="plain">是</el-tag>
              <span v-else class="muted">否</span>
            </template>
          </el-table-column>
          <el-table-column label="依据来源" min-width="150" show-overflow-tooltip>
            <template #default="{ row }">
              <span v-if="row.sourceTitle">{{ row.sourceTitle }}</span>
              <span v-else class="warn-text">来源待补</span>
            </template>
          </el-table-column>
          <el-table-column label="状态" width="90">
            <template #default="{ row }">
              <el-tag size="small" :type="ruleStatusType(row.status)">
                {{ ruleStatusLabel(row.status) }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="版本" width="70">
            <template #default="{ row }">v{{ row.version }}</template>
          </el-table-column>
          <el-table-column label="操作" width="170" align="right">
            <template #default="{ row }">
              <template v-if="canWrite">
                <el-button link type="primary" @click="openEditRule(row)">编辑</el-button>
                <el-button
                  v-if="row.status !== 'published'"
                  link
                  type="success"
                  :loading="busyRuleId === row.ruleId && busyAction === 'publish'"
                  @click="publishRule(row)"
                >
                  发布
                </el-button>
                <el-button
                  v-if="row.status !== 'disabled'"
                  link
                  type="danger"
                  :loading="busyRuleId === row.ruleId && busyAction === 'disable'"
                  @click="disableRule(row)"
                >
                  停用
                </el-button>
              </template>
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>
        </el-table>
      </div>

      <!-- 依据来源 -->
      <div class="page-card sources-card">
        <div class="dim-header">
          <div class="dim-title-wrap">
            <span class="dim-title">依据来源</span>
            <span class="dim-sum">共 {{ sources.length }} 条</span>
          </div>
          <div class="header-actions">
            <el-button v-if="canWrite" size="small" plain type="primary" @click="openCreateSource">
              新建来源
            </el-button>
            <el-button size="small" link @click="sourcesExpanded = !sourcesExpanded">
              {{ sourcesExpanded ? '收起' : '展开' }}
            </el-button>
          </div>
        </div>
        <el-table v-show="sourcesExpanded" :data="sources" size="small" empty-text="暂无来源">
          <el-table-column prop="sourceId" label="编号" width="130" />
          <el-table-column prop="title" label="名称" min-width="220" show-overflow-tooltip />
          <el-table-column label="发文机构" width="160" show-overflow-tooltip>
            <template #default="{ row }">{{ row.issuer || '—' }}</template>
          </el-table-column>
          <el-table-column label="文号" width="150" show-overflow-tooltip>
            <template #default="{ row }">{{ row.docNo || '—' }}</template>
          </el-table-column>
          <el-table-column label="版本" width="90">
            <template #default="{ row }">{{ row.version || '—' }}</template>
          </el-table-column>
          <el-table-column label="状态" width="90">
            <template #default="{ row }">
              <el-tag size="small" :type="row.status === 'active' ? 'success' : 'info'">
                {{ sourceStatusLabel(row.status) }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column v-if="canWrite" label="操作" width="90" align="right">
            <template #default="{ row }">
              <el-button link type="primary" @click="openEditSource(row)">编辑</el-button>
            </template>
          </el-table-column>
        </el-table>
      </div>
    </template>

    <!-- 规则弹窗 -->
    <el-dialog
      v-model="ruleDialogVisible"
      :title="editingRuleId ? `编辑规则 ${editingRuleId}` : '新建规则草稿'"
      width="780px"
      destroy-on-close
    >
      <el-form :model="ruleForm" label-width="100px" size="default">
        <el-row :gutter="16">
          <el-col :span="12">
            <el-form-item label="材质" required>
              <el-select v-model="ruleForm.material" placeholder="请选择管材" style="width: 100%">
                <el-option v-for="material in materials" :key="material" :label="material" :value="material" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="阶段" required>
              <el-select v-model="ruleForm.stage" placeholder="请选择阶段" style="width: 100%">
                <el-option
                  v-for="stage in stages"
                  :key="stage.value"
                  :label="stage.label"
                  :value="stage.value"
                />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="管龄起（年）" required>
              <el-input-number
                v-model="ruleForm.ageFrom"
                :min="0"
                :max="200"
                :step="1"
                :precision="0"
                controls-position="right"
                style="width: 100%"
              />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="管龄止（年）">
              <el-input-number
                v-model="ruleForm.ageTo"
                :min="0"
                :max="200"
                :step="1"
                :precision="0"
                controls-position="right"
                placeholder="留空 = 无上限"
                style="width: 100%"
              />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="动作" required>
              <el-select v-model="ruleForm.actionCode" placeholder="请选择动作" style="width: 100%" @change="onActionChange">
                <el-option
                  v-for="action in actions"
                  :key="action.code"
                  :label="action.label"
                  :value="action.code"
                />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="动作名称">
              <el-input v-model="ruleForm.actionLabel" placeholder="选择动作后自动填写" maxlength="40" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="优先级" required>
              <el-select v-model="ruleForm.levelHint" placeholder="请选择优先级" style="width: 100%">
                <el-option v-for="level in levelOptions" :key="level" :label="level" :value="level" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="成本等级">
              <el-input-number
                v-model="ruleForm.costLevel"
                :min="1"
                :max="5"
                :step="1"
                :precision="0"
                controls-position="right"
                style="width: 100%"
              />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="窗口小时">
              <el-input-number
                v-model="ruleForm.windowHours"
                :min="0"
                :max="8760"
                :step="1"
                :precision="0"
                controls-position="right"
                placeholder="可空"
                style="width: 100%"
              />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="复查天数">
              <el-input-number
                v-model="ruleForm.reviewDays"
                :min="0"
                :max="3650"
                :step="1"
                :precision="0"
                controls-position="right"
                placeholder="可空"
                style="width: 100%"
              />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="责任角色">
              <el-input v-model="ruleForm.ownerRole" placeholder="如：巡检班组" maxlength="40" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="是否停水">
              <el-switch v-model="ruleForm.shutdown" active-text="是" inactive-text="否" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="依据来源">
              <el-select v-model="ruleForm.sourceId" placeholder="可空" style="width: 100%">
                <el-option label="（不关联来源）" value="" />
                <el-option
                  v-for="source in sources"
                  :key="source.sourceId"
                  :label="`${source.sourceId} ${source.title}`"
                  :value="source.sourceId"
                />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="生效日期">
              <el-date-picker
                v-model="ruleForm.effectiveFrom"
                type="date"
                value-format="YYYY-MM-DD"
                placeholder="可空"
                clearable
                style="width: 100%"
              />
            </el-form-item>
          </el-col>
          <el-col :span="24">
            <el-form-item label="证据模板">
              <el-input
                v-model="ruleForm.evidenceTpl"
                type="textarea"
                :rows="3"
                maxlength="500"
                show-word-limit
                placeholder="可用占位：{age} {material} {threshold}"
              />
            </el-form-item>
          </el-col>
        </el-row>
      </el-form>
      <template #footer>
        <el-button @click="ruleDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="savingRule" :disabled="!canWrite" @click="saveRule">
          保存草稿
        </el-button>
      </template>
    </el-dialog>

    <!-- 来源弹窗 -->
    <el-dialog
      v-model="sourceDialogVisible"
      :title="editingSourceId ? `编辑来源 ${editingSourceId}` : '新建来源'"
      width="620px"
      destroy-on-close
    >
      <el-form :model="sourceForm" label-width="90px">
        <el-form-item label="来源编号">
          <el-input
            v-model="sourceForm.sourceId"
            :disabled="!!editingSourceId"
            placeholder="可空，留空由系统生成；如 SRC-CJJ207"
            maxlength="40"
          />
        </el-form-item>
        <el-form-item label="名称" required>
          <el-input v-model="sourceForm.title" placeholder="文件名称" maxlength="120" />
        </el-form-item>
        <el-form-item label="发文机构">
          <el-input v-model="sourceForm.issuer" placeholder="如：住房和城乡建设部" maxlength="80" />
        </el-form-item>
        <el-form-item label="文号">
          <el-input v-model="sourceForm.docNo" placeholder="如：CJJ 207-2013" maxlength="60" />
        </el-form-item>
        <el-form-item label="版本">
          <el-input v-model="sourceForm.version" placeholder="如：2013" maxlength="40" />
        </el-form-item>
        <el-form-item label="发布日期">
          <el-date-picker
            v-model="sourceForm.publishDate"
            type="date"
            value-format="YYYY-MM-DD"
            placeholder="可空"
            clearable
            style="width: 100%"
          />
        </el-form-item>
        <el-form-item label="状态">
          <el-select v-model="sourceForm.status" style="width: 100%">
            <el-option label="可用" value="active" />
            <el-option label="停用" value="disabled" />
          </el-select>
        </el-form-item>
        <el-form-item label="备注">
          <el-input
            v-model="sourceForm.note"
            type="textarea"
            :rows="2"
            maxlength="200"
            show-word-limit
            placeholder="条款待补、适用范围等"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="sourceDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="savingSource" :disabled="!canWrite" @click="saveSource">
          保存
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.header-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.filter-card {
  padding-bottom: 12px;
}

.filter-item {
  display: flex;
  align-items: center;
  gap: 8px;
}

.filter-label {
  color: #64748b;
  font-size: 13px;
}

.filter-select {
  width: 150px;
}

.filter-sum {
  margin-left: auto;
  color: #64748b;
  font-size: 13px;
}

.readonly-hint {
  margin: 0;
  color: #94a3b8;
  font-size: 12px;
}

.table-card {
  margin-top: 14px;
  padding-bottom: 8px;
}

.action-cell {
  display: flex;
  flex-direction: column;
  line-height: 1.35;
}

.action-code {
  color: #94a3b8;
  font-size: 11px;
}

.warn-text {
  color: #d97706;
}

.muted {
  color: #cbd5e1;
}

.sources-card {
  margin-top: 14px;
  padding-bottom: 8px;
}

.dim-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 8px;
}

.dim-title-wrap {
  display: flex;
  align-items: center;
  gap: 10px;
}

.dim-title {
  font-size: 15px;
  font-weight: 600;
  color: #0f172a;
}

.dim-sum {
  color: #64748b;
  font-size: 13px;
}
</style>