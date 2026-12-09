/** 抢修工单相关类型 */

/** 算法下发的候选管段，pipeId 与 pipe_topology.pipe_no 对齐 */
export interface CandidatePipe {
  pipeId: string
  fromNode: string
  toNode: string
  /** 本工单内的相对得分，第一名归一化为 1 */
  score: number
  evidence: string | null
}

/** 风险评分的高贡献子项（来自 RiskAnalysisService.riskRootCauses） */
export interface RepairAdviceRiskPoint {
  dimension: string
  item: string
  score: number
  max: number
  ratio: number
  source: string
  note: string
}

/**
 * 维修建议：基于候选管段（P1）的四维评分，生成的机理 / 动作 / 组合风险建议。
 *
 * 与 backend RiskAnalysisService.adviceForOrder 对齐：
 *  - level / priority / action / review：基础等级建议（P0~P3）
 *  - mechanism：风险机理（按维度逐条）
 *  - actions：具体动作清单
 *  - triggers：多因素组合风险
 *  - summary：一句话总结
 *  - riskPoints：超过该项满分 60% 的高贡献子项
 *  - totalScore / pipeNo：当前候选管段的综合分与编号
 *  - available：是否拿到了真实评分数据（false 时给的是降级默认建议）
 *  - reason：当 available=false 时给出原因（如"未找到候选管段属性"）
 */
export interface RepairAdviceResponse {
  available: boolean
  reason?: string
  level: string
  priority: string
  action: string
  review: string
  mechanism: string[]
  actions: string[]
  triggers: string[]
  summary: string
  riskPoints: RepairAdviceRiskPoint[]
  totalScore?: number
  pipeNo?: string
}

export interface RepairOrderResponse {
  orderId: string
  deviceId: string
  deviceType: number | null
  deviceTypeName: string | null
  zoneId: number | null
  zoneName: string | null
  leakLevel: number
  leakLevelName: string
  leakLocation: string | null
  orderStatus: number
  orderStatusName: string
  assignUserId: number | null
  assignUserName: string | null
  createTime: string
  finishTime: string | null
  /** 以下 AI 研判证据由建单时落库，旧工单为 null */
  eventType: 'GRADUAL' | 'BURST' | 'UNKNOWN' | null
  eventTypeName: string | null
  confidence: number | null
  evidenceType: string | null
  modelVersion: string | null
  candidatePipes: CandidatePipe[] | null
  /** 关联管段业务主键，与风险台账/复发统计关联 */
  pipeNo: string | null
  /** pipe_no 来源：alarm_candidate / backfill_candidate / history_event / manual */
  pipeNoSource: string | null
  /** 工单类型：emergency 应急抢修 / planned 计划维修 */
  orderType: 'emergency' | 'planned' | null
  orderTypeName: string | null
  /** 以下为完工闭环信息，旧工单为 null */
  actualCause: string | null
  actionTaken: string | null
  /** 抢修运维成本（元） */
  repairCost: number | null
  /** 停水时长（小时） */
  downtimeHours: number | null
  outcome: string | null
}

export interface RepairOrderStatisticsResponse {
  total: number
  pending: number
  inProgress: number
  completed: number
}

export interface RepairOrderPageQuery {
  page?: number
  size?: number
  deviceId?: string
  orderStatus?: number
  leakLevel?: number
}

export interface RepairOrderAssignRequest {
  assignUserId: number
}

export interface RepairOrderStatusUpdateRequest {
  orderStatus: number
  /** 完工必填：实际故障原因 */
  actualCause?: string
  /** 完工必填：实际处置措施 */
  actionTaken?: string
  repairCost?: number | null
  downtimeHours?: number | null
  outcome?: string
}

export type RepairOrderPhotoStage = 'BEFORE' | 'AFTER'

export interface RepairOrderPhotoResponse {
  photoId: string
  orderId: string
  photoStage: RepairOrderPhotoStage
  photoStageName: string
  originalName: string | null
  contentType: string
  fileSize: number
  width: number
  height: number
  latitude: number | null
  longitude: number | null
  locationAccuracyM: number | null
  capturedAt: string | null
  uploadedAt: string
  uploadedBy: number
  qualityStatus: 'PASS' | 'WARN' | 'REJECT'
  qualityScore: number | null
  blurScore: number | null
  brightnessScore: number | null
  qualityReasons: string | null
  modelVersion: string | null
  reviewStatus: 'PENDING' | 'PASS' | 'REJECT'
  reviewRemark: string | null
}

export const ORDER_STATUSES = [
  { value: 0, label: '待处理' },
  { value: 1, label: '处理中' },
  { value: 2, label: '已完成' },
] as const

export const LEAK_LEVELS = [
  { value: 1, label: '轻微' },
  { value: 2, label: '中等' },
  { value: 3, label: '严重' },
] as const
