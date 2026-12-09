<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Refresh } from '@element-plus/icons-vue'
import { useAuthStore } from '@/stores/auth'
import {
  fetchRuleCatalogue,
  fetchRuleVersions,
  previewRuleConfig,
  publishRuleConfig,
  rollbackRuleConfig,
} from '@/api/risk'
import type {
  RiskRuleCatalogue,
  RiskRuleVersion,
  RulePreviewResult,
} from '@/api/risk'

/**
 * 风险规则配置（改进设计 D6 / P1-6）。
 *
 * 可配置项只有两类：19 个因子的满分（权重，合计必须 100）与三条等级线。
 * 因子展示名 / 计算式 / 规则编号 / 依据来源仍由后端 FactorRegistry 统一提供。
 * 发布前可对全量管段做"变更影响预演"；历史版本可回滚，回滚会生成新版本而非删除。
 */
const auth = useAuthStore()
const canPublish = computed(() => auth.hasPerm('api:risk:rules'))

const loading = ref(false)
const catalogue = ref<RiskRuleCatalogue | null>(null)
const versions = ref<RiskRuleVersion[]>([])
const year = ref(new Date().getFullYear())

interface WeightRow {
  key: string
  dimension: string
  dimensionLabel: string
  label: string
  formula: string
  ruleCode: string
  defaultMaxScore: number
  maxScore: number
}

const rows = ref<WeightRow[]>([])
const levels = reactive({ high: 75, mediumHigh: 60, medium: 45 })
const note = ref('')

/** 按四维分组渲染，维度顺序以后端 dimensions 为准 */
const grouped = computed(() => {
  const order = catalogue.value?.dimensions ?? []
  return order.map((dim) => {
    const dimRows = rows.value.filter((row) => row.dimension === dim.key)
    return {
      key: dim.key,
      label: dim.label,
      rows: dimRows,
      sum: dimRows.reduce((sum, row) => sum + Number(row.maxScore || 0), 0),
    }
  })
})

const total = computed(() => rows.value.reduce((sum, row) => sum + Number(row.maxScore || 0), 0))
const totalValid = computed(() => Math.abs(total.value - 100) < 0.001)
const levelsValid = computed(
  () =>
    levels.medium > 0 &&
    levels.medium < levels.mediumHigh &&
    levels.mediumHigh < levels.high &&
    levels.high <= 100,
)

function applyCatalogue(data: RiskRuleCatalogue) {
  catalogue.value = data
  rows.value = data.factors.map((factor) => ({
    key: factor.key,
    dimension: factor.dimension,
    dimensionLabel: factor.dimensionLabel,
    label: factor.label,
    formula: factor.formula,
    ruleCode: factor.ruleCode,
    defaultMaxScore: factor.defaultMaxScore,
    maxScore: Number(factor.maxScore),
  }))
  levels.high = data.current.high
  levels.mediumHigh = data.current.mediumHigh
  levels.medium = data.current.medium
}

async function loadAll() {
  loading.value = true
  try {
    const [data, list] = await Promise.all([fetchRuleCatalogue(), fetchRuleVersions()])
    applyCatalogue(data)
    versions.value = list
    note.value = ''
  } finally {
    loading.value = false
  }
}

function resetToCurrent() {
  if (!catalogue.value) return
  applyCatalogue(catalogue.value)
  note.value = ''
  ElMessage.info('已恢复为当前生效配置')
}

function payload() {
  return {
    factors: rows.value.map((row) => ({ key: row.key, maxScore: Number(row.maxScore || 0) })),
    levels: {
      high: Number(levels.high),
      mediumHigh: Number(levels.mediumHigh),
      medium: Number(levels.medium),
    },
    note: note.value.trim() || undefined,
  }
}

function checkBeforeSubmit(): boolean {
  if (!totalValid.value) {
    ElMessage.warning(`因子满分合计必须为 100，当前 ${total.value.toFixed(1)}`)
    return false
  }
  if (!levelsValid.value) {
    ElMessage.warning('等级线需满足：0 < 中风险 < 较高风险 < 高风险 ≤ 100')
    return false
  }
  return true
}

// ── 变更影响预演 ────────────────────────────────────────────
const previewing = ref(false)
const previewVisible = ref(false)
const preview = ref<RulePreviewResult | null>(null)

async function runPreview() {
  if (!checkBeforeSubmit()) return
  previewing.value = true
  try {
    preview.value = await previewRuleConfig(payload(), year.value)
    previewVisible.value = true
  } finally {
    previewing.value = false
  }
}

// ── 发布 / 回滚 ─────────────────────────────────────────────
const publishing = ref(false)
const rollingBackId = ref<number | null>(null)

async function publish() {
  if (!checkBeforeSubmit()) return
  try {
    await ElMessageBox.confirm(
      `将发布为新版本，并立即按新权重重算 ${year.value} 年及已有年度的风险快照。是否继续？`,
      '发布规则配置',
      { type: 'warning', confirmButtonText: '发布', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  publishing.value = true
  try {
    const result = await publishRuleConfig(payload(), year.value)
    ElMessage.success(`已发布 v${result.current.version}`)
    await loadAll()
  } finally {
    publishing.value = false
  }
}

async function rollback(row: RiskRuleVersion) {
  try {
    await ElMessageBox.confirm(
      `将把 v${row.version} 的配置复制为新的生效版本，并重算 ${year.value} 年及已有年度快照。历史版本不会被删除。是否继续？`,
      `回滚到 v${row.version}`,
      { type: 'warning', confirmButtonText: '回滚', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  rollingBackId.value = row.id
  try {
    const result = await rollbackRuleConfig(row.id, year.value)
    ElMessage.success(`已回滚为 v${result.current.version}（来源 v${row.version}）`)
    await loadAll()
  } finally {
    rollingBackId.value = null
  }
}

function statusType(status: string): 'success' | 'warning' | 'info' {
  if (status === 'published') return 'success'
  if (status === 'draft') return 'warning'
  return 'info'
}

function statusLabel(status: string) {
  if (status === 'published') return '生效中'
  if (status === 'draft') return '草稿'
  return '历史版本'
}

onMounted(loadAll)
</script>

<template>
  <div v-loading="loading" class="page-container">
    <div class="page-header">
      <div>
        <h2>风险规则配置</h2>
        <p class="page-desc">
          调整 19 个风险因子的满分（合计 100）与风险等级线；发布前可预演全量管段的影响，历史版本可一键回滚
        </p>
      </div>
      <div class="header-actions">
        <span class="year-label">参照年度</span>
        <el-input-number v-model="year" :min="2000" :max="2100" :step="1" size="small" />
        <el-button :icon="Refresh" :loading="loading" @click="loadAll">刷新</el-button>
      </div>
    </div>

    <!-- 当前生效配置 -->
    <div v-if="catalogue" class="page-card current-card">
      <div class="current-main">
        <el-tag type="success" effect="dark">生效中 v{{ catalogue.current.version }}</el-tag>
        <span class="current-note">{{ catalogue.current.note || '无发布说明' }}</span>
      </div>
      <div class="current-meta">
        <span>发布人：{{ catalogue.current.publisher || '—' }}</span>
        <span>发布时间：{{ catalogue.current.publishedAt || '—' }}</span>
        <span>权重合计：{{ catalogue.totalMax }}</span>
      </div>
    </div>

    <!-- 因子权重 -->
    <div v-for="group in grouped" :key="group.key" class="page-card dim-card">
      <div class="dim-header">
        <span class="dim-title">{{ group.label }}</span>
        <span class="dim-sum">小计 {{ group.sum.toFixed(1) }} 分</span>
      </div>
      <el-table :data="group.rows" size="small">
        <el-table-column prop="label" label="因子" min-width="130" />
        <el-table-column prop="formula" label="计分口径" min-width="280" show-overflow-tooltip />
        <el-table-column prop="ruleCode" label="规则编号" width="110" />
        <el-table-column label="默认满分" width="100" align="right">
          <template #default="{ row }">{{ row.defaultMaxScore }}</template>
        </el-table-column>
        <el-table-column label="当前满分" width="140" align="right">
          <template #default="{ row }">
            <el-input-number
              v-model="row.maxScore"
              :min="0"
              :max="100"
              :step="0.5"
              :precision="1"
              size="small"
              :disabled="!canPublish"
              controls-position="right"
            />
          </template>
        </el-table-column>
      </el-table>
    </div>

    <!-- 等级线与提交 -->
    <div class="page-card submit-card">
      <div class="levels">
        <span class="levels-title">风险等级线</span>
        <div class="level-item">
          <span class="level-dot high" />高风险 ≥
          <el-input-number v-model="levels.high" :min="0" :max="100" :step="1" size="small" :disabled="!canPublish" />
        </div>
        <div class="level-item">
          <span class="level-dot medium-high" />较高风险 ≥
          <el-input-number
            v-model="levels.mediumHigh"
            :min="0"
            :max="100"
            :step="1"
            size="small"
            :disabled="!canPublish"
          />
        </div>
        <div class="level-item">
          <span class="level-dot medium" />中风险 ≥
          <el-input-number
            v-model="levels.medium"
            :min="0"
            :max="100"
            :step="1"
            size="small"
            :disabled="!canPublish"
          />
        </div>
        <span class="level-hint">低于中风险线记为低风险</span>
      </div>

      <div class="submit-bar">
        <div class="submit-left">
          <span class="total-label">权重合计</span>
          <el-tag :type="totalValid ? 'success' : 'danger'" effect="plain">
            {{ total.toFixed(1) }} / 100
          </el-tag>
          <el-input
            v-model="note"
            class="note-input"
            placeholder="本次调整说明（可选，发布后留档）"
            maxlength="120"
            clearable
            :disabled="!canPublish"
          />
        </div>
        <div class="submit-right">
          <el-button :disabled="!canPublish" @click="resetToCurrent">恢复当前生效</el-button>
          <el-button :loading="previewing" @click="runPreview">变更影响预演</el-button>
          <el-button
            v-if="canPublish"
            type="primary"
            :loading="publishing"
            :disabled="!totalValid || !levelsValid"
            @click="publish"
          >
            发布新版本
          </el-button>
        </div>
      </div>
      <p v-if="!canPublish" class="readonly-hint">
        当前账号仅可查看与预演，发布 / 回滚需要「风险规则配置发布」权限。
      </p>
    </div>

    <!-- 版本历史 -->
    <div class="page-card table-card">
      <div class="dim-header">
        <span class="dim-title">版本历史</span>
        <span class="dim-sum">共 {{ versions.length }} 个版本</span>
      </div>
      <el-table :data="versions" size="small">
        <el-table-column prop="version" label="版本" width="80">
          <template #default="{ row }">v{{ row.version }}</template>
        </el-table-column>
        <el-table-column label="状态" width="110">
          <template #default="{ row }">
            <el-tag :type="statusType(row.status)" size="small">{{ statusLabel(row.status) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column prop="note" label="说明" min-width="220" show-overflow-tooltip />
        <el-table-column prop="publisher" label="发布人" width="120" />
        <el-table-column prop="published_at" label="发布时间" width="180">
          <template #default="{ row }">
            <span class="cell-time">{{ row.published_at || row.created_at }}</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="110" align="right">
          <template #default="{ row }">
            <el-button
              v-if="canPublish && row.status !== 'published'"
              link
              type="primary"
              :loading="rollingBackId === row.id"
              @click="rollback(row)"
            >
              回滚到此版
            </el-button>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <!-- 预演结果 -->
    <el-dialog v-model="previewVisible" title="变更影响预演" width="920px" destroy-on-close>
      <template v-if="preview">
        <el-alert
          type="info"
          :closable="false"
          show-icon
          :title="`按 ${preview.year} 年全量试算 ${preview.scored} 段管段（${preview.version}），仅预演，不写入数据库`"
        />
        <div class="preview-stats">
          <div class="stat"><span class="stat-value">{{ preview.changed }}</span><span>分数变化</span></div>
          <div class="stat"><span class="stat-value up">{{ preview.upgraded }}</span><span>等级上升</span></div>
          <div class="stat"><span class="stat-value down">{{ preview.downgraded }}</span><span>等级下降</span></div>
          <div class="stat"><span class="stat-value">{{ preview.levelChanged }}</span><span>等级变动</span></div>
          <div class="stat"><span class="stat-value">{{ preview.avgDelta.toFixed(2) }}</span><span>平均分差</span></div>
        </div>

        <el-row :gutter="16">
          <el-col :span="12">
            <h4 class="preview-title">调整前等级分布</h4>
            <el-table :data="Object.entries(preview.beforeDistribution).map(([level, count]) => ({ level, count }))" size="small">
              <el-table-column prop="level" label="等级" />
              <el-table-column prop="count" label="管段数" align="right" />
            </el-table>
          </el-col>
          <el-col :span="12">
            <h4 class="preview-title">调整后等级分布</h4>
            <el-table :data="Object.entries(preview.afterDistribution).map(([level, count]) => ({ level, count }))" size="small">
              <el-table-column prop="level" label="等级" />
              <el-table-column prop="count" label="管段数" align="right" />
            </el-table>
          </el-col>
        </el-row>

        <h4 class="preview-title">分数变化最大的管段（最多 10 条）</h4>
        <el-table :data="preview.samples" size="small" max-height="260">
          <el-table-column prop="pipeNo" label="管段编号" width="140" />
          <el-table-column prop="road" label="道路" min-width="140" show-overflow-tooltip />
          <el-table-column prop="beforeScore" label="调整前" width="90" align="right" />
          <el-table-column prop="afterScore" label="调整后" width="90" align="right" />
          <el-table-column label="分差" width="90" align="right">
            <template #default="{ row }">
              <span :class="row.delta > 0 ? 'up' : row.delta < 0 ? 'down' : ''">
                {{ row.delta > 0 ? '+' : '' }}{{ row.delta }}
              </span>
            </template>
          </el-table-column>
          <el-table-column label="等级变化" min-width="150">
            <template #default="{ row }">
              <span>{{ row.beforeLevel }} → {{ row.afterLevel }}</span>
            </template>
          </el-table-column>
        </el-table>
      </template>
      <template #footer>
        <el-button @click="previewVisible = false">关闭</el-button>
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

.year-label {
  color: #64748b;
  font-size: 13px;
}

.current-card {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.current-main {
  display: flex;
  align-items: center;
  gap: 10px;
}

.current-note {
  color: #0f172a;
  font-weight: 500;
}

.current-meta {
  display: flex;
  gap: 18px;
  color: #64748b;
  font-size: 13px;
}

.dim-card {
  padding-bottom: 4px;
}

.dim-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 8px;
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

.levels {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 14px;
  padding-bottom: 14px;
  border-bottom: 1px dashed #e2e8f0;
}

.levels-title {
  font-weight: 600;
  color: #0f172a;
}

.level-item {
  display: flex;
  align-items: center;
  gap: 6px;
  color: #334155;
  font-size: 13px;
}

.level-dot {
  width: 10px;
  height: 10px;
  border-radius: 50%;
}

.level-dot.high {
  background: #dc2626;
}

.level-dot.medium-high {
  background: #f59e0b;
}

.level-dot.medium {
  background: #3b82f6;
}

.level-hint {
  color: #94a3b8;
  font-size: 12px;
}

.submit-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding-top: 14px;
}

.submit-left {
  display: flex;
  align-items: center;
  gap: 10px;
  flex: 1;
  min-width: 280px;
}

.total-label {
  color: #64748b;
  font-size: 13px;
}

.note-input {
  max-width: 320px;
}

.submit-right {
  display: flex;
  gap: 8px;
}

.readonly-hint {
  margin: 10px 0 0;
  color: #94a3b8;
  font-size: 12px;
}

.preview-stats {
  display: flex;
  gap: 12px;
  margin: 14px 0;
}

.stat {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 2px;
  padding: 10px 0;
  border-radius: 8px;
  background: #f8fafc;
  color: #64748b;
  font-size: 12px;
}

.stat-value {
  font-size: 20px;
  font-weight: 600;
  color: #0f172a;
}

.stat-value.up,
.up {
  color: #dc2626;
}

.stat-value.down,
.down {
  color: #16a34a;
}

.preview-title {
  margin: 12px 0 8px;
  font-size: 14px;
  color: #0f172a;
}

.muted {
  color: #cbd5e1;
}

.cell-time {
  color: #64748b;
}
</style>