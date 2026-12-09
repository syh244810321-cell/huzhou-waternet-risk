import { http, request } from '@/utils/request'
import type { PageResult } from '@/types/api'
import type {
  DeviceCreateRequest,
  DevicePageQuery,
  DeviceResponse,
  DeviceStatisticsResponse,
  DeviceUpdateRequest,
} from '@/types/device'

/** 设备分页查询 */
export function fetchDevicePage(params: DevicePageQuery) {
  return request<PageResult<DeviceResponse>>(http.get('/api/device/page', { params }))
}

/** 设备全量列表（GIS 标注用） */
export function fetchDeviceList(params?: Partial<DevicePageQuery>) {
  return request<DeviceResponse[]>(http.get('/api/device/list', { params }))
}

/** 设备数量统计 */
export function fetchDeviceStatistics() {
  return request<DeviceStatisticsResponse>(http.get('/api/device/statistics'))
}

/** 设备详情 */
export function fetchDeviceDetail(deviceId: string) {
  return request<DeviceResponse>(http.get(`/api/device/${deviceId}`))
}

/** 新增设备 */
export function createDevice(data: DeviceCreateRequest) {
  return request<DeviceResponse>(http.post('/api/device', data))
}

/** 更新设备 */
export function updateDevice(deviceId: string, data: DeviceUpdateRequest) {
  return request<DeviceResponse>(http.put(`/api/device/${deviceId}`, data))
}

/** 删除设备 */
export function deleteDevice(deviceId: string) {
  return request(http.delete(`/api/device/${deviceId}`))
}

/** 批量删除设备 */
export function batchDeleteDevices(deviceIds: string[]) {
  return request(http.delete('/api/device/batch', { data: { deviceIds } }))
}

/** 更新设备在线状态 */
export function updateDeviceStatus(deviceId: string, deviceStatus: boolean) {
  return request(http.put(`/api/device/status/${deviceId}`, { deviceStatus }))
}

/** MQTT 标识唯一性校验 */
export function checkMqttClientid(mqttClientid: string, excludeDeviceId?: string) {
  return request<{ available: boolean }>(
    http.get('/api/device/check-mqtt', { params: { mqttClientid, excludeDeviceId } }),
  )
}
