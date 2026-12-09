import { http, request } from '@/utils/request'
import type { PageResult } from '@/types/api'

export interface GlobalPressureResponse {
  globalUpper: number
  globalLower: number
  fluctuateTol: number
  globalFlowUpper: number
  globalFlowLower: number
  flowFluctuateTol: number
}

export interface ZonePressureResponse {
  zoneId: number
  zoneName: string
  zoneUpper: number
  zoneLower: number
  zoneStatus: boolean
}

export interface ZonePressurePageQuery {
  page?: number
  size?: number
  zoneName?: string
}

export interface DevicePressureResponse {
  bh: string
  deviceUpper: number
  deviceLower: number
  deviceFlowUpper: number
  deviceFlowLower: number
  deviceStatus: boolean
}

export interface DevicePressureUpdateRequest {
  deviceUpper: number
  deviceLower: number
  /** 流量上下限，缺省时不修改该管段的流量阈值 */
  deviceFlowUpper?: number
  deviceFlowLower?: number
}

/** 查询全局压力参数 */
export function fetchGlobalPressure() {
  return request<GlobalPressureResponse>(http.get('/api/pressure/global'))
}

/** 分页查询分区压力参数 */
export function fetchZonePressurePage(params: ZonePressurePageQuery) {
  return request<PageResult<ZonePressureResponse>>(http.get('/api/pressure/zone/list', { params }))
}

/** 修改全局压力参数 */
export function updateGlobalPressure(data: Partial<GlobalPressureResponse>) {
  return request<GlobalPressureResponse>(http.put('/api/pressure/global', data))
}

/** 修改分区压力参数 */
export function updateZonePressure(zoneId: number, data: { zoneUpper?: number; zoneLower?: number }) {
  return request<ZonePressureResponse>(http.put(`/api/pressure/zone/${zoneId}`, data))
}

/** 切换分区启用状态 */
export function updateZonePressureStatus(zoneId: number, status: boolean) {
  return request<ZonePressureResponse>(http.put(`/api/pressure/status/${zoneId}`, null, { params: { status } }))
}

/** 重置全局参数 */
export function resetGlobalPressure() {
  return request<GlobalPressureResponse>(http.put('/api/pressure/reset/global'))
}

/** 重置分区参数 */
export function resetZonePressure(zoneId: number) {
  return request<ZonePressureResponse>(http.put(`/api/pressure/reset/${zoneId}`))
}

/**
 * 查询所有单独调控过阈值的管段（设备台账）。
 * 未单独调控的管段不在返回列表中，页面上按统一阈值展示。
 */
export function fetchDevicePressureList() {
  return request<DevicePressureResponse[]>(http.get('/api/pressure/device/list'))
}

/** 单独调控指定管段的预警上下限 */
export function updateDevicePressure(bh: string, data: DevicePressureUpdateRequest) {
  return request<DevicePressureResponse>(http.put(`/api/pressure/device/${encodeURIComponent(bh)}`, data))
}

/** 切换管段独立阈值启用状态（停用后沿用统一阈值） */
export function updateDevicePressureStatus(bh: string, status: boolean) {
  return request<DevicePressureResponse>(
    http.put(`/api/pressure/device/status/${encodeURIComponent(bh)}`, null, { params: { status } }),
  )
}

/** 取消管段独立阈值，恢复沿用统一阈值 */
export function resetDevicePressure(bh: string) {
  return request<DevicePressureResponse>(http.put(`/api/pressure/device/reset/${encodeURIComponent(bh)}`))
}

/** 取消全部管段的独立阈值，统一恢复沿用统一阈值（返回被取消的管段数） */
export function resetAllDevicePressure() {
  return request<number>(http.put('/api/pressure/device/reset'))
}
