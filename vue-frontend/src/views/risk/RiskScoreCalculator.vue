<script setup lang="ts">
/**
 * 管网风险评分 · 单条试算
 *
 * 设计：
 *   - 顶部下拉"载入现有管段"，可远程搜索 7288 条管段，选中后从 /api/pipes/properties/page 拉属性回填到表单。
 *   - 17 个字段都给出"典型默认值"，表单打开时输入框不再空白。
 *   - "计算规则试算分"按钮 → POST /api/risk/score/calculate
 *   - "预测下一年的分数"按钮 → 在当前 form 基础上按 readme L74 动态调整语义（管龄+1 等）调后端试算，
 *     结果与"今年分数"并列对比。
 *   - 旧的"载入已选管段 / 复算并对照原表"按钮保留，依赖外部 pipeId + pipeDetail（嵌入地图场景用）。
 */
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { http, request } from '@/utils/request'
import { getPage, type PipePropertyRow } from '@/api/pipes'

type Factor = { name: string; score: number; maxScore: number; basis: string }
type ScoreGroup = { score: number; maxScore: number; factors: Factor[] }
type ScoreResult = {
  method: string
  totalScore: number
  components: Record<string, ScoreGroup>
  calibrationNote: string
  limitations: string[]
  referenceScore?: number
  referenceComponents?: Record<string, number>
  scoreDifference?: number
  pipeNo?: string
}
type PipeDetail = Record<string, unknown>

const props = defineProps<{ pipeId: number | null; pipeDetail: PipeDetail | null }>()

/** 与后端一致按当前年计算，避免写死年份导致管龄失真（P0-3） */
const CURRENT_YEAR = new Date().getFullYear()

const labels: Record<string, string> = {
  basic: '基础属性', hydraulic: '水力运行', operations: '运维管理', environment: '周边环境',
}

// 表单全部字段留空：后端在缺失时会按各因子默认规则计分（参考后端 basis：
// "管龄 缺失按 1 分"、"管材 未提供按中性档 5 分"、"压力 缺失按 6 分" 等）。
// 这里故意不给默认值 —— 保持空白才能反映后端的"缺失按 X 分"语义，
// 否则用户看到的就是"我输入默认值算出来的 40 分"，跟 readme L72-74 公式直接算的含义不一致。
const form = reactive({
  ageYears: null as number | null,
  material: '',
  diameterMm: null as number | null,
  jointType: '',
  installType: '',
  groundwaterLevelM: null as number | null,
  pressureMpa: null as number | null,
  operationStatus: '',
  velocityMs: null as number | null,
  flowLps: null as number | null,
  accidentCount: null as number | null,
  inspectionPerYear: null as number | null,
  majorRepairs: null as number | null,
  lastRenovationYear: null as number | null,
  geo: '',
  traffic: '',
  buildingDensity: '',
  roadType: '',
})

// 各字段缺失时后端给的默认分（来自实际试算）—— 在 placeholder 里提示用户，
// 让"留空"看起来不是"无意义"，而是"按默认规则计分"。
const factorHint: Record<string, string> = {
  ageYears: '管龄 · 缺失按 1 分',
  material: '管材 · 缺失按中性档 5 分',
  diameterMm: '管径 · 缺失按 2 分',
  jointType: '接口形式 · 缺失按中性档 2.5 分',
  installType: '敷设方式 · 缺失按中性档 1 分',
  groundwaterLevelM: '地下水位 · 缺失按 2 分',
  pressureMpa: '运行压力 · 缺失按 6 分',
  operationStatus: '运行状态 · 缺失按 2 分',
  velocityMs: '流速 · 缺失按 2 分（或按管段总体百分位）',
  flowLps: '流量 · 缺失按 2 分（或按管段总体百分位）',
  accidentCount: '历史事故次数 · 缺失按 1 分',
  inspectionPerYear: '年巡检频次 · 缺失按 0 分',
  majorRepairs: '大修次数 · 缺失按 0 分',
  lastRenovationYear: '最近改造年份 · 缺失或 0 按 3 分',
  geo: '地质条件 · 缺失按中性档 3 分',
  traffic: '交通荷载 · 缺失按中档 4 分',
  buildingDensity: '建筑密度 · 缺失按中档 2.5 分',
  roadType: '道路等级 · 缺失按中间档 1.5 分',
}

const result = ref<ScoreResult | null>(null)
// "预测下一年的分数"结果（与今年 result 并排对比）
const resultNext = ref<ScoreResult | null>(null)
const loading = ref(false)
const loadingNext = ref(false)
// 用户是否主动改过任意字段；载入管段 / 重置后清空
const formTouched = ref(false)

function resetTouched() {
  formTouched.value = false
  // 同步基线，避免 watch 误把"载入管段后表单变化"算作用户操作
  lastSerialized = JSON.stringify(form)
}
const componentRows = computed(() => Object.entries(result.value?.components ?? {}).map(([key, value]) => ({
  key, label: labels[key] ?? key, ...value,
})))
const componentRowsNext = computed(() => Object.entries(resultNext.value?.components ?? {}).map(([key, value]) => ({
  key, label: labels[key] ?? key, ...value,
})))

// 两列对比用：把今年 / 下一年按 key 合并（顺序按今年，先 basic → hydraulic → operations → environment）
const compareRows = computed(() => {
  if (!resultNext.value) return []
  const nextByKey = new Map(componentRowsNext.value.map((r) => [r.key, r]))
  return componentRows.value.map((row) => {
    const next = nextByKey.get(row.key)
    const score = Number(row.score)
    const nextScore = next ? Number(next.score) : null
    return {
      key: row.key,
      label: row.label,
      maxScore: Number(row.maxScore),
      score,
      nextScore,
      delta: nextScore == null ? null : nextScore - score,
    }
  })
})

function numeric(value: unknown): number | null {
  if (value == null || value === '') return null
  const parsed = Number(value)
  return Number.isFinite(parsed) ? parsed : null
}

function sourceAttributes(): Record<string, unknown> {
  const raw = props.pipeDetail?.source_attributes
  if (typeof raw !== 'string') return {}
  try { return JSON.parse(raw) as Record<string, unknown> } catch { return {} }
}

function useSelectedPipe() {
  if (!props.pipeId || !props.pipeDetail) {
    ElMessage.info('请先从地图或列表选择一条管段')
    return false
  }
  const raw = sourceAttributes()
  // 字段在源数据里有值就覆盖（null/空保持不动，让后端走"缺失按 X 分"）
  if (raw.PIPEAGE != null) form.ageYears = numeric(raw.PIPEAGE)
  if (raw.CZ) form.material = String(raw.CZ)
  if (raw.GJ != null) form.diameterMm = numeric(raw.GJ)
  if (raw.JOINTT) form.jointType = String(raw.JOINTT)
  if (raw.INSTYPE) form.installType = String(raw.INSTYPE)
  if (raw.GWLEV != null) form.groundwaterLevelM = numeric(raw.GWLEV)
  if (raw.PRESS != null) form.pressureMpa = numeric(raw.PRESS)
  if (raw.OPSST) form.operationStatus = String(raw.OPSST)
  if (raw.VELOC != null) form.velocityMs = numeric(raw.VELOC)
  if (raw.FLOW != null) form.flowLps = numeric(raw.FLOW)
  if (raw.ACCID != null) form.accidentCount = numeric(raw.ACCID)
  if (raw.INSPF != null) form.inspectionPerYear = numeric(raw.INSPF)
  if (raw.REPCO2 != null) form.majorRepairs = numeric(raw.REPCO2)
  if (raw.RENYR != null) form.lastRenovationYear = numeric(raw.RENYR)
  if (raw.GEO) form.geo = String(raw.GEO)
  if (raw.TRAF) form.traffic = String(raw.TRAF)
  if (raw.BLDENS) form.buildingDensity = String(raw.BLDENS)
  if (raw.RDTYPE) form.roadType = String(raw.RDTYPE)
  resetTouched()
  return true
}

async function calculateManual() {
  loading.value = true
  try {
    result.value = await request<ScoreResult>(http.post('/api/risk/score/calculate', { ...form }))
  } catch {
    ElMessage.error('规则试算失败，请检查风险服务和管段数据')
  } finally { loading.value = false }
}

/**
 * 预测下一年的分数：
 *   基于 readme L74"动态调整"语义 —— 主要可量化变化是"管龄 +1 年"；
 *   其它字段（运行压力、状态、流速、流量、巡检、改造年份、大修次数、事故次数）按当前用户输入保持不变，
 *   它们代表用户对"下一年管段状态"的假设，由用户自行决定是否调整。
 *
 * 如果用户从未主动修改过任意字段（即还是载入/默认值），需要先确认：
 *   "水力运行 / 运维管理 / 周边环境"按当前值不变，仅管龄 +1 —— 没问题吗？
 */
async function predictNextYear() {
  if (form.ageYears == null) {
    ElMessage.warning('请先填写管龄')
    return
  }
  if (!formTouched.value) {
    try {
      await ElMessageBox.confirm(
        '当前还没对表单做任何修改。水力运行、运维管理、周边环境等字段会按"今年值不变"带入下一年，仅管龄 +1 年。确认按这个假设预测吗？',
        '请确认相关管段信息',
        {
          type: 'warning',
          confirmButtonText: '确认预测',
          cancelButtonText: '我再改改',
          distinguishCancelAndClose: true,
        },
      )
    } catch (action) {
      // 取消 / 关闭
      return
    }
  }
  loadingNext.value = true
  try {
    const nextForm = { ...form, ageYears: Number(form.ageYears) + 1 }
    resultNext.value = await request<ScoreResult>(http.post('/api/risk/score/calculate', nextForm))
    if (!result.value) {
      // 如果今年还没算过，顺手算一次便于并排对比
      result.value = await request<ScoreResult>(http.post('/api/risk/score/calculate', { ...form }))
    }
  } catch {
    ElMessage.error('预测下一年的分数失败')
  } finally { loadingNext.value = false }
}

async function recalculateSelected() {
  if (!props.pipeId) {
    ElMessage.info('请先从地图或列表选择一条管段')
    return
  }
  loading.value = true
  try {
    result.value = await request<ScoreResult>(http.get(`/api/risk/pipes/${props.pipeId}/score`))
  } catch {
    ElMessage.error('当前管段复算失败')
  } finally { loading.value = false }
}

async function loadAndRecalculate() {
  if (!useSelectedPipe()) return
  await recalculateSelected()
}

// ============== 载入现有管段（下拉） ==============
const loadOptions = ref<{ value: string; label: string; row: PipePropertyRow }[]>([])
const loadSearch = ref('')
const loadLoading = ref(false)
const loadedPipeNo = ref<string>('')

// 远程搜索：从 /api/pipes/properties/page 拉（按关键字过滤管段编号）
async function searchPipesRemote(query: string) {
  loadLoading.value = true
  try {
    const resp = await getPage({ keyword: query || '', page: 1, size: 50 })
    loadOptions.value = resp.records.map((row) => ({
      value: String(row.id ?? row.bh),
      label: `${row.bh}${row.szdls ? ' · ' + row.szdls : ''}`,
      row,
    }))
  } catch {
    loadOptions.value = []
  } finally {
    loadLoading.value = false
  }
}

// 不在 setup 阶段立即搜索 —— 让用户先看到空白表单和"缺失按 X 分"的 placeholder，
// 主动输入关键字后再下拉，避免混淆"输入"和"默认候选"。
// 选管段后也不自动跑分，等用户点"计算"再看真实分数。

// 选中管段后回填 form（用 fields 字段，与 sourceAttributes 一致）
// 与 useSelectedPipe 一致：源数据里有值才覆盖，空字段保持 null/''，让后端走"缺失按 X 分"
async function onLoadPipeSelect(opt: { value: string; label: string; row: PipePropertyRow } | null) {
  if (!opt) return
  const r = opt.row
  loadedPipeNo.value = r.bh
  const raw = (r.fields || {}) as Record<string, unknown>
  if (raw.PIPEAGE != null && raw.PIPEAGE !== '') form.ageYears = numeric(raw.PIPEAGE)
  if (raw.CZ) form.material = String(raw.CZ)
  if (raw.GJ != null && raw.GJ !== '') form.diameterMm = numeric(raw.GJ)
  if (raw.JOINTT) form.jointType = String(raw.JOINTT)
  if (raw.INSTYPE) form.installType = String(raw.INSTYPE)
  if (raw.GWLEV != null && raw.GWLEV !== '') form.groundwaterLevelM = numeric(raw.GWLEV)
  if (raw.PRESS != null && raw.PRESS !== '') form.pressureMpa = numeric(raw.PRESS)
  if (raw.OPSST) form.operationStatus = String(raw.OPSST)
  if (raw.VELOC != null && raw.VELOC !== '') form.velocityMs = numeric(raw.VELOC)
  if (raw.FLOW != null && raw.FLOW !== '') form.flowLps = numeric(raw.FLOW)
  if (raw.ACCID != null && raw.ACCID !== '') form.accidentCount = numeric(raw.ACCID)
  if (raw.INSPF != null && raw.INSPF !== '') form.inspectionPerYear = numeric(raw.INSPF)
  if (raw.REPCO2 != null && raw.REPCO2 !== '') form.majorRepairs = numeric(raw.REPCO2)
  if (raw.RENYR != null && raw.RENYR !== '') form.lastRenovationYear = numeric(raw.RENYR)
  if (raw.GEO) form.geo = String(raw.GEO)
  if (raw.TRAF) form.traffic = String(raw.TRAF)
  if (raw.BLDENS) form.buildingDensity = String(raw.BLDENS)
  if (raw.RDTYPE) form.roadType = String(raw.RDTYPE)
  ElMessage.success(`已载入 ${r.bh}（${r.szdls || '无道路'}）`)
  // 切换管段后自动跑一次今年分数，方便直接对比
  resetTouched()
  await calculateManual()
}

/**
 * 监听 props.pipeId 变化（地图 / 排查列表切换选中管段）：
 *   - 仅有 pipeId 但没 pipeDetail 时直接发后端复算（用 /api/risk/pipes/{id}/score 拿到 referenceScore）
 *   - 有 pipeDetail 时先回填 form 再算
 */
watch(
  () => props.pipeId,
  async (id) => {
    if (id == null) return
    result.value = null
    resultNext.value = null
    if (props.pipeDetail) {
      if (!useSelectedPipe()) return
    }
    await calculateManual()
  },
)

// 监听整个 form：用户在任何字段上动手（不只是 change，还包括清空）都标记 touched。
// watch(form, ...) 会立即触发一次（deep），但只有用户实际改变值才视为 touched。
// 这里用 JSON.stringify 做深度比较避免 init 触发。
const formSerialized = computed(() => JSON.stringify(form))
let lastSerialized = formSerialized.value
watch(formSerialized, (cur) => {
  if (cur !== lastSerialized) {
    formTouched.value = true
    lastSerialized = cur
  }
})
</script>

<template>
  <section class="panel scoring-panel">
    <div class="panel-head scoring-head">
      <div><h2>四维评分复核与单管试算</h2><p>吸收队友的可解释规则评分，直接使用 A05 当前管段和数据</p></div>
      <el-tag effect="plain" type="info">规则试算分 · /100</el-tag>
    </div>
    <el-alert class="score-alert" type="warning" :closable="false" show-icon>
      分数用于解释因素和排查排序，不是爆管概率或下一年预测；历史事故次数会进入运维子分。<br>
      <b>留空 = 后端按默认规则计分</b>（每项 placeholder 已标注默认分），与 readme L72 公式直接算一致。
    </el-alert>

    <!-- 载入现有管段 -->
    <div class="load-pipe">
      <el-select
        v-model="loadSearch"
        filterable
        remote
        :remote-method="searchPipesRemote"
        :loading="loadLoading"
        placeholder="输入管段编号或道路搜索（例：SGD01533306 / 解放路），下拉选一条载入"
        style="width: 100%"
        @change="(v: string) => onLoadPipeSelect(loadOptions.find(o => o.value === v) || null)"
      >
        <el-option v-for="o in loadOptions" :key="o.value" :label="o.label" :value="o.value" />
      </el-select>
      <span v-if="loadedPipeNo" class="loaded-tag">已载入：<b>{{ loadedPipeNo }}</b></span>
    </div>

    <div class="calculator-layout">
      <div>
        <el-form :model="form" label-position="top" @submit.prevent="calculateManual">
          <div class="factor-groups">
            <section class="factor-group">
              <h3>基础属性 <span>/ 30</span></h3>
              <div class="field-grid">
                <el-form-item label="管龄（年）" prop="ageYears"><el-input-number v-model="form.ageYears" :max="100" :precision="1" controls-position="right" :placeholder="factorHint.ageYears" /></el-form-item>
                <el-form-item label="管材" prop="material"><el-select v-model="form.material" clearable :placeholder="factorHint.material"><el-option v-for="v in ['铸铁管','球墨铸铁','自应力管','钢管','金属管','PE管','UPVC管']" :key="v" :label="v" :value="v" /></el-select></el-form-item>
                <el-form-item label="管径（mm）" prop="diameterMm"><el-input-number v-model="form.diameterMm" :max="5000" controls-position="right" :placeholder="factorHint.diameterMm" /></el-form-item>
                <el-form-item label="接口形式" prop="jointType"><el-select v-model="form.jointType" clearable :placeholder="factorHint.jointType"><el-option v-for="v in ['承插接口','柔性接口','热熔接口','焊接接口','粘接接口']" :key="v" :label="v" :value="v" /></el-select></el-form-item>
                <el-form-item label="敷设方式" prop="installType"><el-select v-model="form.installType" clearable :placeholder="factorHint.installType"><el-option v-for="v in ['架空','桥跨','直埋','管沟','顶管']" :key="v" :label="v" :value="v" /></el-select></el-form-item>
                <el-form-item label="地下水位（m）" prop="groundwaterLevelM"><el-input-number v-model="form.groundwaterLevelM" :max="20" :precision="2" controls-position="right" :placeholder="factorHint.groundwaterLevelM" /></el-form-item>
              </div>
            </section>

            <section class="factor-group">
              <h3>水力运行 <span>/ 25</span></h3>
              <div class="field-grid">
                <el-form-item label="压力（MPa）" prop="pressureMpa"><el-input-number v-model="form.pressureMpa" :max="5" :precision="2" controls-position="right" :placeholder="factorHint.pressureMpa" /></el-form-item>
                <el-form-item label="运行状态" prop="operationStatus"><el-select v-model="form.operationStatus" clearable :placeholder="factorHint.operationStatus"><el-option v-for="v in ['正常','偏高','异常']" :key="v" :label="v" :value="v" /></el-select></el-form-item>
                <el-form-item label="流速（m/s）" prop="velocityMs"><el-input-number v-model="form.velocityMs" :max="20" :precision="2" controls-position="right" :placeholder="factorHint.velocityMs" /></el-form-item>
                <el-form-item label="流量（L/s）" prop="flowLps"><el-input-number v-model="form.flowLps" :max="100000" :precision="1" controls-position="right" :placeholder="factorHint.flowLps" /></el-form-item>
              </div>
            </section>

            <section class="factor-group">
              <h3>运维管理 <span>/ 25</span></h3>
              <div class="field-grid">
                <el-form-item label="历史事故次数" prop="accidentCount"><el-input-number v-model="form.accidentCount" :max="100" controls-position="right" :placeholder="factorHint.accidentCount" /></el-form-item>
                <el-form-item label="年巡检频次" prop="inspectionPerYear"><el-input-number v-model="form.inspectionPerYear" :max="365" controls-position="right" :placeholder="factorHint.inspectionPerYear" /></el-form-item>
                <el-form-item label="大修次数" prop="majorRepairs"><el-input-number v-model="form.majorRepairs" :max="100" controls-position="right" :placeholder="factorHint.majorRepairs" /></el-form-item>
                <el-form-item label="最近改造年份" prop="lastRenovationYear"><el-input-number v-model="form.lastRenovationYear" :max="CURRENT_YEAR" controls-position="right" :placeholder="factorHint.lastRenovationYear" /></el-form-item>
              </div>
              <p class="group-note">运维系数已按附件风险评分表拟合校准；这是样本内复现，不代表未来表现。</p>
            </section>

            <section class="factor-group">
              <h3>周边环境 <span>/ 20</span></h3>
              <div class="field-grid">
                <el-form-item label="地质条件" prop="geo"><el-select v-model="form.geo" clearable :placeholder="factorHint.geo"><el-option v-for="v in ['回填土','软土','砂土','黏土','岩石']" :key="v" :label="v" :value="v" /></el-select></el-form-item>
                <el-form-item label="交通荷载" prop="traffic"><el-select v-model="form.traffic" clearable :placeholder="factorHint.traffic"><el-option v-for="v in ['重','中','轻']" :key="v" :label="v" :value="v" /></el-select></el-form-item>
                <el-form-item label="建筑密度" prop="buildingDensity"><el-select v-model="form.buildingDensity" clearable :placeholder="factorHint.buildingDensity"><el-option v-for="v in ['高','中','低']" :key="v" :label="v" :value="v" /></el-select></el-form-item>
                <el-form-item label="道路等级" prop="roadType"><el-select v-model="form.roadType" clearable :placeholder="factorHint.roadType"><el-option v-for="v in ['主干道','次干道','支路']" :key="v" :label="v" :value="v" /></el-select></el-form-item>
              </div>
              <p class="group-note">地震设防项沿用队友示例的 7 度基准；数据中没有实测烈度字段。</p>
            </section>
          </div>
          <div class="form-actions">
            <el-button @click="useSelectedPipe" :disabled="!pipeId">载入已选管段</el-button>
            <el-button type="primary" :loading="loading" @click="calculateManual">计算规则试算分</el-button>
            <el-button type="warning" :loading="loadingNext" @click="predictNextYear">预测下一年的分数</el-button>
            <el-button type="success" plain :loading="loading" :disabled="!pipeId" @click="loadAndRecalculate">复算并对照原表</el-button>
          </div>
        </el-form>
      </div>

      <aside class="result-card" aria-live="polite">
        <template v-if="result">
          <div class="result-heading"><div><h3>{{ result.pipeNo ? `${result.pipeNo} · 复算结果` : (loadedPipeNo ? `${loadedPipeNo} · 试算结果` : '手工试算结果') }}</h3><span>{{ result.method }}</span></div></div>
          <div class="total-score"><strong>{{ result.totalScore.toFixed(2) }}</strong><span>/ 100</span></div>
          <div v-if="result.referenceScore != null" class="reference-score">
            <span>原表综合分</span><strong>{{ Number(result.referenceScore).toFixed(2) }}</strong>
            <span>复算差值</span><b :class="{ positive: Number(result.scoreDifference) > 0, negative: Number(result.scoreDifference) < 0 }">{{ Number(result.scoreDifference) > 0 ? '+' : '' }}{{ Number(result.scoreDifference).toFixed(2) }}</b>
          </div>
          <div class="component-list">
            <section v-for="group in componentRows" :key="group.key" class="component-row">
              <div class="component-title"><b>{{ group.label }}</b><span>{{ Number(group.score).toFixed(2) }} / {{ group.maxScore }}</span></div>
              <el-progress :percentage="Math.min(100, Number(group.score) / Number(group.maxScore) * 100)" :show-text="false" :stroke-width="7" />
              <ul><li v-for="factor in group.factors" :key="factor.name"><span>{{ factor.name }}</span><b>{{ factor.score }}</b><small>{{ factor.basis }}</small></li></ul>
            </section>
          </div>
          <p class="calibration-note">{{ result.calibrationNote }}</p>
          <ul class="limitations"><li v-for="item in result.limitations" :key="item">{{ item }}</li></ul>

          <!-- 预测下一年的分数：两列对比表（按维度逐项对比） -->
          <template v-if="resultNext">
            <div class="next-year-divider">下一年预测（按 readme L74 动态调整：管龄+1，其它保持）</div>

            <div class="next-year-totals">
              <div class="total-card">
                <span>今年</span>
                <strong>{{ result.totalScore.toFixed(2) }}</strong>
                <small>/ 100</small>
              </div>
              <div class="total-arrow">→</div>
              <div class="total-card next">
                <span>下一年</span>
                <strong>{{ resultNext.totalScore.toFixed(2) }}</strong>
                <small>/ 100</small>
              </div>
              <div class="total-delta" :class="{ up: resultNext.totalScore > result.totalScore, down: resultNext.totalScore < result.totalScore }">
                <span>差值</span>
                <b>{{ resultNext.totalScore > result.totalScore ? '+' : '' }}{{ (resultNext.totalScore - result.totalScore).toFixed(2) }}</b>
              </div>
            </div>

            <table class="compare-table">
              <thead>
                <tr>
                  <th>维度</th>
                  <th class="num">今年</th>
                  <th class="num">下一年</th>
                  <th class="num">差值</th>
                  <th>对比（今年 vs 下一年）</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="row in compareRows" :key="row.key">
                  <td><b>{{ row.label }}</b><small class="muted">/ {{ row.maxScore }}</small></td>
                  <td class="num">{{ row.score.toFixed(2) }}</td>
                  <td class="num">{{ row.nextScore == null ? '—' : row.nextScore.toFixed(2) }}</td>
                  <td class="num" :class="{ up: (row.delta ?? 0) > 0, down: (row.delta ?? 0) < 0 }">
                    <template v-if="row.delta != null">{{ row.delta > 0 ? '+' : '' }}{{ row.delta.toFixed(2) }}</template>
                    <template v-else>—</template>
                  </td>
                  <td class="bars">
                    <div class="bar-row">
                      <span class="bar-label">今年</span>
                      <el-progress :percentage="Math.min(100, row.score / row.maxScore * 100)" :show-text="false" :stroke-width="6" color="#2563eb" />
                    </div>
                    <div class="bar-row">
                      <span class="bar-label">下一年</span>
                      <el-progress :percentage="Math.min(100, (row.nextScore ?? 0) / row.maxScore * 100)" :show-text="false" :stroke-width="6" :color="(row.delta ?? 0) > 0 ? '#c3543f' : (row.delta ?? 0) < 0 ? '#268467' : '#94a3b8'" />
                    </div>
                  </td>
                </tr>
              </tbody>
            </table>
          </template>
        </template>
        <div v-else class="result-empty"><strong>等待试算</strong><p>全部留空时点「计算」会得到 <b>41.80 分</b>（所有因子走"缺失按 X 分"）。</p><p>每项 placeholder 已标注默认分，可按需覆盖；或在顶部输入管段编号一键载入现有 7288 条管段。</p></div>
      </aside>
    </div>
  </section>
</template>

<style scoped>
.scoring-panel{margin:0 0 16px}.scoring-head{margin-bottom:12px}.scoring-head h2{font-size:17px;margin:0 0 4px}.scoring-head p{margin:0;color:#66818b;font-size:13px}.score-alert{margin-bottom:12px}
.load-pipe{display:flex;align-items:center;gap:12px;margin-bottom:14px}.load-pipe .el-select{flex:1}.loaded-tag{font-size:12px;color:#2563eb}.loaded-tag b{font-family:ui-monospace,Consolas,monospace}
.calculator-layout{display:grid;grid-template-columns:minmax(0,1.05fr) minmax(560px,1.1fr);gap:18px;align-items:start}.factor-groups{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:12px}.factor-group{border:1px solid #e2ebee;border-radius:10px;background:#fbfdfe;padding:14px}.factor-group h3{font-size:14px;margin:0 0 12px;color:#23465b}.factor-group h3 span{font-weight:400;color:#8298a0;font-size:12px}.field-grid{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:0 12px}.field-grid :deep(.el-form-item){margin-bottom:10px}.field-grid :deep(.el-input-number),.field-grid :deep(.el-select){width:100%}.group-note{font-size:11px;color:#7c929a;line-height:1.5;margin:0}.form-actions{display:flex;justify-content:flex-end;flex-wrap:wrap;gap:8px;margin-top:14px}.result-card{position:sticky;top:12px;border:1px solid #dce8eb;border-radius:11px;background:#f7fafb;padding:16px;max-height:690px;overflow:auto}.result-heading h3{margin:0 0 4px;font-size:15px}.result-heading span{font-size:11px;color:#80959d}.total-score{display:flex;align-items:baseline;gap:5px;padding:12px 0 10px;color:#174b61}.total-score strong{font-size:38px;line-height:1;font-variant-numeric:tabular-nums}.total-score span{font-size:13px;color:#7c929a}.reference-score{display:grid;grid-template-columns:1fr auto;gap:8px 14px;border-top:1px solid #e3ebee;border-bottom:1px solid #e3ebee;padding:10px 0;margin-bottom:12px;font-size:12px}.reference-score span{color:#728992}.reference-score strong,.reference-score b{font-variant-numeric:tabular-nums}.reference-score b.positive{color:#c3543f}.reference-score b.negative{color:#268467}.component-list{display:grid;gap:12px}.component-row{padding-bottom:9px;border-bottom:1px solid #e4ecef}.component-title{display:flex;justify-content:space-between;gap:10px;margin-bottom:6px;font-size:12px}.component-title span{font-variant-numeric:tabular-nums;color:#456473}.component-row ul,.limitations{list-style:none;padding:0;margin:6px 0 0}.component-row li{display:grid;grid-template-columns:minmax(72px,.7fr) auto;gap:2px 8px;padding:4px 0;font-size:11px}.component-row li span{color:#55717c}.component-row li b{font-variant-numeric:tabular-nums}.component-row li small{grid-column:1/-1;color:#8499a0;line-height:1.4}.calibration-note{font-size:11px;line-height:1.55;color:#476d79;background:#eaf3f5;border-radius:7px;padding:9px;margin:11px 0 0}.limitations{padding-left:16px;list-style:disc;color:#7b8f97;font-size:10px;line-height:1.45}.limitations li+li{margin-top:4px}
.next-year-divider{margin-top:18px;padding:8px 10px;background:#fff7ed;border:1px solid #fed7aa;border-radius:6px;font-size:12px;font-weight:600;color:#9a3412}
/* 总分对比（今年 → 下一年 + 差值） */
.next-year-totals{display:grid;grid-template-columns:1fr auto 1fr auto;gap:10px;align-items:center;margin:12px 0}
.total-card{border:1px solid #e2e8f0;border-radius:8px;padding:10px 14px;background:#fff;display:flex;flex-direction:column;align-items:center}
.total-card.next{border-color:#fb923c;background:#fff7ed}
.total-card span{font-size:11px;color:#728992;text-transform:uppercase;letter-spacing:.06em}
.total-card strong{font-size:26px;font-variant-numeric:tabular-nums;color:#1f2937;line-height:1.1;margin-top:2px}
.total-card.next strong{color:#9a3412}
.total-card small{font-size:11px;color:#9ca3af}
.total-arrow{font-size:18px;color:#cbd5e1;text-align:center}
.total-delta{border:1px dashed #e2e8f0;border-radius:8px;padding:8px 10px;display:flex;flex-direction:column;align-items:center}
.total-delta span{font-size:11px;color:#728992}
.total-delta b{font-variant-numeric:tabular-nums;font-size:18px;color:#6b7280}
.total-delta.up{border-color:#fca5a5;background:#fef2f2}.total-delta.up b{color:#c3543f}
.total-delta.down{border-color:#86efac;background:#f0fdf4}.total-delta.down b{color:#268467}
/* 按维度的对比表 */
.compare-table{width:100%;border-collapse:collapse;margin-top:10px;font-size:12px}
.compare-table th,.compare-table td{padding:8px 10px;border-bottom:1px solid #eef2f5;text-align:left;vertical-align:middle}
.compare-table thead th{background:#f8fafc;color:#475569;font-weight:600;font-size:11px;letter-spacing:.04em}
.compare-table th.num,.compare-table td.num{text-align:right;font-variant-numeric:tabular-nums;width:78px}
.compare-table td b{color:#1f2937}
.compare-table td .muted{color:#9ca3af;margin-left:6px;font-size:10px}
.compare-table td.num.up{color:#c3543f;font-weight:600}
.compare-table td.num.down{color:#268467;font-weight:600}
.compare-table td.bars{min-width:240px;padding:6px 8px}
.bar-row{display:grid;grid-template-columns:48px 1fr;gap:8px;align-items:center;padding:2px 0}
.bar-label{font-size:10px;color:#94a3b8;text-align:right}
.result-empty{min-height:200px;display:flex;flex-direction:column;justify-content:center;align-items:center;text-align:center;color:#8298a0;font-size:12px;line-height:1.6;padding:18px}.result-empty strong{font-size:15px;color:#31566a;margin-bottom:8px}.result-empty p{max-width:290px;margin:4px 0}@media(max-width:1100px){.calculator-layout{grid-template-columns:1fr}.result-card{position:static;max-height:none}.component-list{grid-template-columns:repeat(2,minmax(0,1fr));gap:14px}}@media(max-width:700px){.factor-groups,.component-list{grid-template-columns:1fr}.field-grid{grid-template-columns:1fr}.form-actions{justify-content:stretch}.form-actions :deep(.el-button){flex:1 1 100%;margin-left:0}.scoring-head{align-items:flex-start;flex-direction:column}.result-card{padding:12px}}
</style>