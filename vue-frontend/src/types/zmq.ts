/** ZeroMQ 实时看板相关类型 */

/** 数据来源：1=MQTT 2=Modbus TCP 3=窗口聚合（Python 从数据库聚合） */
export const DATA_SOURCE = {
  MQTT: 1,
  MODBUS: 2,
  AGG: 3,
} as const

export interface DashboardSnapshotResponse {
  deviceReadings: DeviceReading[]
  recentAlarms: AlarmEvent[]
}

export interface DeviceReading {
  deviceId: string
  deviceName?: string | null
  zoneId: number
  deviceType: number
  avgFlow: number | null
  avgPress: number | null
  noiseFreq?: number | null
  noiseDb?: number | null
  dataSource?: number | null
  isAbnormal: boolean
  abnormalType: string | null
  collectTime: string
  receivedAt: string
  /**
   * 读数是否已过期（collectTime 距今超过后端 waternet.realtime.reading-ttl-seconds）。
   *
   * 后端 readingCache 没有过期清理，采集一停读数会永远冻结在最后值。
   * 界面上**必须**把它显示成"离线"而不是继续显示冻结的数值 ——
   * 否则看起来像系统还在正常工作。
   */
  stale?: boolean
}

export interface AlarmEvent {
  eventType: string
  msgId: string
  deviceId: string
  deviceName?: string | null
  zoneId: number
  leakLevel: number | null
  leakLocation?: string | null
  alarmReason?: string | null
  title: string
  description: string
  eventTime: string
  receivedAt: string
  orderCreated: boolean
  /** Python 算法事件类型：GRADUAL / BURST / UNKNOWN */
  algorithmEventType?: string | null
  /** Python 算法置信度 0~1 */
  confidence?: number | null
  /** 证据来源 */
  evidenceType?: string | null
  /** 算法输出的候选管段 Top-K */
  candidatePipes?: CandidatePipe[] | null
  /** 建议处置措施 */
  suggestAction?: string | null
  /** 算法版本 */
  modelVersion?: string | null
}

export interface CandidatePipe {
  pipeId?: string | null
  fromNode?: string | null
  toNode?: string | null
  score?: number | null
  evidence?: string | null
}

export interface ZeroMqStatusResponse {
  enabled: boolean
  connected: boolean
  connectAddress: string
  subscribedTopics: string[]
  listenerThreadAlive: boolean
  lastMessageTime: string | null
  messageCountByTopic: Record<string, number>
  lastError: string | null
  startedAt: string
}
