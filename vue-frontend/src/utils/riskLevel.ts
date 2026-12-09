/**
 * 风险等级单一定义（改进设计 D3 / 路线图 P1-11）。
 *
 * 四档阈值与颜色必须与后端 `LevelRules` 完全一致：
 *   ≥75 高风险   #f5222d
 *   ≥60 较高风险 #fa8c16
 *   ≥45 中风险   #fadb14
 *   <45 低风险   #52c41a
 *
 * 2D 地图、3D 大屏、列表共用本文件，禁止在组件内再写阈值或色值。
 * 接口返回 `level` 时优先采信接口值（后端单一真源），缺失时才按分数兜底。
 */

export type RiskLevel = '高风险' | '较高风险' | '中风险' | '低风险'

/** 高风险下限（含） */
export const RISK_HIGH_MIN = 75
/** 较高风险下限（含） */
export const RISK_MEDIUM_HIGH_MIN = 60
/** 中风险下限（含） */
export const RISK_MEDIUM_MIN = 45

/** 与后端 LevelRules 一致的等级配色 */
export const RISK_LEVEL_COLORS: Record<RiskLevel, string> = {
  高风险: '#f5222d',
  较高风险: '#fa8c16',
  中风险: '#fadb14',
  低风险: '#52c41a',
}

/** 从高到低排列，用于图例与筛选项 */
export const RISK_LEVELS: RiskLevel[] = ['高风险', '较高风险', '中风险', '低风险']

/** 图例文案：等级 + 分数区间 */
export const RISK_LEVEL_RANGES: Record<RiskLevel, string> = {
  高风险: '≥75',
  较高风险: '60–75',
  中风险: '45–60',
  低风险: '<45',
}

export function isRiskLevel(value: unknown): value is RiskLevel {
  return typeof value === 'string' && value in RISK_LEVEL_COLORS
}

/**
 * 归一化风险等级。
 * @param score 规则分（0–100）
 * @param declared 接口/数据里声明的等级，合法时优先使用
 */
export function riskLevelOf(
  score: number | null | undefined,
  declared?: string | null,
): RiskLevel {
  if (isRiskLevel(declared)) return declared
  const value = typeof score === 'number' && Number.isFinite(score) ? score : 0
  if (value >= RISK_HIGH_MIN) return '高风险'
  if (value >= RISK_MEDIUM_HIGH_MIN) return '较高风险'
  if (value >= RISK_MEDIUM_MIN) return '中风险'
  return '低风险'
}

/** 颜色：等级优先，分数兜底 */
export function riskColorOf(
  score: number | null | undefined,
  declared?: string | null,
): string {
  return RISK_LEVEL_COLORS[riskLevelOf(score, declared)]
}