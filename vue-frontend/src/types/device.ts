/** 管网设备相关类型 */

export interface DeviceResponse {
  deviceId: string
  deviceName: string
  deviceType: number
  deviceTypeName: string
  zoneId: number
  zoneName: string
  installTime: string | null
  deviceStatus: boolean
  mqttClientid: string
  deviceUse: number
  deviceUseName: string
}

export interface DeviceStatisticsResponse {
  total: number
  /** 已启用设备数（配置开关，采集断了也还是满的） */
  online: number
  /** 已停用设备数 = total − online */
  offline: number
  /**
   * 上报中设备数：最近有**新鲜读数**的设备。
   *
   * 与 `online` 的区别：采集一停这个数会掉到 0，而 `online` 不会。
   * 大屏的"在线率"要看这个，否则数据全停了还显示 100% 在线。
   */
  reporting?: number
}

export interface DevicePageQuery {
  page?: number
  size?: number
  zoneId?: number
  deviceType?: number
  deviceStatus?: boolean
  mqttClientid?: string
}

export interface DeviceCreateRequest {
  deviceType: number
  zoneId: number
  deviceName: string
  mqttClientid: string
  installTime?: string
  deviceUse?: number
}

export interface DeviceUpdateRequest {
  deviceType?: number
  zoneId?: number
  deviceName?: string
  mqttClientid?: string
  installTime?: string
  deviceUse?: number
}

/** 设备类型枚举，与后端 DeviceType 对齐 */
export const DEVICE_TYPES = [
  { value: 1, label: '压力计' },
  { value: 2, label: '噪声记录仪' },
  { value: 3, label: '电动阀门' },
  { value: 4, label: '电磁流量计' },
] as const

/** 设备用途枚举，与后端 DeviceUse 对齐 */
export const DEVICE_USES = [
  { value: 0, label: '通用/未分类' },
  { value: 1, label: '分区进水监测' },
  { value: 2, label: '用水终端计量' },
] as const
