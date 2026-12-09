import type { DeviceReading } from '@/types/zmq'

export interface GisPipeSegment {
  pipeId: string
  zoneId: number
  fromNode: string
  toNode: string
  diameterMm?: number
  fromLng: number
  fromLat: number
  toLng: number
  toLat: number
  /** 管段长度（米），来自 PostGIS ST_Length(pipe_geom::geography)；无几何时为 null */
  lengthM: number | null
  avgFlow: number | null
  avgPress: number | null
}

/** 声学落点前端演示参数：两台噪声记录仪 + 连线上的插值比例（0~1） */
export interface AcousticDemoPoint {
  zoneId: number
  sensorA: string
  sensorB: string
  ratio: number
}

/** 噪声仪超阈值异常指示：坐标重心 + 指示范围，不是漏点定位 */
export interface LeakPoint {
  leakId: string
  zoneId: number
  zoneName: string
  lng: number
  lat: number
  errorRadiusM: number
  confidence: number
  peakNoiseDb: number | null
  pipeSegment: string
  evidence: string
  locatedAt: string
}

/**
 * AI 疑似漏损管段：算法 Top-K 定位结果，随未结抢修工单上图。
 *
 * 与 LeakPoint 的区别：LeakPoint 是噪声仪读数异常时按坐标重心取的一个指示点，
 * AiLeakPipe 是 DMA 平衡 + 压力残差拓扑匹配排出来的「哪几段管子」，
 * 且每条都能回溯到一张真实工单（orderId）。
 */
export interface AiLeakPipe {
  pipeNo: string
  orderId: string | null
  zoneId: number | null
  /** 本工单内的相对候选得分 0~1，第一名恒为 1 */
  score: number
  /** 工单整体置信度 0~1 */
  confidence: number | null
  eventType: string | null
  eventTypeName: string | null
  leakLevel: number | null
  evidence: string | null
  fromNode: string | null
  toNode: string | null
  rank: number
  fromLng: number | null
  fromLat: number | null
  toLng: number | null
  toLat: number | null
  detectedAt: string | null
}

/**
 * 漏损管段候选（压力模型法）：回答「漏可能在哪条管段」。
 *
 * 这不是定位。管长 120~216 m，同管段命中率约 95%（演示数据，只反映与演示模型的一致性）。
 */
export interface GisOverviewResponse {
  pipeSegments: GisPipeSegment[]
  deviceReadings: DeviceReading[]
  /** 噪声仪超阈值异常指示（坐标重心），不是漏点定位 */
  leakPoints: LeakPoint[]
  aiLeakPipes: AiLeakPipe[]
}

export interface GisLayerOptions {
  showPressure: boolean
  showFlow: boolean
  showHeatmap: boolean
  showLeakPoints: boolean
  showAiLeakPipes: boolean
  showEmergency: boolean
}
