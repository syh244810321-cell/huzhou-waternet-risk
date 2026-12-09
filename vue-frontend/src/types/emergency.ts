/** 爆管管段输入 */
export interface BurstPipeInput {
  fromNode: string
  toNode: string
  diameterMm?: number
  priority?: number
}

/** 应急推演请求 */
export interface BurstSimulateRequest {
  zoneId?: number
  burstPipes: BurstPipeInput[]
  manualValveIds?: number[]
  scenarioNote?: string
}

/** 受影响管段 */
export interface AffectedPipeSegment {
  pipeId: string
  fromNode: string
  toNode: string
  zoneId: number
  status: 'BURST' | 'OUTAGE' | 'ISOLATED'
  diameterMm?: number
}

/** 受影响设备 */
export interface AffectedDevice {
  deviceId: string
  deviceName: string
  zoneId: number
  status: 'DAMAGED' | 'OUTAGE' | 'ISOLATED'
}

/** 停水范围 */
export interface OutageScope {
  zoneId: number
  zoneName: string
  outageNodeIds: string[]
}

/** 应急行动建议 */
export interface EmergencyAction {
  actionType: string
  title: string
  detail: string
  priority: number
}

/** 停水通知范围 */
export interface OutageNotify {
  zoneId: number
  zoneName: string
  affectedArea: string
  affectedDevices: string[]
  notifyMessage: string
  priority: number
}

/** 应急推演响应 */
export interface BurstSimulateResponse {
  burstCount: number
  valveCloseCount: number
  affectedPipeCount: number
  affectedDeviceCount: number
  servedDeviceCount: number
  unservedDeviceCount: number
  closedValveIds: number[]
  closedValveLabels: string[]
  affectedSegments: AffectedPipeSegment[]
  affectedDevices: AffectedDevice[]
  outageScopes: OutageScope[]
  actionPlan: EmergencyAction[]
  outageNotifications: OutageNotify[]
  remark: string
}

/** 当前爆管应急态势 */
export interface EmergencyActiveState {
  active: boolean
  triggerSource?: string
  triggerDeviceId?: string
  triggerDeviceName?: string
  abnormalType?: string
  detectedAt?: string
  simulation?: BurstSimulateResponse
}
