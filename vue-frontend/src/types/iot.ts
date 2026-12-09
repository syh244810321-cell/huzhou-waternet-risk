/** IoT 接入模块相关类型 */

export interface IotTimeseriesPoint {
  collectTime: string
  flowValue: number | null
  pressValue: number | null
}

export interface IotTimeseriesResponse {
  deviceId: string
  deviceName: string
  zoneId?: number
  zoneName?: string
  points: IotTimeseriesPoint[]
}

export interface IotStatusResponse {
  enabled: boolean
  mqtt: {
    enabled: boolean
    connected: boolean
    brokerUrl: string
    messageCount: number
  }
  modbus: {
    enabled: boolean
    host: string
    port: number
    pollCount: number
  }
  ingestCountBySource: Record<string, number>
  lastIngestTime: string | null
}
