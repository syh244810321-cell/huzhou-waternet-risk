<script setup lang="ts">
/**
 * 管网风险评估总览（改进设计 D2/D3/P0-2/P0-5/P0-6）。
 *
 * 顶部 stats                → /api/risk/overview/summary（与优先级同读 risk_snapshot）
 * 管网风险分布               → 嵌入 MapView，点击管段弹属性
 * 排查优先级                 → 服务端分页；模型排序分优先、规则分兜底；支持等级/关键字筛选与 CSV 导出
 * 风险分析抽屉               → /api/risk/pipes/{id}/analysis，展示根因/满分/规则编号/依据来源
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  createPipeEvent,
  fetchDispositionLedger,
  fetchPipeAttributes,
  fetchPipeEvents,
  fetchPipeImpact,
  fetchPipePlans,
  fetchRiskAnalysis,
  ignoreRiskPipe,
  persistPipeEventImpact,
  planRiskPipe,
  revisePipeAttributes,
  scanPipeEvents,
  verifyRiskPipe,
  type DispositionState,
  type PipeAttributeField,
  type PipeAttributesResp,
  type PipeEvent,
  type PipeImpact,
  type PipePlanCompare,
  type PriorityItem,
  type RiskAnalysis,
  type RiskLevelCount,
  type RiskSummary,
} from '@/api/risk'
import { useAuthStore } from '@/stores/auth'
import { http,request } from '@/utils/request'
import { resetPipes } from '@/api/gis'
import type { UserInfoResponse } from '@/types/auth'
import MapView from '@/views/risk/MapViewEmbed.vue'
import PipePropertiesEmbed from '@/views/risk/PipePropertiesEmbed.vue'
import RiskScoreCalculator from '@/views/risk/RiskScoreCalculator.vue'
import CatBoostLab from '@/views/risk/CatBoostLab.vue'
import RiskDecisionCard from './RiskDecisionCard.vue'
import {fetchRankReasons,type RankReason,fetchWorkspace,publishAssessment,fetchDecision,createInspectionPlan,dispatchDecisionBatch,fetchPipeSuggestions,type Decision,type InspectionPlan,type ProductScope,type Workspace} from '@/api/riskProduct'
const route = useRoute()
const scopeFilters = reactive({minDiameter:300,material:'',road:'',minAge:undefined as number|undefined,maxAge:undefined as number|undefined})
/** 管径档位（minDiameter 为下限口径）；custom 表示自定义下限 */
const DIAMETER_OPTIONS=[{value:100,label:'DN100 及以上'},{value:150,label:'DN150 及以上'},{value:200,label:'DN200 及以上'},{value:250,label:'DN250 及以上'},{value:300,label:'DN300 及以上（赛题）'},{value:400,label:'DN400 及以上'},{value:500,label:'DN500 及以上'},{value:600,label:'DN600 及以上'},{value:800,label:'DN800 及以上'},{value:1000,label:'DN1000 及以上'},{value:0,label:'全部管径'}]
const diameterChoice=ref<number|'custom'>(300)
const customDiameter=ref(300)
function onDiameterChange(){scopeFilters.minDiameter=diameterChoice.value==='custom'?customDiameter.value:diameterChoice.value}
/** 管段编号/道路联想选项：同一输入框支持两者检索（后端 q 同时匹配 pipe_no 与 road） */
const suggestLoading=ref(false)
const suggestPipes=ref<{bh:string;road:string}[]>([])
const suggestRoads=ref<string[]>([])
let suggestRequest=0
async function loadSuggestions(kw:string){
  const word=(kw||'').trim();const id=++suggestRequest;suggestLoading.value=true
  try{
    const res=await fetchPipeSuggestions(word,30)
    if(id!==suggestRequest)return
    suggestPipes.value=res.items.map(it=>({bh:it.pipe_no,road:it.road||''}))
    suggestRoads.value=[...new Set(res.items.map(it=>it.road).filter((r):r is string=>!!r))]
  }catch{if(id===suggestRequest){suggestPipes.value=[];suggestRoads.value=[]}}
  finally{if(id===suggestRequest)suggestLoading.value=false}
}
const canDisposition = computed(()=>useAuthStore().hasPerm('api:risk:disposition'))
const workspace = ref<Workspace|null>(null)
const materialOptions=ref<string[]>([])
const allPriorityItems = ref<PriorityItem[]>([])
const decisionVisible = ref(false), decisionLoading = ref(false), decisionError = ref('')
const decision = ref<Decision|null>(null)
const planQuota = ref(5), inspectionPlanLoading = ref(false), planVisible = ref(false)
const inspectionPlan = ref<InspectionPlan|null>(null)
const batchResults = ref<any[]>([])
let decisionRequest = 0
function currentScope():ProductScope {const kw=typeof priorityKeyword.value==='string'?priorityKeyword.value:'';return {year:yearTab.value,...scopeFilters,level:priorityLevel.value,q:kw.trim(),sort:prioritySort.value}}
function saveScope(){try{localStorage.setItem('huzhou-risk-scope-v2',JSON.stringify(currentScope()))}catch{/* private mode */}}
async function openDecision(pipeNo:string){const id=++decisionRequest;decisionVisible.value=true;decisionLoading.value=true;decision.value=null;decisionError.value='';try{const d=await fetchDecision(pipeNo,yearTab.value);if(id===decisionRequest)decision.value=d}catch(e){if(id===decisionRequest)decisionError.value=(e as Error).message}finally{if(id===decisionRequest)decisionLoading.value=false}}
async function generatePlan(){inspectionPlanLoading.value=true;batchResults.value=[];try{inspectionPlan.value=await createInspectionPlan(currentScope(),planQuota.value);planVisible.value=true}catch{/* request layer displays */}finally{inspectionPlanLoading.value=false}}
async function draftDecision(d:Decision){const item=allPriorityItems.value.find(p=>p.BH===d.pipeNo) || {BH:d.pipeNo,ID:null,road:d.road} as PriorityItem;batchMode.value=false;await openDispatch(item);draftBatchId.value=d.batchId;dispatchForm.dueAt=d.dueAt.replace('T',' ').slice(0,19);dispatchForm.remark=[d.recommendation,...d.steps,'验收：'+d.acceptance.join('；')].join('\n')}
const batchMode=ref(false),draftBatchId=ref('')
async function draftPlan(){const p=inspectionPlan.value;if(!p?.items.length)return;await draftDecision(p.items[0]!);batchMode.value=true;draftBatchId.value=p.batchId;dispatchForm.dueAt='';dispatchForm.remark='按辅助决策巡检计划逐项核验；每管段的完整证据由服务端保存。'}
const reasonRow = ref<PriorityItem|null>(null), reasonDrawerVisible = ref(false)
function openReason(p:PriorityItem){reasonRow.value=p;reasonDrawerVisible.value=true}
function onRowCommand(cmd:string,p:PriorityItem){
  if(cmd==='decision') void openDecision(p.BH)
  else if(cmd==='verify') void doVerify(p)
  else if(cmd==='plan') void doPlan(p)
  else if(cmd==='ignore') void doIgnore(p)
  else if(cmd==='analysis') openAnalysis(p)
}
function downloadEvidence(){const value=decisionVisible.value ? decision.value : inspectionPlan.value;if(!value)return;const u=URL.createObjectURL(new Blob([JSON.stringify(value,null,2)],{type:'application/json;charset=utf-8'}));const a=document.createElement('a');a.href=u;a.download='湖州水务-决策证据.json';a.click();URL.revokeObjectURL(u)}


const CURRENT_YEAR = new Date().getFullYear()
const router = useRouter()
const auth = useAuthStore()

/** 管网风险分布地图：用 ref 调 resetView 回到整张管网范围 */
const mapRef = ref<InstanceType<typeof MapView> | null>(null)
function resetMapView() {
  mapRef.value?.resetView()
}

/** 开发阶段辅助：一键把所有管段几何/管段清单还原到初始基线，并重载地图 */
const resettingMap = ref(false)
async function resetMapGeometry() {
  try {
    await ElMessageBox.confirm(
      '将把数据库中的全部管段几何与管段清单还原到初始基线，并清空几何修订历史。该操作不可撤销，确定继续？',
      '一键还原地图',
      { type: 'warning', confirmButtonText: '确定还原', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  resettingMap.value = true
  try {
    const res = await resetPipes(
      `前端一键还原 ${new Date().toLocaleString('zh-CN', { hour12: false })}`,
    )
    const loaded = await mapRef.value?.reloadPipes()
    await loadPriority(true)
    ElMessage.success(res.message)
    if (loaded != null && loaded !== res.totalPipes) {
      ElMessage.warning(
        `库内 ${res.totalPipes} 段，但地图文件读到 ${loaded} 段；请执行 python db/export_pipe_geojson.py 重新烘焙后刷新页面`,
      )
    }
  } catch {
    // 请求层已统一提示错误
  } finally {
    resettingMap.value = false
  }
}

// ============== 总览 ==============
const summary = ref<RiskSummary | null>(null)
const summaryLoading = ref(true)
const summaryError = ref('')
const calcDialogVisible = ref(false)
const catboostVisible = ref(false)

const LEVEL_COLOR: Record<string, string> = {
  '高风险': '#d43d35',
  '较高风险': '#e18c29',
  '中风险': '#e5bd5b',
  '低风险': '#79bba8',
}
const LEVEL_ORDER = ['高风险', '较高风险', '中风险', '低风险']
const fmt = (n: number | undefined | null) => n == null ? '—' : n.toLocaleString('zh-CN')

// ============== 排查优先级（服务端分页） ==============
const years = computed(() => {
  const list = [2024, 2025, CURRENT_YEAR]
  return Array.from(new Set(list))
})
const BASE_DATA_YEAR = 2024
const yearTab = ref<number>(BASE_DATA_YEAR)
/** 可手动指定评估基准年：比赛用 2025 年数据检测时选 2025，管龄/改造折算同步按该年 */
const MIN_YEAR = 2024
const pickedYear = ref<number>(BASE_DATA_YEAR)

function onPickYear(v: number | null | undefined) {
  if (typeof v !== 'number' || !Number.isFinite(v) || v === yearTab.value) return
  yearTab.value = v
  loadPriority(true)
}
const priorityLoading = ref(false)
const priorityError = ref('')
const priorityItems = ref<PriorityItem[]>([])
const priorityTotal = ref(0)
const priorityPage = ref(1)
const priorityPageSize = ref(20)
const prioritySort = ref<'prob' | 'score'>('prob')
const priorityLevel = ref('')
const priorityKeyword = ref('')
const sortSource = ref<'model' | 'rule_fallback'>('rule_fallback')

const levelCountMap = computed(() => {
  const m: Record<string, number> = {}
  for (const it of summary.value?.levels ?? []) m[it.level] = it.count
  return m
})
const levelsSorted = computed<RiskLevelCount[]>(() =>
  LEVEL_ORDER.map((lv) => ({ level: lv, count: levelCountMap.value[lv] ?? 0 })),
)

function yearLabel(y: number): string {
  return y === BASE_DATA_YEAR ? `${y} 参考评估` : `${y} 情景试算`
}

const rowReasons=ref<Record<string,RankReason>>({})
const reasonsLoading=ref(false), reasonsError=ref('')
async function loadPageReasons(id:number,year:number,data:Workspace) {
  rowReasons.value={};reasonsError.value=''
  if(data.metadata.stale || !priorityItems.value.length) {reasonsLoading.value=false;return}
  reasonsLoading.value=true
  const nos=priorityItems.value.map(p=>p.BH)
  try {
    for(let start=0;start<nos.length;start+=50) {
      const response=await fetchRankReasons(year,data.metadata.batch_id,nos.slice(start,start+50))
      if(id!==priorityRequest || workspace.value?.metadata.batch_id!==response.batchId) return
      for(const item of response.items) rowReasons.value[item.pipeNo]=item
    }
  } catch {if(id===priorityRequest) reasonsError.value='部分模型依据暂不可用，请刷新重试；仍可查看各管段属性及风险分析。'}
  finally {if(id===priorityRequest) reasonsLoading.value=false}
}
let priorityRequest = 0
const recalculating = ref(false)
const canRecalculate = computed(() => auth.hasPerm('api:risk:rules'))
const actualSortLabel = computed(() => prioritySort.value === 'score' || sortSource.value !== 'model' ? '规则分 ↓' : '模型排序分 ↓ → 规则分 ↓')
async function loadPriority(resetPage=false){
 const id=++priorityRequest;rowReasons.value={};reasonsError.value='';reasonsLoading.value=false;if(resetPage)priorityPage.value=1;priorityLoading.value=true;summaryLoading.value=true;priorityError.value='';summaryError.value='';workspace.value=null;allPriorityItems.value=[]
 try{const data=await fetchWorkspace(currentScope());if(id!==priorityRequest)return;workspace.value=data;materialOptions.value=data.materials;summary.value=data.summary;allPriorityItems.value=data.items;priorityTotal.value=data.items.length;priorityItems.value=data.items.slice((priorityPage.value-1)*priorityPageSize.value,priorityPage.value*priorityPageSize.value);sortSource.value=data.summary.sort_source;saveScope();void loadPageReasons(id,yearTab.value,data)}
 catch(e){if(id===priorityRequest){priorityItems.value=[];allPriorityItems.value=[];summary.value=null;workspace.value=null;priorityError.value=(e as Error).message;summaryError.value=(e as Error).message}}
 finally{if(id===priorityRequest){priorityLoading.value=false;summaryLoading.value=false}}
}

function switchYear(y: number) {
  if (yearTab.value === y) return
  yearTab.value = y
  pickedYear.value = y
  loadPriority(true)
}

function clearScopeFilters(){Object.assign(scopeFilters,{minDiameter:300,material:'',road:'',minAge:undefined,maxAge:undefined});diameterChoice.value=300;customDiameter.value=300;priorityKeyword.value='';priorityLevel.value='';prioritySort.value='prob';loadPriority(true)}
function onSearch() {
  loadPriority(true)
}

function onPageChange(p: number) {
  priorityPage.value = p
  loadPriority(false)
}

function onSizeChange(s: number) {
  priorityPageSize.value = s
  priorityPage.value = 1
  loadPriority(false)
}

async function recalc() {
  if (!canRecalculate.value || recalculating.value) return
  const year = yearTab.value
  try {
    await ElMessageBox.confirm(`按 ${year} 年基准运行冻结 CatBoost、规则评分并发布同一评估批次。其他年度仍是2024属性延续情景，不会生成实测标签。`, '全量重算', { confirmButtonText: '开始重算', cancelButtonText: '取消', type: 'warning' })
  } catch { return }
  recalculating.value = true
  try {
    const result = await publishAssessment(year)
    ElMessage.success(`已完成 ${result.scored ?? 0} 条，失败 ${result.failed ?? 0} 条`)
    await loadPriority(true)
  } catch (e) {
    priorityError.value = (e as Error).message
  } finally { recalculating.value = false }
}

async function exportCsv() {
  try {
    if (!workspace.value) return
    const safe=(v:unknown)=>'"'+String(v??'').replace(/^[=+@\-]/,"'").replace(/"/g,'""')+'"'
    const headers=['年度','批次','属性版本','范围内排名','管号','道路','材质','管径mm','规则分','等级','模型排序分（非概率）']
    const lines=allPriorityItems.value.map((p:any)=>[yearTab.value,workspace.value!.metadata.batch_id,workspace.value!.metadata.source_revision,p.rank_no,p.BH,p.road,p.material,p.diameter_mm,p.total,p.level,p.prob].map(safe).join(','))
    const blob=new Blob(['\uFEFF'+headers.join(',')+'\n'+lines.join('\n')],{type:'text/csv;charset=utf-8'})
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = `risk-overview-${yearTab.value}.csv`
    document.body.appendChild(a)
    a.click()
    document.body.removeChild(a)
    URL.revokeObjectURL(url)
  } catch (e) {
    priorityError.value = (e as Error).message
  }
}

// ============== 选中管段 / 属性弹窗 ==============
const selectedPipeId = ref<number | null>(null)
const selectedPipeBh = ref<string | null>(null)
const detailDialogVisible = ref(false)

function onMapPipeSelected(payload: { id?: number; bh?: string } | null) {
  selectedPipeId.value = payload?.id ?? null
  selectedPipeBh.value = payload?.bh ?? null
}

function onMapShowDetail(payload: { id?: number; bh?: string }) {
  selectedPipeId.value = payload.id ?? null
  selectedPipeBh.value = payload.bh ?? null
  detailDialogVisible.value = true
}

function pickFromPriority(p: PriorityItem) {
  selectedPipeId.value = p.ID ?? null
  selectedPipeBh.value = p.BH || null
  detailDialogVisible.value = true
}

// ============== 风险分析抽屉（P0-5） ==============
const analysisVisible = ref(false)
const analysisLoading = ref(false)
const analysisError = ref('')
const analysisData = ref<RiskAnalysis | null>(null)

async function openAnalysis(p: PriorityItem) {
  if (!p.ID) return
  analysisVisible.value = true
  analysisLoading.value = true
  analysisError.value = ''
  analysisData.value = null
  attrData.value = null
  planData.value = null
  eventItems.value = []
  impactResult.value = null
  try {
    const [analysis] = await Promise.all([
      fetchRiskAnalysis(p.ID, yearTab.value),
      loadPipeAttributes(p.ID),
      loadPipePlans(p.BH, yearTab.value),
      loadPipeEvents(p.BH),
    ])
    analysisData.value = analysis
  } catch (e) {
    analysisError.value = (e as Error).message
  } finally {
    analysisLoading.value = false
  }
}

// ============== P2-1 风险事件与影响分析 ==============
const canEditEvent = computed(() => auth.hasPerm('api:risk:event'))
const eventItems = ref<PipeEvent[]>([])
const eventsLoading = ref(false)
const eventScanning = ref(false)
const eventDialogVisible = ref(false)
const eventSaving = ref(false)
const eventForm = reactive({
  eventType: 'manual',
  severity: 2,
  title: '',
  description: '',
})
const EVENT_TYPE_OPTIONS = [
  { value: 'manual', label: '人工标注' },
  { value: 'burst', label: '爆管' },
  { value: 'leak', label: '漏水' },
  { value: 'pressure', label: '压力异常' },
  { value: 'degradation', label: '结构性劣化' },
]
const SEVERITY_OPTIONS = [
  { value: 1, label: '提示' },
  { value: 2, label: '关注' },
  { value: 3, label: '严重' },
]
const impactResult = ref<PipeImpact | null>(null)
const impactLoading = ref(false)

async function loadPipeEvents(pipeNo: string) {
  if (!pipeNo) {
    eventItems.value = []
    return
  }
  eventsLoading.value = true
  try {
    const res = await fetchPipeEvents({ pipeNo, size: 50 })
    eventItems.value = res.items
  } catch {
    eventItems.value = []
  } finally {
    eventsLoading.value = false
  }
}

function openEventDialog() {
  eventForm.eventType = 'manual'
  eventForm.severity = 2
  eventForm.title = ''
  eventForm.description = ''
  eventDialogVisible.value = true
}

async function submitEvent() {
  const pipeNo = analysisData.value?.pipeNo
  if (!pipeNo) return
  eventSaving.value = true
  try {
    await createPipeEvent({
      pipeNo,
      eventType: eventForm.eventType,
      severity: eventForm.severity,
      title: eventForm.title.trim() || undefined,
      description: eventForm.description.trim() || undefined,
    })
    ElMessage.success('已标注风险事件')
    eventDialogVisible.value = false
    await loadPipeEvents(pipeNo)
  } catch {
    // 错误提示已由请求拦截器统一处理
  } finally {
    eventSaving.value = false
  }
}

async function scanEvents() {
  eventScanning.value = true
  try {
    const res = await scanPipeEvents(yearTab.value)
    ElMessage.success(
      `规则扫描 ${res.scanned} 条，新建 ${res.created} 条，去重跳过 ${res.skipped} 条`,
    )
    if (currentPipeNo.value) await loadPipeEvents(currentPipeNo.value)
  } catch {
    // 错误提示已由请求拦截器统一处理
  } finally {
    eventScanning.value = false
  }
}

async function runImpact(pipeNo?: string) {
  const target = pipeNo || currentPipeNo.value
  if (!target) return
  impactLoading.value = true
  impactResult.value = null
  try {
    impactResult.value = await fetchPipeImpact(target)
  } catch {
    // 错误提示已由请求拦截器统一处理
  } finally {
    impactLoading.value = false
  }
}

async function saveEventImpact(eventId: string) {
  try {
    const res = await persistPipeEventImpact(eventId)
    impactResult.value = res.impact_summary
    ElMessage.success('影响分析已写回事件')
    if (currentPipeNo.value) await loadPipeEvents(currentPipeNo.value)
  } catch {
    // 错误提示已由请求拦截器统一处理
  }
}

const currentPipeNo = computed(() => analysisData.value?.pipeNo ?? '')

// ============== P2-3 处置方案比选 ==============
const planData = ref<PipePlanCompare | null>(null)
const planLoading = ref(false)

async function loadPipePlans(pipeNo: string, year = yearTab.value) {
  if (!pipeNo) {
    planData.value = null
    return
  }
  planLoading.value = true
  try {
    planData.value = await fetchPipePlans(pipeNo, year)
  } catch {
    planData.value = null
  } finally {
    planLoading.value = false
  }
}

function planLabel(code: string | null) {
  if (!code) return '待现场复核'
  return planData.value?.options.find((o) => o.code === code)?.label || code
}

// ============== L1 管段属性修订（D6 / P1-5） ==============
const canEditAttr = computed(() => auth.hasPerm('api:risk:edit'))
const attrData = ref<PipeAttributesResp | null>(null)
const attrLoading = ref(false)
const attrError = ref('')
const attrVisible = ref(false)
const attrSaving = ref(false)
const attrReason = ref('')
const attrNumberForm = reactive<Record<string, number | undefined>>({})
const attrTextForm = reactive<Record<string, string>>({})

const attrGroups = computed(() => {
  const groups: { name: string; fields: PipeAttributeField[] }[] = []
  for (const f of attrData.value?.fields ?? []) {
    const hit = groups.find((g) => g.name === f.group)
    if (hit) hit.fields.push(f)
    else groups.push({ name: f.group, fields: [f] })
  }
  return groups
})

async function loadPipeAttributes(pipeId: number) {
  attrLoading.value = true
  attrError.value = ''
  try {
    attrData.value = await fetchPipeAttributes(pipeId, yearTab.value)
  } catch (e) {
    attrData.value = null
    attrError.value = (e as Error).message
  } finally {
    attrLoading.value = false
  }
}

function openAttrDialog() {
  if (!attrData.value) return
  for (const key of Object.keys(attrNumberForm)) delete attrNumberForm[key]
  for (const key of Object.keys(attrTextForm)) delete attrTextForm[key]
  for (const f of attrData.value.fields) {
    if (f.type === 'text') {
      attrTextForm[f.field] = f.value == null ? '' : String(f.value)
    } else {
      attrNumberForm[f.field] = f.value == null ? undefined : Number(f.value)
    }
  }
  attrReason.value = ''
  attrVisible.value = true
}

function buildAttrChanges(): Record<string, string | number | null> {
  const changes: Record<string, string | number | null> = {}
  for (const f of attrData.value?.fields ?? []) {
    if (f.type === 'text') changes[f.field] = attrTextForm[f.field] ?? ''
    else changes[f.field] = attrNumberForm[f.field] ?? null
  }
  return changes
}

async function submitAttrRevision() {
  if (!attrData.value) return
  const reason = attrReason.value.trim()
  if (!reason) {
    ElMessage.warning('请填写修订原因')
    return
  }
  attrSaving.value = true
  try {
    const res = await revisePipeAttributes(attrData.value.pipeId, {
      reason,
      year: yearTab.value,
      changes: buildAttrChanges(),
    })
    const before = res.scoreBefore == null ? '—' : res.scoreBefore.toFixed(2)
    const after = res.scoreAfter == null ? '—' : res.scoreAfter.toFixed(2)
    ElMessage.success(
      `已修订 ${res.changed} 项，规则分 ${before} → ${after}${res.levelAfter ? `（${res.levelAfter}）` : ''}`,
    )
    attrVisible.value = false
    attrData.value = { ...attrData.value, revisions: res.revisions }
    try {
      analysisData.value = await fetchRiskAnalysis(res.pipeId, yearTab.value)
    } catch {
      // 分析刷新失败不阻断修订结果展示
    }
    await loadPriority(false)
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    attrSaving.value = false
  }
}

// ============== 风险处置台账（D4 / P1-3） ==============
const DISP_STYLE: Record<string, { bg: string; fg: string }> = {
  pending: { bg: '#f3f4f6', fg: '#4b5563' },
  dispatched: { bg: '#dbeafe', fg: '#1d4ed8' },
  handling: { bg: '#e0e7ff', fg: '#4338ca' },
  observing: { bg: '#fef3c7', fg: '#b45309' },
  resolved: { bg: '#dcfce7', fg: '#15803d' },
  verified: { bg: '#d1fae5', fg: '#047857' },
  closed: { bg: '#e5e7eb', fg: '#6b7280' },
}

function dispStyle(status: string) {
  return DISP_STYLE[status] ?? { bg: '#f3f4f6', fg: '#4b5563' }
}

function fmtTime(v: string | null | undefined): string {
  if (!v) return '—'
  return v.replace('T', ' ').slice(0, 16)
}

function openOrder(orderId: string) {
  router.push({ path: '/order/list', query: { orderId } })
}

const assignUsers = ref<UserInfoResponse[]>([])
const dispatchVisible = ref(false)
const dispatchSubmitting = ref(false)
const dispatchTarget = ref<PriorityItem | null>(null)
const dispatchForm = reactive<{ assignUserId: number | null; dueAt: string; remark: string }>({
  assignUserId: null,
  dueAt: '',
  remark: '',
})

function toLocalInput(d: Date): string {
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:00`
}

async function openDispatch(p: PriorityItem) {
  batchMode.value = false
  draftBatchId.value=workspace.value?.metadata.batch_id || ''
  dispatchTarget.value = p
  dispatchForm.assignUserId = null
  dispatchForm.dueAt = toLocalInput(new Date(Date.now() + (p.priority==='P0'?48:p.priority==='P1'?168:720) * 3600000))
  dispatchForm.remark = ''
  dispatchVisible.value = true
  try {
    const users = await request<UserInfoResponse[]>(http.get('/api/risk/product/assignees'))
    assignUsers.value = users.filter((u) => u.userStatus)
  } catch {
    // 错误提示已由请求拦截器统一处理
  }
}

async function submitDispatch() {
  const target = dispatchTarget.value
  if (!target) return
  if (!dispatchForm.assignUserId) {
    ElMessage.warning('请选择处理人')
    return
  }
  dispatchSubmitting.value = true
  try {
    const current=batchMode.value ? inspectionPlan.value : null
    const res = await dispatchDecisionBatch(yearTab.value,current?.batchId || draftBatchId.value,current?current.items.map(i=>i.pipeNo):[target.BH],{assignUserId:dispatchForm.assignUserId,dueAt:dispatchForm.dueAt||undefined,remark:dispatchForm.remark.trim()||undefined})
    batchResults.value=res.items
    if(res.failed){ElMessage.warning(`成功 ${res.success} 条，失败 ${res.failed} 条；请查看逐项结果`)}else{ElMessage.success(`处理完成 ${res.success} 条；已有在办工单将复用`)}
    dispatchVisible.value = false
    await loadPriority(false)
  } catch {
    // 错误提示已由请求拦截器统一处理
  } finally {
    dispatchSubmitting.value = false
  }
}

async function promptReason(title: string, label: string, placeholder: string): Promise<string | null> {
  try {
    const { value } = await ElMessageBox.prompt(label, title, {
      inputType: 'textarea',
      inputPlaceholder: placeholder,
      inputValidator: (v: string) => (v && v.trim() ? true : '此项为必填'),
      confirmButtonText: '确定',
      cancelButtonText: '取消',
    })
    return String(value ?? '').trim() || null
  } catch {
    return null
  }
}

async function doVerify(p: PriorityItem) {
  const conclusion = await promptReason('核实无风险', '核实结论', '如：现场复核无渗漏，压力正常')
  if (!conclusion) return
  try {
    await verifyRiskPipe(p.BH, { conclusion })
    ElMessage.success('已记录：核实无风险')
    await loadPriority(false)
  } catch {
    // 错误提示已由请求拦截器统一处理
  }
}

async function doPlan(p: PriorityItem) {
  const remark = await promptReason('纳入改造计划', '改造计划说明', '如：纳入 2027 年老旧管网改造第二批')
  if (!remark) return
  try {
    await planRiskPipe(p.BH, { remark })
    ElMessage.success('已纳入改造计划')
    await loadPriority(false)
  } catch {
    // 错误提示已由请求拦截器统一处理
  }
}

async function doIgnore(p: PriorityItem) {
  const remark = await promptReason('忽略风险', '忽略原因', '忽略原因必填，将记入台账留痕')
  if (!remark) return
  try {
    await ignoreRiskPipe(p.BH, { remark })
    ElMessage.success('已忽略并留痕')
    await loadPriority(false)
  } catch {
    // 错误提示已由请求拦截器统一处理
  }
}

function currentDisp(p: PriorityItem): DispositionState | null {
  return p.disposition ?? null
}

// 台账抽屉：按状态筛选、查看超期件
const DISP_OPTIONS = [
  { value: '', label: '全部状态' },
  { value: 'pending', label: '待处置' },
  { value: 'dispatched', label: '已派单' },
  { value: 'handling', label: '处置中' },
  { value: 'observing', label: '观察中' },
  { value: 'resolved', label: '已处置' },
  { value: 'verified', label: '已核实无风险' },
  { value: 'closed', label: '已关闭' },
]

const ledgerVisible = ref(false)
const ledgerLoading = ref(false)
const ledgerStatus = ref('')
const ledgerOverdue = ref(false)
const ledgerItems = ref<DispositionState[]>([])
const ledgerCount = ref(0)

async function loadLedger() {
  ledgerLoading.value = true
  try {
    const res = await fetchDispositionLedger({
      status: ledgerStatus.value || undefined,
      overdue: ledgerOverdue.value,
      page: 1,
      size: 100,
    })
    ledgerItems.value = res.items
    ledgerCount.value = res.count
  } catch {
    // 错误提示已由请求拦截器统一处理
  } finally {
    ledgerLoading.value = false
  }
}

function openLedger() {
  ledgerVisible.value = true
  loadLedger()
}

const PRIORITY_BADGE: Record<string, { bg: string; fg: string }> = {
  P0: { bg: '#fee2e2', fg: '#b91c1c' },
  P1: { bg: '#fef3c7', fg: '#b45309' },
  P2: { bg: '#dbeafe', fg: '#1d4ed8' },
}

onMounted(() => {
  try {const saved=JSON.parse(localStorage.getItem('huzhou-risk-scope-v2')||'null');if(saved){priorityKeyword.value=typeof saved.q==='string'?saved.q:'';priorityLevel.value=typeof saved.level==='string'?saved.level:'';prioritySort.value=saved.sort==='score'?'score':'prob';for(const k of ['minDiameter','material','minAge','maxAge'] as const){if(saved[k]!=null)(scopeFilters as any)[k]=saved[k]}if(Number.isInteger(saved.year)&&saved.year>=2024&&saved.year<=2100){yearTab.value=saved.year;pickedYear.value=saved.year}}}catch{/* reset invalid saved filters */}
  if(DIAMETER_OPTIONS.some(o=>o.value===scopeFilters.minDiameter))diameterChoice.value=scopeFilters.minDiameter
  else{diameterChoice.value='custom';customDiameter.value=scopeFilters.minDiameter}
  void loadSuggestions('')
  const linkedYear=Number(route.query.year);if(Number.isInteger(linkedYear)&&linkedYear>=2024&&linkedYear<=2100){yearTab.value=linkedYear;pickedYear.value=linkedYear}
  if(typeof route.query.decision==='string')void openDecision(route.query.decision)

  loadPriority()
})
</script>

<template>
  <div class="risk-page">
    <header class="risk-header">
      <div>
        <div class="eyebrow">管网风险评估 · 总览</div>
        <h1>管网风险分布与排查优先级</h1>
        <p>排序以年度模型排序分为主、规则分兜底；四档阈值一致，数据来源与批次分别标示。</p>
      </div>
      <div class="header-actions">
        <button class="btn-catboost" @click="catboostVisible = true">CatBoost 实验台</button>
        <button class="btn-calc" @click="calcDialogVisible = true">单条计算</button>
        <button v-if="canRecalculate" class="btn-calc" :disabled="recalculating" @click="recalc">{{ recalculating ? '重算中…' : '发布评估（模型＋规则）' }}</button>
        <button class="btn-refresh" @click="loadPriority()">刷新</button>
      </div>
    </header>

    <!-- ============== 顶部 stats ============== -->
    <p class="fallback-banner" role="note">基础数据：2024 年样例台账。其他年份为情景试算，仅按基准年折算管龄等字段；模型排序分与内部校准概率分别展示。地图读取当前数据库几何，风险颜色与本批列表同步。</p>
    <section class="stats" v-loading="summaryLoading">
      <div class="stat">
        <span>管段总数</span>
        <strong>{{ fmt(summary?.pipes_count) }}</strong>
        <small>批次 {{ summary?.batch_id || '—' }}</small>
      </div>
      <div class="stat" v-for="lv in levelsSorted" :key="lv.level">
        <span :style="{ color: LEVEL_COLOR[lv.level] }">{{ lv.level }}</span>
        <strong :style="{ color: LEVEL_COLOR[lv.level] }">{{ fmt(lv.count) }}</strong>
        <small>当前年度规则分级</small>
      </div>
      <div class="stat stat--wide">
        <span>建议动作</span>
        <strong class="urgent">{{ summary?.urgent_action || '—' }}</strong>
        <small>{{ summary?.strategy || '—' }}</small>
      </div>
    </section>

    <p v-if="summaryError" class="error">⚠ {{ summaryError }}</p>

    <!-- ============== 地图 + 详情 ============== -->
    <section class="main-grid">
      <div class="panel map-panel">
        <div class="panel-head">
          <div>
            <h2>管网风险分布</h2>
            <p>点击管段查看属性 · 四档着色（≥75 / ≥60 / ≥45 / &lt;45）</p>
          </div>
          <div class="map-head-actions">
            <div class="legend">
              <span v-for="lv in levelsSorted" :key="lv.level">
                <i :style="{ background: LEVEL_COLOR[lv.level] }" />{{ lv.level }} {{ fmt(lv.count) }}
              </span>
            </div>
            <button class="btn-reset-view" @click="resetMapView">⛶ 恢复全局视角</button>
            <button class="btn-reset-map" :disabled="resettingMap" @click="resetMapGeometry">
              {{ resettingMap ? '还原中…' : '↺ 一键还原地图' }}
            </button>
          </div>
        </div>
        <div class="map-wrap">
          <MapView :assessment-rows="allPriorityItems" :assessment-year="yearTab" ref="mapRef" @pipe-selected="onMapPipeSelected" @show-detail="onMapShowDetail" />
        </div>
      </div>
    </section>

    <!-- 属性弹窗 -->
    <el-dialog class="risk-product-dialog"
      v-model="detailDialogVisible"
      :title="selectedPipeBh ? `管段详情 · ${selectedPipeBh}` : '管段详情'"
      width="min(1100px, 96vw)"
      top="6vh"
      destroy-on-close
      :close-on-click-modal="false"
    >
      <PipePropertiesEmbed v-if="detailDialogVisible" :pipe-id="selectedPipeId" :pipe-bh="selectedPipeBh" />
    </el-dialog>

    <!-- 单条计算弹窗 -->
    <el-dialog
      v-model="calcDialogVisible"
      title="单条计算 · 手动输入评分"
      width="min(1280px, 96vw)"
      top="5vh"
      destroy-on-close
      :close-on-click-modal="false"
      class="risk-product-dialog calc-dialog"
    >
      <RiskScoreCalculator :pipe-id="null" :pipe-detail="null" />
    </el-dialog>

    <!-- CatBoost 弹窗 -->
    <el-dialog
      v-model="catboostVisible"
      title="CatBoost 年度预测"
      width="min(1280px, 96vw)"
      top="4vh"
      destroy-on-close
      :close-on-click-modal="false"
      class="risk-product-dialog catboost-dialog"
    >
      <CatBoostLab v-if="catboostVisible" />
    </el-dialog>

    <!-- ============== 排查优先级 ============== -->
    <section class="panel priority-panel">
      <div class="panel-head priority-head">
        <div>
          <h2>排查优先级</h2>
          <p>模型排序分降序优先；未加载预测批次时按规则分兜底并显式标注。</p>
        </div>
        <div class="year-tabs">
          <button
            v-for="y in years"
            :key="y"
            class="year-tab"
            :class="{ active: yearTab === y }"
            @click="switchYear(y)"
          >
            {{ yearLabel(y) }}
          </button>
          <span class="year-picker">
            指定年份
            <el-input-number
              v-model="pickedYear"
              :min="MIN_YEAR"
              :max="CURRENT_YEAR + 1"
              :step="1"
              size="small"
              controls-position="right"
              @change="onPickYear"
            />
          </span>
        </div>
      </div>

      <div class="toolbar">
        <el-select v-model="priorityLevel" placeholder="全部等级" clearable style="width: 140px" @change="onSearch">
          <el-option v-for="lv in LEVEL_ORDER" :key="lv" :label="lv" :value="lv" />
        </el-select>
        <el-select
          v-model="priorityKeyword"
          filterable
          remote
          allow-create
          clearable
          :remote-method="loadSuggestions"
          :loading="suggestLoading"
          placeholder="管段编号 / 道路"
          style="width: 240px"
          @change="onSearch"
        >
          <el-option-group v-if="suggestPipes.length" label="管段编号">
            <el-option v-for="p in suggestPipes" :key="`bh-${p.bh}`" :label="p.bh" :value="p.bh">
              <span>{{ p.bh }}</span>
              <span class="suggest-hint">{{ p.road || '—' }}</span>
            </el-option>
          </el-option-group>
          <el-option-group v-if="suggestRoads.length" label="道路">
            <el-option v-for="r in suggestRoads" :key="`road-${r}`" :label="r" :value="r" />
          </el-option-group>
        </el-select>
        <el-radio-group v-model="prioritySort" size="small" @change="onSearch">
          <el-radio-button value="prob">按模型排序分</el-radio-button>
          <el-radio-button value="score">按规则分</el-radio-button>
        </el-radio-group>
        <button class="toolbar-btn" :disabled="priorityLoading || !workspace" @click="exportCsv">导出 CSV</button>
        <button class="toolbar-btn" @click="openLedger">处置台账</button>
        <button v-if="canEditEvent" class="toolbar-btn" :disabled="eventScanning" @click="scanEvents">
          {{ eventScanning ? '扫描中…' : '规则扫描建事件' }}
        </button>
      </div>

      <div v-if="sortSource === 'rule_fallback'" class="fallback-banner">
        {{ prioritySort === 'score' ? '当前由你选择按规则分排序。' : `该年度暂无可用模型结果，当前按规则分排序；可查看 CatBoost 实验回放了解历史验证。` }}
      </div>
      <p v-if="priorityError" class="error">⚠ {{ priorityError }}</p>

      <div class="product-filters">
        <label>管径范围 <span class="filter-inline"><el-select v-model="diameterChoice" style="width:170px" @change="onDiameterChange"><el-option v-for="d in DIAMETER_OPTIONS" :key="d.value" :label="d.label" :value="d.value"/><el-option label="自定义…" value="custom"/></el-select><el-input-number v-if="diameterChoice === 'custom'" v-model="customDiameter" :min="0" :max="5000" :step="50" :controls="false" placeholder="最小管径" style="width:110px" @change="onDiameterChange"/></span></label>
        <label>材质 <el-select v-model="scopeFilters.material" clearable filterable placeholder="选择材质" style="width:170px"><el-option v-for="m in materialOptions" :key="m" :label="m" :value="m"/></el-select></label>
        <label>管龄下限 <el-input-number v-model="scopeFilters.minAge" :min="0" :max="150" :controls="false" style="width:95px"/></label>
        <label>管龄上限 <el-input-number v-model="scopeFilters.maxAge" :min="0" :max="150" :controls="false" style="width:95px"/></label>
        <el-button type="primary" :loading="priorityLoading" @click="onSearch">查询</el-button><el-button @click="clearScopeFilters">清空筛选</el-button>
      </div>
      <p v-if="workspace" class="muted">{{ workspace.metadata.data_scope }} · 批次 {{ workspace.metadata.batch_id }} · 统计、列表、地图和 CSV 使用同一筛选。</p>
      <el-alert v-if="workspace?.metadata.stale" title="属性或规则已变更，快照已过期。请重新发布评估后生成决策与派单。" type="warning" :closable="false"/>
      <div class="product-filters"><label>可用巡检名额 <el-input-number v-model="planQuota" :min="1" :max="50"/></label><el-button type="primary" :loading="inspectionPlanLoading" :disabled="!workspace || workspace.metadata.stale || priorityLoading" @click="generatePlan">AI 生成优先巡检计划</el-button><span class="muted">按当前筛选取前 K 条，跳过在办派单；审阅后确认。</span></div>
      <div class="priority-summary">
        <span>
          <b>{{ yearTab }}</b> 视图 · 共 <b>{{ priorityTotal }}</b> 条
        </span>
        <span class="muted">排序：{{ actualSortLabel }}</span>
        <span v-if="summary?.rank_change && summary.rank_change.compared" class="muted">
          较上期名次：↑{{ summary.rank_change.moved_up }} / ↓{{ summary.rank_change.moved_down }}
          （可比 {{ summary.rank_change.compared }} 条）
        </span>
      </div>

      <p class="muted reason-note">上榜理由按“结论 / 模型 / 规则”三行展示，悬停看全文，点击打开完整依据抽屉。↑ 推高、↓ 压低各子模型输出，数值为对数几率贡献，不是概率或因果结论。</p>
      <p v-if="reasonsError" class="muted" role="status">{{ reasonsError }}</p>
      <div v-if="priorityLoading" class="loading">加载中…</div>
      <div v-else-if="priorityItems.length === 0" class="empty-mini">暂无符合条件的管段</div>
      <div v-else class="priority-table-scroll"><table class="priority-table priority-compact">
        <thead>
          <tr>
            <th class="col-rank">排名</th>
            <th class="col-pipe">管段 / 道路</th>
            <th class="num col-score">模型排序分</th>
            <th class="num col-score">规则分</th>
            <th class="col-risk">风险</th>
            <th class="col-reason">上榜理由</th>
            <th class="col-disp">处置状态</th>
            <th class="col-actions">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="p in priorityItems" :key="p.BH" @click="pickFromPriority(p)">
            <td class="rank-delta">
              <b class="rank-no">{{ p.rank_no }}</b>
              <span v-if="p.rank_delta == null" class="muted">—</span>
              <span v-else-if="p.rank_delta > 0" class="up">↑{{ p.rank_delta }}</span>
              <span v-else-if="p.rank_delta < 0" class="down">↓{{ -p.rank_delta }}</span>
              <span v-else class="muted">持平</span>
            </td>
            <td class="pipe-cell">
              <code>{{ p.BH || `管段-${p.ID}` }}</code>
              <div class="pipe-road" :title="p.road">{{ p.road || '—' }}</div>
            </td>
            <td class="num">{{ p.prob == null ? '—' : p.prob.toFixed(4) }}</td>
            <td class="num"><b>{{ p.total.toFixed(1) }}</b></td>
            <td>
              <span class="risk-chip" :style="{ background: PRIORITY_BADGE[p.priority]?.bg, color: PRIORITY_BADGE[p.priority]?.fg }">
                {{ p.priority }}
                <i class="risk-dot" :style="{ background: p.levelColor || LEVEL_COLOR[p.level] }" />
                {{ p.level }}
              </span>
            </td>
            <td class="reason-cell">
              <div class="reason-line" @click.stop="openReason(p)">
                <div class="rl" :title="`一句话结论：${p.rank_reason || '—'}`">
                  <span class="rl-k">结论</span>
                  <span class="rl-v">{{ p.rank_reason || '—' }}</span>
                </div>
                <div class="rl rl-model" :title="`模型依据：${rowReasons[p.BH]?.modelReason || '暂不可用'}`">
                  <span class="rl-k">模型</span>
                  <span class="rl-v">{{ rowReasons[p.BH]?.modelReason || (reasonsLoading ? '计算中…' : '—') }}</span>
                </div>
                <div class="rl rl-rule" :title="`规则重点：${rowReasons[p.BH]?.ruleReason || '暂不可用'}`">
                  <span class="rl-k">规则</span>
                  <span class="rl-v">{{ rowReasons[p.BH]?.ruleReason || (reasonsLoading ? '计算中…' : '—') }}</span>
                </div>
              </div>
            </td>
            <td class="disp-cell">
              <template v-if="currentDisp(p)">
                <span
                  v-if="currentDisp(p)!.order_id"
                  class="disp-tag disp-link"
                  :style="{ background: dispStyle(currentDisp(p)!.status).bg, color: dispStyle(currentDisp(p)!.status).fg }"
                  title="点击查看对应工单"
                  @click.stop="openOrder(currentDisp(p)!.order_id!)"
                >{{ currentDisp(p)!.status_label }}</span>
                <span v-else class="disp-tag" :style="{ background: dispStyle(currentDisp(p)!.status).bg, color: dispStyle(currentDisp(p)!.status).fg }">
                  {{ currentDisp(p)!.status_label }}
                </span>
                <span v-if="currentDisp(p)!.overdue" class="overdue-tag">超期</span>
              </template>
              <span v-else class="disp-none">未处置</span>
            </td>
            <td class="row-actions">
              <button class="link-btn" v-if="canDisposition" @click.stop="openDispatch(p)">派单</button>
              <button class="link-btn" @click.stop="openReason(p)">详情</button>
              <el-dropdown trigger="click" @command="onRowCommand($event, p)">
                <button class="link-btn more-btn" @click.stop>更多</button>
                <template #dropdown>
                  <el-dropdown-menu>
                    <el-dropdown-item command="decision" :disabled="workspace?.metadata.stale">AI 决策建议</el-dropdown-item>
                    <el-dropdown-item command="verify" :disabled="!canDisposition">核实无风险</el-dropdown-item>
                    <el-dropdown-item command="plan" :disabled="!canDisposition">纳入改造</el-dropdown-item>
                    <el-dropdown-item command="ignore" :disabled="!canDisposition">忽略</el-dropdown-item>
                    <el-dropdown-item command="analysis" divided>风险分析</el-dropdown-item>
                  </el-dropdown-menu>
                </template>
              </el-dropdown>
            </td>
          </tr>
        </tbody>
      </table>
      </div>
      <el-pagination
        v-if="priorityTotal > 0"
        class="priority-pager"
        layout="total, sizes, prev, pager, next, jumper"
        :current-page="priorityPage"
        :page-size="priorityPageSize"
        :page-sizes="[10, 20, 50, 100]"
        :total="priorityTotal"
        background
        @current-change="onPageChange"
        @size-change="onSizeChange"
      />
    </section>

    <!-- ============== 派单（计划性工单） ============== -->
    <el-dialog class="risk-product-dialog" v-model="dispatchVisible" :title="batchMode ? `确认批量派单 · ${inspectionPlan?.items.length || 0} 条` : '派单 · 生成计划性维修工单'" width="520px">
      <div class="dispatch-tip">
        <b v-if="batchMode">本次将处理计划中的 {{ inspectionPlan?.items.length }} 条管段，每条独立保存证据并反馈成败。</b><br/>管段 <code>{{ dispatchTarget?.BH }}</code>
        <span v-if="dispatchTarget?.road"> · {{ dispatchTarget.road }}</span>
        <span v-if="dispatchTarget?.level"> · 当前等级 {{ dispatchTarget.level }}</span>
      </div>
      <el-form label-width="88px" class="dispatch-form">
        <el-form-item label="处理人" required>
          <el-select v-model="dispatchForm.assignUserId" placeholder="选择处理人" filterable style="width: 100%">
            <el-option
              v-for="u in assignUsers"
              :key="u.userId"
              :label="u.username"
              :value="u.userId"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="完成时限">
          <el-date-picker
            v-model="dispatchForm.dueAt"
            type="datetime"
            value-format="YYYY-MM-DD HH:mm:ss"
            placeholder="默认按各管段建议时限"
            style="width: 100%"
          />
        </el-form-item>
        <el-form-item label="派单备注">
          <el-input v-model="dispatchForm.remark" type="textarea" :rows="3" placeholder="处置要求、现场注意事项等（可选）" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dispatchVisible = false">取消</el-button>
        <el-button type="primary" :loading="dispatchSubmitting" @click="submitDispatch">确认派单</el-button>
      </template>
    </el-dialog>

    <!-- ============== 处置台账（D4 / P1-3） ============== -->
    <el-drawer v-model="ledgerVisible" size="72%" title="风险处置台账">
      <div class="ledger-toolbar">
        <el-select v-model="ledgerStatus" style="width: 160px" @change="loadLedger">
          <el-option v-for="o in DISP_OPTIONS" :key="o.value" :label="o.label" :value="o.value" />
        </el-select>
        <el-checkbox v-model="ledgerOverdue" @change="loadLedger">只看超期</el-checkbox>
        <span class="muted">共 {{ ledgerCount }} 条 · 同一管段仅显示最新处置</span>
        <button class="toolbar-btn" @click="loadLedger">刷新</button>
      </div>
      <div v-if="ledgerLoading" class="loading">加载中…</div>
      <div v-else-if="ledgerItems.length === 0" class="empty-mini">暂无台账记录</div>
      <el-table v-else :data="ledgerItems" size="small" border style="width: 100%">
        <el-table-column prop="pipe_no" label="管段编号" width="150">
          <template #default="{ row }"><code>{{ row.pipe_no }}</code></template>
        </el-table-column>
        <el-table-column label="状态" width="120">
          <template #default="{ row }">
            <span class="disp-tag" :style="{ background: dispStyle(row.status).bg, color: dispStyle(row.status).fg }">
              {{ row.status_label }}
            </span>
            <span v-if="row.overdue" class="overdue-tag">超期</span>
          </template>
        </el-table-column>
        <el-table-column label="责任人 / 班组" width="180">
          <template #default="{ row }">{{ row.owner_user || row.owner_team || '—' }}</template>
        </el-table-column>
        <el-table-column label="完成时限" width="150">
          <template #default="{ row }">{{ fmtTime(row.due_at) }}</template>
        </el-table-column>
        <el-table-column label="结论 / 说明" min-width="220">
          <template #default="{ row }">
            <span class="reason">{{ row.verify_conclusion || row.remark || '—' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="工单" width="110">
          <template #default="{ row }">
            <button v-if="row.order_id" class="link-btn" @click="openOrder(row.order_id)">查看工单</button>
            <span v-else class="muted">—</span>
          </template>
        </el-table-column>
        <el-table-column label="更新时间" width="150">
          <template #default="{ row }">{{ fmtTime(row.updated_at) }}</template>
        </el-table-column>
      </el-table>
    </el-drawer>

    <!-- ============== 风险分析抽屉 ============== -->
    <el-dialog v-model="decisionVisible" title="AI 辅助决策 · 依据与行动" class="risk-product-dialog product-decision-dialog" width="850px" style="max-width:96vw" destroy-on-close><p v-if="decisionLoading">正在核对本批模型、规则和工程约束…</p><el-alert v-if="decisionError" type="error" :title="decisionError" :closable="false"/><RiskDecisionCard v-if="decision" :decision="decision" :can-dispatch="canDisposition" @draft="draftDecision"/><template #footer><el-button @click="downloadEvidence">导出决策证据 JSON</el-button><el-button @click="decisionVisible=false">关闭</el-button></template></el-dialog>
    <el-dialog v-model="planVisible" title="优先巡检计划 · 审阅后派单" class="risk-product-dialog product-decision-dialog" width="1000px" style="max-width:96vw" destroy-on-close><template v-if="inspectionPlan"><p>{{ inspectionPlan.policy }} · 已排除在办 {{ inspectionPlan.excludedActive }} 条 · 本次 {{ inspectionPlan.items.length }} 条</p><el-table :data="inspectionPlan.items"><el-table-column prop="pipeNo" label="管号" min-width="140"/><el-table-column prop="road" label="道路"/><el-table-column prop="level" label="风险"/><el-table-column prop="ownerRole" label="责任角色"/><el-table-column prop="windowHours" label="建议核验小时"/><el-table-column label="建议"><template #default="{row}"><el-button link @click="openDecision(row.pipeNo)">查看依据</el-button></template></el-table-column></el-table><p class="muted">{{ inspectionPlan.batchId }} · {{ inspectionPlan.year }} 年</p></template><el-table v-if="batchResults.length" :data="batchResults"><el-table-column prop="pipeNo" label="管号"/><el-table-column label="结果"><template #default="{row}">{{ row.success ? (row.reused?'复用在办工单':'派单成功') : row.error }}</template></el-table-column></el-table><template #footer><el-button @click="downloadEvidence">导出决策证据 JSON</el-button><el-button v-if="canDisposition" type="primary" :disabled="!inspectionPlan?.items.length" @click="draftPlan">审阅通过，填写批量派单</el-button></template></el-dialog>
    <el-drawer v-model="reasonDrawerVisible" size="440px" :title="reasonRow ? `上榜依据 · ${reasonRow.BH || '管段-' + reasonRow.ID}` : '上榜依据'">
      <template v-if="reasonRow">
        <div class="reason-hero">
          <div class="reason-hero-head">
            <code>{{ reasonRow.BH || `管段-${reasonRow.ID}` }}</code>
            <span class="risk-chip" :style="{ background: PRIORITY_BADGE[reasonRow.priority]?.bg, color: PRIORITY_BADGE[reasonRow.priority]?.fg }">
              {{ reasonRow.priority }}
              <i class="risk-dot" :style="{ background: reasonRow.levelColor || LEVEL_COLOR[reasonRow.level] }" />
              {{ reasonRow.level }}
            </span>
          </div>
          <div class="pipe-road">{{ reasonRow.road || '—' }}</div>
          <div class="reason-hero-metrics">
            <span>模型排序分 <b>{{ reasonRow.prob == null ? '—' : reasonRow.prob.toFixed(4) }}</b></span>
            <span>规则分 <b>{{ reasonRow.total.toFixed(1) }}</b></span>
          </div>
        </div>
        <section class="reason-block">
          <h4>一句话结论</h4>
          <p>{{ reasonRow.rank_reason }}</p>
        </section>
        <section v-if="rowReasons[reasonRow.BH]" class="reason-block">
          <h4>模型依据（A/B 最大特征贡献）</h4>
          <p class="reason-model">{{ rowReasons[reasonRow.BH]!.modelReason }}</p>
          <h4>规则重点</h4>
          <p>{{ rowReasons[reasonRow.BH]!.ruleReason }}</p>
        </section>
        <p v-else-if="!workspace?.metadata.stale" class="muted">{{ reasonsLoading ? '正在计算本管段依据…' : '模型依据暂不可用' }}</p>
        <section v-if="currentDisp(reasonRow)" class="reason-block">
          <h4>当前处置</h4>
          <p>
            <span class="disp-tag" :style="{ background: dispStyle(currentDisp(reasonRow)!.status).bg, color: dispStyle(currentDisp(reasonRow)!.status).fg }">
              {{ currentDisp(reasonRow)!.status_label }}
            </span>
            <span v-if="currentDisp(reasonRow)!.overdue" class="overdue-tag">超期</span>
          </p>
          <p class="disp-meta">
            {{ currentDisp(reasonRow)!.owner_user || currentDisp(reasonRow)!.owner_team || '—' }}
            <template v-if="currentDisp(reasonRow)!.due_at"> · 期限 {{ fmtTime(currentDisp(reasonRow)!.due_at) }}</template>
          </p>
          <el-button v-if="currentDisp(reasonRow)!.order_id" link type="primary" @click="openOrder(currentDisp(reasonRow)!.order_id!)">查看工单</el-button>
        </section>
        <div class="reason-actions">
          <el-button type="primary" :disabled="workspace?.metadata.stale" @click="openDecision(reasonRow.BH)">AI 决策建议</el-button>
          <el-button @click="openAnalysis(reasonRow)">风险分析</el-button>
        </div>
      </template>
    </el-drawer>
    <el-drawer v-model="analysisVisible" size="62%" :title="analysisData ? `风险分析 · ${analysisData.pipeNo}` : '风险分析'">
      <div v-if="analysisLoading" class="loading">加载中…</div>
      <p v-else-if="analysisError" class="error">⚠ {{ analysisError }}</p>
      <template v-else-if="analysisData"><p class="fallback-banner">当前属性与规则的单管试算，供编辑复核。已发布评估和 AI 决策以所示批次为准；属性或规则变更后须重新发布。</p>
        <div class="analysis-head">
          <span>道路：{{ analysisData.road || '—' }}</span>
          <span>规则分：<b>{{ (analysisData.score as any).totalScore }}</b></span>
          <span>等级：<b>{{ (analysisData.score as any).level }}</b></span>
          <span>评估基准年：{{ (analysisData.score as any).currentYear }}</span>
          <span v-if="(analysisData.score as any).ageEstimated" class="muted">管龄为估算值</span>
        </div>
        <table class="priority-table analysis-table">
          <thead>
            <tr>
              <th>维度</th>
              <th>因子</th>
              <th>观测/计算说明</th>
              <th>得分 / 满分</th>
              <th>占比</th>
              <th>规则编号</th>
              <th>依据来源</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="c in analysisData.rootCauses" :key="c.key">
              <td>{{ c.dimension }}</td>
              <td>{{ c.item }}</td>
              <td class="reason">{{ c.note }}</td>
              <td><b>{{ c.score }}</b> / {{ c.max }}</td>
              <td>{{ (c.ratio * 100).toFixed(0) }}%</td>
              <td><code>{{ c.ruleCode || '—' }}</code></td>
              <td>{{ c.source || '来源待补' }}</td>
            </tr>
          </tbody>
        </table>
        <div v-if="analysisData.rootCauses.length === 0" class="empty-mini">暂无高贡献因子</div>
        <div class="advice-block">
          <h3>决策建议</h3>
          <p>{{ (analysisData.advice as any).summary || '—' }}</p>
          <p class="advice-meta">
            数据完整度：
            <b>{{ Math.round(((analysisData.advice as any).confidence ?? 1) * 100) }}%</b>
            <span v-if="((analysisData.advice as any).dataQuality?.advice)">
              · {{ (analysisData.advice as any).dataQuality.advice }}
            </span>
            <span v-if="(analysisData.advice as any).kbVersion">
              · 知识库版本 v{{ (analysisData.advice as any).kbVersion }}
            </span>
            <span v-if="(analysisData.advice as any).generatedAt">
              · 生成于 {{ (analysisData.advice as any).generatedAt }}
            </span>
          </p>
          <p v-if="(analysisData.advice as any).ruleMiss" class="advice-miss">
            未命中知识库规则：{{ (analysisData.advice as any).ruleMissReason }}
          </p>
          <ul v-if="((analysisData.advice as any).actionItems || []).length" class="advice-list">
            <li v-for="item in (analysisData.advice as any).actionItems" :key="item.ruleId">
              <div class="advice-line">
                <el-tag :type="item.preferred ? 'danger' : 'info'" size="small" effect="plain">
                  {{ item.preferred ? '首选' : '备选' }}
                </el-tag>
                <b>{{ item.actionLabel }}</b>
                <code>{{ item.ruleId }}</code>
                <span v-if="item.levelHint" class="muted">{{ item.levelHint }}</span>
                <span v-if="item.windowHours != null" class="muted">{{ item.windowHours }} 小时内</span>
                <span v-if="item.reviewDays != null" class="muted">{{ item.reviewDays }} 天后复查</span>
                <span v-if="item.ownerRole" class="muted">责任：{{ item.ownerRole }}</span>
                <span v-if="item.shutdown" class="muted">涉及停水</span>
              </div>
              <div class="advice-evidence">{{ item.evidence }}</div>
              <div class="advice-source">依据：{{ item.sourceTitle || '来源待补' }}</div>
            </li>
          </ul>
        </div>

        <!-- ============== P2-3 处置方案比选 ============== -->
        <div class="plan-block">
          <div class="attr-head">
            <h3>处置方案比选</h3>
            <span v-if="planData" class="muted">
              知识库对应候选：<b>{{ planLabel(planData.recommended_code) }}</b>
            </span>
          </div>
          <div v-if="planLoading" class="muted">方案计算中…</div>
          <template v-else-if="planData">
            <p class="muted plan-note">
              管段条件：{{ planData.material || '材质缺失' }} · DN{{ planData.diameter_mm ?? '—' }} ·
              管龄 {{ planData.age_years ?? '—' }} 年 · 埋深 {{ planData.depth_m ?? '—' }} m ·
              等级 {{ planData.level || '—' }}
            </p>
            <table class="priority-table plan-table">
              <thead>
                <tr>
                  <th>方案</th>
                  <th>适用性</th>
                  <th>经验成本档</th>
                  <th>参考工期</th>
                  <th>停水</th>
                  <th>参考服务年限</th>
                  <th>效果</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="o in planData.options" :key="o.code" :class="{ 'plan-rejected': !o.applicable }">
                  <td>
                    <b>{{ o.label }}</b>
                    <el-tag v-if="o.recommended" type="danger" size="small" effect="plain" style="margin-left: 6px">
                      推荐
                    </el-tag>
                  </td>
                  <td class="reason">
                    <span v-if="o.applicable" class="plan-ok">初筛通过 · 待现场确认</span>
                    <ul v-else class="plan-reasons">
                      <li v-for="r in o.reject_reasons" :key="r">{{ r }}</li>
                    </ul>
                  </td>
                  <td>
                    {{ o.cost_label }}
                    <div class="muted">{{ o.cost_range }}</div>
                  </td>
                  <td>{{ o.duration_days }} 天</td>
                  <td>{{ o.shutdown ? '是' : '否' }}</td>
                  <td>{{ o.service_life_years ? `${o.service_life_years} 年` : '—' }}</td>
                  <td class="reason">
                    {{ o.effect }}
                    <div class="muted">{{ o.note }}</div>
                  </td>
                </tr>
              </tbody>
            </table>
            <p class="fallback-banner" role="note">{{ planData.decision_reason }}</p>
            <p class="muted">{{ planData.note }}</p>
          </template>
          <div v-else class="empty-mini">暂无方案比选结果</div>
        </div>

        <!-- ============== P2-1 风险事件与影响分析 ============== -->
        <div class="event-block">
          <div class="attr-head">
            <h3>风险事件</h3>
            <div class="event-actions">
              <el-button v-if="canEditEvent" size="small" type="primary" plain @click="openEventDialog">
                手工标注
              </el-button>
              <el-button size="small" plain :loading="impactLoading" @click="runImpact()">影响分析</el-button>
            </div>
          </div>
          <div v-if="eventsLoading" class="muted">事件加载中…</div>
          <div v-else-if="eventItems.length === 0" class="empty-mini">暂无事件记录</div>
          <table v-else class="priority-table event-table">
            <thead>
              <tr>
                <th>时间</th>
                <th>类型</th>
                <th>级别</th>
                <th>来源</th>
                <th>标题</th>
                <th>状态</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="e in eventItems" :key="e.event_id">
                <td class="nowrap">{{ fmtTime(e.occurred_at) }}</td>
                <td>{{ e.event_type_label }}</td>
                <td>{{ e.severity_label }}</td>
                <td>
                  {{ e.source_label }}
                  <span v-if="e.trigger_rule" class="muted"><br />{{ e.trigger_rule }}</span>
                </td>
                <td class="reason">
                  {{ e.title }}
                  <div v-if="e.description" class="muted">{{ e.description }}</div>
                </td>
                <td>{{ e.status_label }}</td>
                <td>
                  <button v-if="canEditEvent" class="link-btn" @click="saveEventImpact(e.event_id)">
                    分析并写回
                  </button>
                  <span v-else class="muted">—</span>
                </td>
              </tr>
            </tbody>
          </table>

          <div v-if="impactResult" class="impact-result">
            <template v-if="impactResult.available">
              <div class="impact-head">影响分析（复用爆管推演 · {{ impactResult.topology_pipe_no }}）</div>
              <div class="impact-grid">
                <span>关阀数 <b>{{ impactResult.valve_close_count ?? 0 }}</b></span>
                <span>影响管段 <b>{{ impactResult.affected_pipe_count ?? 0 }}</b></span>
                <span>影响设备 <b>{{ impactResult.affected_device_count ?? 0 }}</b></span>
                <span>停水设备 <b>{{ impactResult.unserved_device_count ?? 0 }}</b></span>
              </div>
              <p v-if="(impactResult.closed_valve_labels || []).length" class="muted">
                关阀：{{ (impactResult.closed_valve_labels || []).join('、') }}
              </p>
              <p v-if="impactResult.remark" class="muted">{{ impactResult.remark }}</p>
            </template>
            <p v-else class="muted">{{ impactResult.reason }}</p>
          </div>
        </div>

        <div class="attr-block">
          <div class="attr-head">
            <h3>属性修订</h3>
            <el-button
              v-if="canEditAttr"
              size="small"
              type="primary"
              plain
              :disabled="!attrData || attrLoading"
              @click="openAttrDialog"
            >
              修订属性
            </el-button>
          </div>
          <p class="muted">{{ attrData?.ageNote || '属性修订会写入审计记录并自动重算规则分。' }}</p>
          <p v-if="attrError" class="error">⚠ {{ attrError }}</p>
          <div v-else-if="attrLoading" class="muted">属性加载中…</div>
          <template v-else-if="attrData">
            <table v-if="attrData.revisions.length" class="priority-table revision-table">
              <thead>
                <tr>
                  <th>时间</th>
                  <th>字段</th>
                  <th>修订前</th>
                  <th>修订后</th>
                  <th>规则分</th>
                  <th>原因</th>
                  <th>操作人</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="r in attrData.revisions" :key="r.id">
                  <td class="nowrap">{{ r.revised_at }}</td>
                  <td>{{ r.field_label || r.field }}</td>
                  <td>{{ r.old_value ?? '—' }}</td>
                  <td>{{ r.new_value ?? '（清空）' }}</td>
                  <td>
                    {{ r.score_before ?? '—' }} → {{ r.score_after ?? '—' }}
                    <span v-if="r.level_after" class="muted">（{{ r.level_after }}）</span>
                  </td>
                  <td class="reason">{{ r.reason }}</td>
                  <td>{{ r.operator }}</td>
                </tr>
              </tbody>
            </table>
            <div v-else class="empty-mini">暂无修订记录</div>
          </template>
        </div>
      </template>
    </el-drawer>

    <!-- ============== P2-1 手工标注事件 ============== -->
    <el-dialog class="risk-product-dialog" v-model="eventDialogVisible" title="标注风险事件" width="560px" append-to-body>
      <el-form label-width="88px">
        <el-form-item label="事件类型">
          <el-select v-model="eventForm.eventType" style="width: 100%">
            <el-option v-for="o in EVENT_TYPE_OPTIONS" :key="o.value" :label="o.label" :value="o.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="严重级别">
          <el-radio-group v-model="eventForm.severity">
            <el-radio-button v-for="o in SEVERITY_OPTIONS" :key="o.value" :value="o.value">
              {{ o.label }}
            </el-radio-button>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="标题">
          <el-input v-model="eventForm.title" maxlength="80" placeholder="例如：巡检发现路面塌陷伴渗水" />
        </el-form-item>
        <el-form-item label="说明">
          <el-input v-model="eventForm.description" type="textarea" :rows="3" maxlength="300" show-word-limit />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="eventDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="eventSaving" @click="submitEvent">提交</el-button>
      </template>
    </el-dialog>

    <!-- ============== L1 属性修订表单 ============== -->
    <el-dialog class="risk-product-dialog" v-model="attrVisible" title="管段属性修订" width="780px" append-to-body>
      <div v-if="attrData" class="attr-dialog">
        <p class="muted">
          管段 {{ attrData.pipeNo }} · 评估基准年 {{ attrData.year }}；提交后自动重算规则分并回写该年度快照。
        </p>
        <div v-for="g in attrGroups" :key="g.name" class="attr-group">
          <div class="attr-group-title">{{ g.name }}</div>
          <div class="attr-grid">
            <div v-for="f in g.fields" :key="f.field" class="attr-item">
              <label>
                {{ f.label }}<span v-if="f.unit" class="unit">（{{ f.unit }}）</span>
              </label>
              <el-input-number
                v-if="f.type !== 'text'"
                v-model="attrNumberForm[f.field]"
                :min="f.min ?? undefined"
                :max="f.max ?? undefined"
                :precision="f.type === 'integer' ? 0 : 2"
                :step="f.type === 'integer' ? 1 : 0.01"
                controls-position="right"
              />
              <el-input
                v-else
                v-model="attrTextForm[f.field]"
                placeholder="留空表示按缺失值计分"
                maxlength="50"
              />
            </div>
          </div>
        </div>
        <div class="attr-reason">
          <label>修订原因 <span class="required">*</span></label>
          <el-input
            v-model="attrReason"
            type="textarea"
            :rows="2"
            maxlength="200"
            show-word-limit
            placeholder="例如：竣工档案核对，运行压力由 0.35 更正为 0.42"
          />
        </div>
      </div>
      <template #footer>
        <el-button @click="attrVisible = false">取消</el-button>
        <el-button type="primary" :loading="attrSaving" @click="submitAttrRevision">提交修订</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.risk-page {
  padding: 20px 24px;
  max-width: 1700px;
  margin: 0 auto;
  color: #1f2937;
}

.risk-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 16px;
  margin-bottom: 18px;
}
.eyebrow {
  font-size: 11px;
  font-weight: 700;
  letter-spacing: 0.15em;
  color: #2563eb;
  text-transform: uppercase;
}
.risk-header h1 {
  font-size: 24px;
  margin: 6px 0 4px;
}
.risk-header p {
  margin: 0;
  color: #6b7280;
  font-size: 13px;
}
.btn-refresh {
  background: #2563eb;
  color: #fff;
  border: 0;
  border-radius: 6px;
  padding: 8px 14px;
  cursor: pointer;
  font: inherit;
  font-weight: 600;
}
.header-actions {
  display: flex;
  gap: 10px;
  align-items: center;
}
.btn-calc {
  background: #fff;
  color: #2563eb;
  border: 1px solid #2563eb;
  border-radius: 6px;
  padding: 8px 14px;
  cursor: pointer;
  font: inherit;
  font-weight: 600;
}
.btn-calc:hover { background: #eff6ff; }
.btn-catboost {
  background: linear-gradient(115deg, #0f172a, #1d4ed8);
  color: #fff;
  border: 0;
  border-radius: 6px;
  padding: 8px 14px;
  cursor: pointer;
  font: inherit;
  font-weight: 600;
}
.btn-catboost:hover { filter: brightness(1.12); }
.catboost-dialog :deep(.el-dialog__body) {
  max-height: 80vh;
  overflow-y: auto;
  padding: 14px 18px 18px;
}

.stats {
  display: grid;
  grid-template-columns: 1.2fr 1fr 1fr 1fr 1fr 2fr;
  gap: 12px;
  margin-bottom: 16px;
}
.stat {
  background: #fff;
  border: 1px solid #e5e7eb;
  border-radius: 10px;
  padding: 14px 18px;
  display: flex;
  flex-direction: column;
  gap: 4px;
  box-shadow: 0 1px 3px rgba(0, 0, 0, 0.04);
}
.stat span { color: #6b7280; font-size: 12px; }
.stat strong { font-size: 22px; line-height: 1.2; color: #1f2937; }
.stat small { color: #9ca3af; font-size: 11px; }
.stat--wide strong.urgent { font-size: 14px; line-height: 1.5; color: #b91c1c; }
@media (max-width: 1200px) {
  .stats { grid-template-columns: repeat(3, 1fr); }
  .stat--wide { grid-column: span 3; }
}

.main-grid {
  display: block;
  margin-bottom: 16px;
}

.panel {
  background: #fff;
  border: 1px solid #e5e7eb;
  border-radius: 10px;
  padding: 16px 20px;
  box-shadow: 0 1px 3px rgba(0, 0, 0, 0.04);
}
.panel-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  margin-bottom: 12px;
  padding-bottom: 10px;
  border-bottom: 1px solid #e5e7eb;
}
.panel-head h2 {
  font-size: 16px;
  margin: 0 0 4px;
  color: #111827;
}
.panel-head p { margin: 0; color: #6b7280; font-size: 12px; }

.map-head-actions { display: flex; align-items: center; gap: 14px; flex-wrap: wrap; justify-content: flex-end; }
.btn-reset-view {
  border: 1px solid #2563eb; background: #eff6ff; color: #1d4ed8;
  border-radius: 6px; padding: 5px 12px; font-size: 12px; font-weight: 600;
  cursor: pointer; white-space: nowrap;
}
.btn-reset-view:hover { background: #dbeafe; }
.btn-reset-map {
  border: 1px solid #dc2626; background: #fef2f2; color: #b91c1c;
  border-radius: 6px; padding: 5px 12px; font-size: 12px; font-weight: 600;
  cursor: pointer; white-space: nowrap;
}
.btn-reset-map:hover { background: #fee2e2; }
.btn-reset-map:disabled { opacity: 0.6; cursor: not-allowed; }

.map-wrap {
  height: 520px;
  border-radius: 8px;
  overflow: hidden;
  border: 1px solid #e5e7eb;
  position: relative;
}
.map-wrap :deep(.map-wrapper) {
  width: 100%;
  height: 100%;
}

.legend {
  display: flex;
  flex-wrap: wrap;
  gap: 14px;
  font-size: 12px;
  color: #4b5563;
}
.legend span { display: flex; align-items: center; gap: 4px; }
.legend i {
  width: 14px;
  height: 4px;
  border-radius: 2px;
}

.muted { color: #9ca3af; font-size: 12px; }

.priority-head { flex-wrap: wrap; }
.year-tabs { display: flex; gap: 4px; align-items: center; }
.year-picker {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  margin-left: 10px;
  font-size: 12px;
  color: #6b7280;
}
.year-picker :deep(.el-input-number) { width: 108px; }
.year-tab {
  background: #f3f4f6;
  border: 1px solid #e5e7eb;
  border-radius: 6px;
  padding: 8px 14px;
  cursor: pointer;
  font: inherit;
  color: #374151;
  font-weight: 500;
}
.year-tab.active {
  background: #2563eb;
  color: #fff;
  border-color: #2563eb;
}

.toolbar {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  align-items: center;
  margin-bottom: 10px;
}
.toolbar-btn {
  background: #fff;
  border: 1px solid #d1d5db;
  border-radius: 6px;
  padding: 6px 12px;
  cursor: pointer;
  font: inherit;
  color: #374151;
}
.toolbar-btn:hover { background: #f9fafb; }

.fallback-banner {
  background: #fffbeb;
  border: 1px solid #fde68a;
  color: #92400e;
  border-radius: 6px;
  padding: 8px 12px;
  font-size: 13px;
  margin-bottom: 10px;
}

.priority-summary {
  display: flex;
  justify-content: space-between;
  font-size: 13px;
  padding: 10px 14px;
  background: #f9fafb;
  border-radius: 6px;
  margin-bottom: 10px;
  color: #1f2937;
}

.priority-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 13px;
}
.priority-table th, .priority-table td {
  padding: 8px 10px;
  border-bottom: 1px solid #e5e7eb;
  text-align: left;
  vertical-align: middle;
  white-space: nowrap;
}
.priority-table th {
  background: #f9fafb;
  color: #6b7280;
  font-weight: 600;
  font-size: 12px;
}
.priority-table tbody tr { cursor: pointer; }
.priority-table tbody tr:hover { background: #f9fafb; }
.priority-pager {
  margin-top: 12px;
  justify-content: flex-end;
}
.priority-table code {
  font-family: ui-monospace, Consolas, monospace;
  font-size: 12px;
  color: #1f2937;
}
.priority-table .ellipsis {
  max-width: 200px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.reason { font-size: 12px; color: #4b5563; }
.rank-reason { min-width: 290px; max-width: 440px; white-space: normal; line-height: 1.65; }
.reason-facts { color: #27384b; font-weight: 500; }
.reason-model { color: #346385; }
.reason-note { line-height: 1.6; }

.level-tag {
  border: 1px solid;
  border-radius: 100px;
  padding: 2px 8px;
  font-size: 11px;
  font-weight: 600;
}
.prio-badge {
  display: inline-block;
  border-radius: 4px;
  padding: 2px 8px;
  font-size: 11px;
  font-weight: 700;
}

/* 排查优先级精简表：固定列宽，理由列占满剩余宽度，避免出现大片空白 */
.priority-compact { table-layout: fixed; }
.priority-compact .num { text-align: right; font-variant-numeric: tabular-nums; }
.priority-compact .col-rank { width: 84px; }
.priority-compact .col-pipe { width: 200px; }
.priority-compact .col-score { width: 100px; }
.priority-compact .col-risk { width: 96px; }
.priority-compact .col-disp { width: 92px; }
.priority-compact .col-actions { width: 150px; }
.rank-no { margin-right: 6px; }
.pipe-cell code { font-size: 12px; }
.pipe-road {
  margin-top: 2px;
  max-width: 178px;
  overflow: hidden;
  text-overflow: ellipsis;
  color: #6b7280;
  font-size: 12px;
}
.risk-chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  border-radius: 100px;
  padding: 2px 9px;
  font-size: 11px;
  font-weight: 700;
  white-space: nowrap;
}
.risk-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: currentColor;
}
.disp-none { color: #9ca3af; font-size: 12px; }
.reason-line {
  display: flex;
  flex-direction: column;
  gap: 2px;
  max-width: none;
  color: #4b5563;
  font-size: 12px;
  line-height: 1.5;
  cursor: pointer;
}
.reason-line .rl {
  display: flex;
  align-items: baseline;
  gap: 6px;
  min-width: 0;
}
.reason-line .rl-k {
  flex: none;
  color: #9ca3af;
  font-size: 11px;
}
.reason-line .rl-v {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.reason-line:hover .rl-v { color: #2563eb; text-decoration: underline; }
.rl-model .rl-v { color: #346385; }
.rl-rule .rl-v { color: #6b5b2e; }
.more-btn { color: #6b7280; }

.reason-hero {
  padding: 12px 14px;
  background: #f9fafb;
  border-radius: 8px;
  margin-bottom: 16px;
}
.reason-hero-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}
.reason-hero-head code { font-size: 15px; font-weight: 600; }
.reason-hero .pipe-road { max-width: none; margin-top: 4px; }
.reason-hero-metrics {
  display: flex;
  gap: 18px;
  margin-top: 10px;
  font-size: 12px;
  color: #6b7280;
}
.reason-hero-metrics b { color: #1f2937; font-variant-numeric: tabular-nums; }
.reason-block { margin-bottom: 18px; }
.reason-block h4 {
  margin: 0 0 6px;
  font-size: 12px;
  font-weight: 600;
  color: #6b7280;
}
.reason-block p { margin: 0 0 8px; font-size: 13px; line-height: 1.7; color: #27384b; }
.reason-block .reason-model { color: #346385; }
.reason-actions {
  display: flex;
  gap: 10px;
  padding-top: 12px;
  border-top: 1px solid #e5e7eb;
}

.link-btn {
  background: none;
  border: 0;
  color: #2563eb;
  cursor: pointer;
  padding: 0 4px;
  font: inherit;
}
.link-btn:hover { text-decoration: underline; }
.link-btn.danger { color: #b91c1c; }

/* 处置台账（P1-3） */
.disp-cell { min-width: 96px; }
.disp-tag {
  display: inline-block;
  border-radius: 4px;
  padding: 1px 7px;
  font-size: 11px;
  font-weight: 600;
}
.disp-tag.disp-link { cursor: pointer; }
.disp-tag.disp-link:hover { text-decoration: underline; filter: brightness(0.94); }
.overdue-tag {
  display: inline-block;
  margin-left: 4px;
  border-radius: 4px;
  padding: 1px 6px;
  font-size: 11px;
  font-weight: 700;
  color: #fff;
  background: #dc2626;
}
.disp-meta {
  margin-top: 3px;
  font-size: 11px;
  color: #6b7280;
  line-height: 1.4;
}
.row-actions { white-space: nowrap; }

.ledger-toolbar {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 12px;
}
.ledger-toolbar .muted { flex: 1; font-size: 12px; }

.dispatch-tip {
  margin-bottom: 14px;
  padding: 8px 12px;
  background: #f9fafb;
  border-radius: 6px;
  font-size: 13px;
  color: #374151;
}
.dispatch-tip code {
  font-family: ui-monospace, Consolas, monospace;
  color: #1f2937;
}

.analysis-head {
  display: flex;
  flex-wrap: wrap;
  gap: 18px;
  padding: 10px 14px;
  background: #f9fafb;
  border-radius: 6px;
  margin-bottom: 12px;
  font-size: 13px;
}
.advice-block {
  margin-top: 16px;
  border-top: 1px solid #e5e7eb;
  padding-top: 12px;
}
.advice-block h3 { font-size: 14px; margin: 0 0 6px; }
.advice-block p { margin: 0; color: #4b5563; font-size: 13px; line-height: 1.6; }
.advice-meta { margin-top: 4px !important; color: #6b7280 !important; font-size: 12px !important; }
.advice-miss { margin-top: 6px !important; color: #b45309 !important; font-size: 12px !important; }
.advice-list { margin: 8px 0 0; padding: 0; list-style: none; }
.advice-list li { padding: 8px 0; border-top: 1px dashed #e5e7eb; }
.advice-line { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; font-size: 13px; color: #111827; }
.advice-line code { font-size: 11px; color: #6b7280; background: #f3f4f6; padding: 1px 4px; border-radius: 3px; }
.advice-evidence { margin-top: 4px; font-size: 12px; color: #4b5563; }
.advice-source { margin-top: 2px; font-size: 12px; color: #9ca3af; }

/* L1 属性修订（P1-5） */
.attr-block {
  margin-top: 16px;
  border-top: 1px solid #e5e7eb;
  padding-top: 12px;
}
.attr-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}
.attr-head h3 { font-size: 14px; margin: 0; }
.attr-block > .muted { margin: 6px 0 10px; }

/* P2-2 相对排名 */
.rank-delta { white-space: nowrap; font-weight: 600; }
.rank-delta .up { color: #dc2626; }
.rank-delta .down { color: #16a34a; }

/* P2-3 处置方案比选 */
.plan-block,
.event-block {
  margin-top: 16px;
  border-top: 1px solid #e5e7eb;
  padding-top: 12px;
}
.plan-note { margin: 6px 0 10px; }
.plan-table td { vertical-align: top; }
.plan-ok { color: #15803d; font-weight: 600; }
.plan-reasons { margin: 0; padding-left: 16px; color: #b45309; font-size: 12px; }
.plan-rejected { background: #fafafa; }
.plan-rejected b { color: #6b7280; }

/* P2-1 风险事件与影响分析 */
.event-actions { display: flex; gap: 8px; }
.event-table td { vertical-align: top; }
.impact-result {
  margin-top: 10px;
  padding: 10px 12px;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  border-radius: 6px;
}
.impact-head { font-size: 13px; font-weight: 600; margin-bottom: 6px; }
.impact-grid {
  display: flex;
  flex-wrap: wrap;
  gap: 16px;
  font-size: 12px;
  color: #4b5563;
}
.impact-grid b { color: #111827; font-size: 14px; }
.revision-table td.nowrap { white-space: nowrap; }
.revision-table .reason { max-width: 260px; }
.attr-dialog {
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.attr-group-title {
  font-size: 13px;
  font-weight: 600;
  color: #374151;
  margin-bottom: 8px;
  padding-left: 8px;
  border-left: 3px solid #2563eb;
}
.attr-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px 18px;
}
.attr-item {
  display: flex;
  align-items: center;
  gap: 10px;
}
.attr-item label {
  flex: 0 0 104px;
  font-size: 13px;
  color: #4b5563;
}
.attr-item .unit { color: #9ca3af; font-size: 12px; }
.attr-item :deep(.el-input-number),
.attr-item :deep(.el-input) { flex: 1; width: 100%; }
.attr-reason label {
  display: block;
  font-size: 13px;
  color: #4b5563;
  margin-bottom: 6px;
}
.attr-reason .required { color: #d43d35; }

.empty-mini {
  text-align: center;
  padding: 24px;
  color: #9ca3af;
  font-size: 13px;
}
.loading {
  padding: 24px;
  text-align: center;
  color: #6b7280;
  font-size: 13px;
}
.error {
  background: #fef2f2;
  border: 1px solid #fecaca;
  color: #b91c1c;
  border-radius: 6px;
  padding: 8px 12px;
  font-size: 13px;
  margin-bottom: 12px;
}
</style>
<style scoped>
.product-filters{display:flex;align-items:end;flex-wrap:wrap;gap:12px;margin:16px 0}.product-filters label{display:flex;flex-direction:column;gap:5px;font-size:12px;color:#647b80}.product-filters :deep(.el-input){max-width:220px}.filter-inline{display:flex;align-items:center;gap:8px}.suggest-hint{float:right;margin-left:12px;color:#9ca3af;font-size:12px}
</style>

<style>.product-decision-dialog .el-dialog__body{max-height:calc(100vh - 260px);overflow:auto}.product-decision-dialog{margin-top:6vh!important}</style>

<style scoped>.priority-table-scroll{width:100%;overflow-x:auto}.priority-table-scroll .priority-table{min-width:1350px}</style>

<style>
.risk-product-dialog{max-width:96vw!important;max-height:88vh;margin:6vh auto!important;display:flex;flex-direction:column;box-sizing:border-box}
.risk-product-dialog .el-dialog__header,.risk-product-dialog .el-dialog__footer{flex-shrink:0}
.risk-product-dialog .el-dialog__body{min-height:0;min-width:0;overflow:auto}
.risk-product-dialog .el-form-item__content{min-width:0}
.risk-product-dialog .el-date-editor{max-width:100%}
</style>
