/**
 * 管网风险评估 API 客户端。
 *
 * 口径（改进设计 D2 / P0-2 / P0-6）：
 * - 排序以年度模型排序分为主，规则分兜底；后端返回 sort_source 标注 model / rule_fallback。
 * - 年份不再限定 2024/2025，按“预测目标年”传参，以页面明确选择的基准年为准。
 * - 排查优先级为服务端真分页，前端不得再自行切片重排。
 */
import { http, request } from '@/utils/request'

export interface RiskLevelCount {
  level: string
  count: number
  levelColor?: string
}

export interface RiskSummary {
  year: number
  batch_id: string
  total: number
  by_level: Record<string, number>
  urgent_action: string
  resource_plan: string
  strategy: string
  high_ratio: number
  pipes_count: number
  levels: RiskLevelCount[]
  sort_source: 'model' | 'rule_fallback'
  score_kind?: 'rank_score'
  probability_calibrated?: false
  with_prob: number
  /** P2-2 相对排名摘要（与上一批次比较） */
  rank_change?: { compared: number; moved_up: number; moved_down: number }
  rank_movers?: { pipe_no: string; road: string | null; rank_no: number; prev_rank: number | null; rank_delta: number }[]
}

export interface DispositionState {
  id: number
  pipe_no: string
  status: string
  status_label: string
  focus_level: number | null
  focus_reason: string | null
  owner_team: string | null
  owner_user: string | null
  due_at: string | null
  verify_conclusion: string | null
  order_id: string | null
  remark: string | null
  created_at: string
  updated_at: string
  overdue: boolean
  history_count: number
}

export interface DispositionActionPayload {
  assignUserId?: number
  dueAt?: string
  remark?: string
  conclusion?: string
  ownerTeam?: string
}

export interface PriorityItem {
  ID: number | null
  BH: string
  road: string
  total: number
  prob: number | null
  level: string
  levelColor: string
  priority: 'P0' | 'P1' | 'P2'
  rank_no: number
  /** P2-2 相对排名：上一批次名次与变化（正数=上升） */
  prev_rank?: number | null
  rank_delta?: number | null
  sort_source: 'model' | 'rule_fallback'
  rank_reason: string
  disposition?: DispositionState | null
}

export interface PriorityResp {
  year: number
  batch_id: string
  count: number
  page: number
  size: number
  items: PriorityItem[]
  sort_source: 'model' | 'rule_fallback'
}

export interface PriorityQuery {
  year: number
  page?: number
  size?: number
  level?: string
  q?: string
  sort?: 'prob' | 'score'
}

export interface RootCause {
  dimension: string
  key: string
  item: string
  score: number
  max: number
  ratio: number
  ruleCode: string
  source: string
  note: string
}

export interface RiskAnalysis {
  pipeNo: string
  road: string
  score: Record<string, unknown>
  rootCauses: RootCause[]
  advice: Record<string, unknown>
}

export async function fetchRiskSummary(year?: number): Promise<RiskSummary> {
  return request<RiskSummary>(http.get('/api/risk/overview/summary', { params: { year } }))
}

export async function fetchRiskPriority(query: PriorityQuery): Promise<PriorityResp> {
  return request<PriorityResp>(http.get('/api/risk/overview/priority', { params: query }))
}

export async function fetchRiskAnalysis(pipeId: number, year?: number): Promise<RiskAnalysis> {
  return request<RiskAnalysis>(http.get(`/api/risk/pipes/${pipeId}/analysis`, { params: { year } }))
}

export async function refreshRiskSnapshot(year: number): Promise<Record<string, unknown>> {
  return request<Record<string, unknown>>(http.post('/api/risk/overview/refresh', null, { params: { year } }))
}

// ============== 风险处置台账（D4 / P1-3） ==============

export interface DispositionDetail {
  current: DispositionState | null
  history: DispositionState[]
}

export interface DispositionLedger {
  count: number
  page: number
  size: number
  items: DispositionState[]
}

/** 台账列表：每个管段取最新一条，可按状态与超期筛选 */
export async function fetchDispositionLedger(params: {
  status?: string
  overdue?: boolean
  page?: number
  size?: number
}): Promise<DispositionLedger> {
  return request<DispositionLedger>(http.get('/api/risk/disposition', { params }))
}

export async function fetchDisposition(pipeNo: string): Promise<DispositionDetail> {
  return request<DispositionDetail>(http.get(`/api/risk/disposition/${encodeURIComponent(pipeNo)}`))
}

/** 派单：生成 order_type=planned 的工单，并在台账留一条 dispatched */
export async function dispatchRiskPipe(
  pipeNo: string,
  payload: DispositionActionPayload,
): Promise<{ order_id: string; order_type: string; disposition: DispositionState }> {
  return request(http.post(`/api/risk/disposition/${encodeURIComponent(pipeNo)}/dispatch`, payload))
}

/** 核实无风险：conclusion 必填 */
export async function verifyRiskPipe(pipeNo: string, payload: DispositionActionPayload): Promise<DispositionState> {
  return request(http.post(`/api/risk/disposition/${encodeURIComponent(pipeNo)}/verify`, payload))
}

/** 纳入改造计划：remark 必填 */
export async function planRiskPipe(pipeNo: string, payload: DispositionActionPayload): Promise<DispositionState> {
  return request(http.post(`/api/risk/disposition/${encodeURIComponent(pipeNo)}/plan`, payload))
}

/** 忽略并说明：remark 必填 */
export async function ignoreRiskPipe(pipeNo: string, payload: DispositionActionPayload): Promise<DispositionState> {
  return request(http.post(`/api/risk/disposition/${encodeURIComponent(pipeNo)}/ignore`, payload))
}

export async function exportRiskCsv(query: PriorityQuery): Promise<Blob> {
  const resp = await http.get('/api/risk/overview/export', {
    params: query,
    responseType: 'blob',
    timeout: 120000,
  })
  return resp.data as Blob
}

// ============== L1 管段属性修订（D6 / P1-5） ==============

export interface PipeAttributeField {
  field: string
  label: string
  group: string
  type: 'text' | 'integer' | 'decimal'
  unit: string | null
  min: number | null
  max: number | null
  value: string | number | null
}

export interface PipeAttrRevision {
  id: number
  field: string
  field_label: string | null
  old_value: string | null
  new_value: string | null
  reason: string
  operator: string
  reference_year: number | null
  score_before: number | null
  score_after: number | null
  level_before: string | null
  level_after: string | null
  revised_at: string
}

export interface PipeAttributesResp {
  pipeId: number
  pipeNo: string
  year: number
  ageNote: string
  fields: PipeAttributeField[]
  revisions: PipeAttrRevision[]
}

export interface PipeAttrRevisionResult {
  pipeId: number
  pipeNo: string
  referenceYear: number
  changed: number
  scoreBefore: number | null
  scoreAfter: number | null
  levelBefore: string | null
  levelAfter: string | null
  rescored: boolean
  rescoreReason: string | null
  batchId: string | null
  revisions: PipeAttrRevision[]
}

/** 单管可修订字段当前值与修订历史 */
export async function fetchPipeAttributes(pipeId: number, year?: number): Promise<PipeAttributesResp> {
  return request<PipeAttributesResp>(http.get(`/api/risk/pipes/${pipeId}/attributes`, { params: { year } }))
}

/** 提交属性修订：原因必填，后端做字段级 diff 并自动重算 */
export async function revisePipeAttributes(
  pipeId: number,
  payload: { reason: string; year?: number; changes: Record<string, string | number | null> },
): Promise<PipeAttrRevisionResult> {
  return request<PipeAttrRevisionResult>(http.put(`/api/risk/pipes/${pipeId}/attributes`, payload))
}

// ============== L2 规则配置（D6 / P1-6） ==============

/** 当前生效的规则配置视图 */
export interface RiskRuleCurrent {
  id: number | null
  version: number
  status: string
  note: string | null
  publisher: string | null
  publishedAt: string | null
  maxScores: Record<string, number>
  high: number
  mediumHigh: number
  medium: number
}

export interface RiskRuleFactor {
  key: string
  dimension: string
  dimensionLabel: string
  label: string
  maxScore: number
  defaultMaxScore: number
  missingScore: number | null
  formula: string
  ruleCode: string
  sourceDoc: string
}

export interface RiskRuleCatalogue {
  current: RiskRuleCurrent
  factors: RiskRuleFactor[]
  dimensions: { key: string; label: string; maxScore: number }[]
  totalMax: number
}

export interface RiskRuleVersion {
  id: number
  version: number
  status: string
  note: string | null
  publisher: string | null
  published_at: string | null
  created_at: string
}

export interface RuleConfigPayload {
  factors: { key: string; maxScore: number }[]
  levels: { high: number; mediumHigh: number; medium: number }
  note?: string
}

export interface RulePreviewSample {
  pipeNo: string
  road: string | null
  beforeScore: number
  afterScore: number
  delta: number
  beforeLevel: string
  afterLevel: string
}

export interface RulePreviewResult {
  year: number
  version: string
  scored: number
  changed: number
  upgraded: number
  downgraded: number
  levelChanged: number
  avgDelta: number
  beforeDistribution: Record<string, number>
  afterDistribution: Record<string, number>
  samples: RulePreviewSample[]
}

export interface RuleConfigPublishResult {
  current: RiskRuleCurrent
  refresh: Record<string, unknown>
}

export async function fetchRuleCatalogue(): Promise<RiskRuleCatalogue> {
  return request<RiskRuleCatalogue>(http.get('/api/risk/rules'))
}

export async function fetchRuleVersions(): Promise<RiskRuleVersion[]> {
  return request<RiskRuleVersion[]>(http.get('/api/risk/rules/versions'))
}

/** 变更影响预演：全量试算，不落库 */
export async function previewRuleConfig(
  payload: RuleConfigPayload,
  year?: number,
): Promise<RulePreviewResult> {
  return request<RulePreviewResult>(http.post('/api/risk/rules/preview', payload, { params: { year } }))
}

/** 发布新版本，并自动重算对应年度快照 */
export async function publishRuleConfig(
  payload: RuleConfigPayload,
  year?: number,
): Promise<RuleConfigPublishResult> {
  return request<RuleConfigPublishResult>(
    http.post('/api/risk/rules/publish', payload, { params: { year }, timeout: 300000 }),
  )
}

/** 回滚到指定历史版本：复制该版本配置生成新版本 */
export async function rollbackRuleConfig(
  id: number,
  year?: number,
): Promise<RuleConfigPublishResult> {
  return request<RuleConfigPublishResult>(
    http.post(`/api/risk/rules/versions/${id}/rollback`, null, {
      params: { year },
      timeout: 300000,
    }),
  )
}

// ============== 风险知识库（D5 / P1-7） ==============

export interface KbSource {
  sourceId: string
  title: string
  issuer?: string | null
  docNo?: string | null
  version?: string | null
  publishDate?: string | null
  status: string
  note?: string | null
}

export interface KbRule {
  ruleId: string
  material: string
  ageFrom: number
  ageTo: number | null
  stage: number
  actionCode: string
  actionLabel: string
  levelHint: string
  windowHours: number | null
  reviewDays: number | null
  ownerRole: string | null
  costLevel: number | null
  shutdown: boolean
  evidenceTpl: string | null
  sourceId: string | null
  sourceTitle?: string | null
  version: number
  status: 'draft' | 'published' | 'disabled'
  effectiveFrom: string | null
  updatedAt?: string | null
}

export interface KbRulePayload {
  material: string
  ageFrom: number
  ageTo: number | null
  stage: number
  actionCode: string
  actionLabel: string
  levelHint: string
  windowHours: number | null
  reviewDays: number | null
  ownerRole: string | null
  costLevel: number | null
  shutdown: boolean
  evidenceTpl: string | null
  sourceId: string | null
  effectiveFrom: string | null
}

export interface KbSourcePayload {
  sourceId?: string | null
  title: string
  issuer?: string | null
  docNo?: string | null
  version?: string | null
  publishDate?: string | null
  status?: string
  note?: string | null
}

export interface KbStageOption {
  value: number
  label: string
}

export interface KbActionOption {
  code: string
  label: string
}

export interface KbCatalogue {
  materials: string[]
  stages: KbStageOption[]
  actions: KbActionOption[]
  sources: KbSource[]
}

/** 知识库筛选项：管材、阶段、动作码与标准来源 */
export async function fetchKbCatalogue(): Promise<KbCatalogue> {
  return request<KbCatalogue>(http.get('/api/risk/kb/catalogue'))
}

/** 规则列表：可按管材与状态筛选 */
export async function fetchKbRules(params: { material?: string; status?: string } = {}): Promise<KbRule[]> {
  return request<KbRule[]>(http.get('/api/risk/kb/rules', { params }))
}

/** 新建规则草稿 */
export async function createKbRule(payload: KbRulePayload): Promise<KbRule> {
  return request<KbRule>(http.post('/api/risk/kb/rules', payload))
}

/** 更新规则：保存后回到 draft，版本号 +1 */
export async function updateKbRule(ruleId: string, payload: KbRulePayload): Promise<KbRule> {
  return request<KbRule>(http.put(`/api/risk/kb/rules/${encodeURIComponent(ruleId)}`, payload))
}

export async function publishKbRule(ruleId: string): Promise<KbRule> {
  return request<KbRule>(http.post(`/api/risk/kb/rules/${encodeURIComponent(ruleId)}/publish`))
}

export async function disableKbRule(ruleId: string): Promise<KbRule> {
  return request<KbRule>(http.post(`/api/risk/kb/rules/${encodeURIComponent(ruleId)}/disable`))
}

/** 标准来源列表 */
export async function fetchKbSources(): Promise<KbSource[]> {
  return request<KbSource[]>(http.get('/api/risk/kb/sources'))
}

export async function createKbSource(payload: KbSourcePayload): Promise<KbSource> {
  return request<KbSource>(http.post('/api/risk/kb/sources', payload))
}

export async function updateKbSource(sourceId: string, payload: KbSourcePayload): Promise<KbSource> {
  return request<KbSource>(http.put(`/api/risk/kb/sources/${encodeURIComponent(sourceId)}`, payload))
}

// ============== P2-1 风险事件与影响分析 ==============

export interface PipeEvent {
  event_id: string
  pipe_no: string
  road?: string | null
  event_type: string
  event_type_label: string
  source: 'manual' | 'rule'
  source_label: string
  severity: number
  severity_label: string
  title: string
  description: string | null
  status: string
  status_label: string
  trigger_rule: string | null
  impact_summary: PipeImpact | null
  occurred_at: string
  created_by: string | null
  created_at: string
}

export interface PipeImpact {
  pipe_no: string
  available: boolean
  reason?: string
  topology_pipe_no?: string
  zone_id?: number | null
  valve_close_count?: number
  affected_pipe_count?: number
  affected_device_count?: number
  unserved_device_count?: number
  closed_valve_labels?: string[]
  affected_segments?: Record<string, unknown>[]
  affected_devices?: Record<string, unknown>[]
  outage_scopes?: Record<string, unknown>[]
  remark?: string
}

export interface PipeEventPage {
  total: number
  page: number
  size: number
  items: PipeEvent[]
}

export async function fetchPipeEvents(params: {
  pipeNo?: string
  status?: string
  page?: number
  size?: number
}): Promise<PipeEventPage> {
  return request<PipeEventPage>(http.get('/api/risk/events', { params }))
}

/** 手工标注事件 */
export async function createPipeEvent(payload: {
  pipeNo: string
  eventType: string
  severity: number
  title?: string
  description?: string
  occurredAt?: string
}): Promise<PipeEvent> {
  return request<PipeEvent>(http.post('/api/risk/events', payload))
}

/** 规则扫描：按重复爆管 / 脆性管材 / 超压三条规则生成事件（同规则 30 天内去重） */
export async function scanPipeEvents(year?: number): Promise<{
  year: number
  scanned: number
  created: number
  skipped: number
  created_by_rule: Record<string, number>
}> {
  return request(http.post('/api/risk/events/scan', null, { params: { year } }))
}

/** 影响分析：复用爆管推演，返回关阀与停水范围；拓扑无该管段时 available=false */
export async function fetchPipeImpact(pipeNo: string): Promise<PipeImpact> {
  return request<PipeImpact>(http.get('/api/risk/events/impact', { params: { pipeNo } }))
}

export async function persistPipeEventImpact(eventId: string): Promise<PipeEvent> {
  return request<PipeEvent>(http.post(`/api/risk/events/${eventId}/impact`))
}

// ============== P2-3 处置方案比选 ==============

export interface PlanOption {
  code: 'replace' | 'trenchless' | 'patch' | 'monitor'
  label: string
  applicable: boolean
  reject_reasons: string[]
  cost_level: number
  cost_label: string
  cost_range: string
  duration_days: number
  shutdown: boolean
  service_life_years: number
  effect: string
  note: string
  recommended?: boolean
  rank?: number
}

export interface PipePlanCompare {
  pipe_no: string
  road: string | null
  material: string
  diameter_mm: number | null
  age_years: number | null
  depth_m: number | null
  install_type: string | null
  level: string | null
  score: number | null
  prob: number | null
  year: number | null
  recommended_code: string | null
  options: PlanOption[]
  decision_reason: string
  note: string
}

/** 四个固定方案的硬约束过滤与字典序推荐 */
export async function fetchPipePlans(pipeNo: string, year?: number): Promise<PipePlanCompare> {
  return request<PipePlanCompare>(http.get(`/api/risk/pipes/${encodeURIComponent(pipeNo)}/plans`, { params: { year } }))
}