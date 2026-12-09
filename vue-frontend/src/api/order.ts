import { http, request } from '@/utils/request'
import type { PageResult } from '@/types/api'
import type {
  RepairAdviceResponse,
  RepairOrderAssignRequest,
  RepairOrderPageQuery,
  RepairOrderResponse,
  RepairOrderPhotoResponse,
  RepairOrderPhotoStage,
  RepairOrderStatisticsResponse,
  RepairOrderStatusUpdateRequest,
} from '@/types/order'

/** 工单分页查询 */
export function fetchOrderPage(params: RepairOrderPageQuery) {
  return request<PageResult<RepairOrderResponse>>(http.get('/api/order/page', { params }))
}

/** 工单详情 */
export function fetchOrderDetail(orderId: string) {
  return request<RepairOrderResponse>(http.get(`/api/order/${orderId}`))
}

/** 工单数量统计 */
export function fetchOrderStatistics() {
  return request<RepairOrderStatisticsResponse>(http.get('/api/order/statistics'))
}

/** 按设备查询关联工单 */
export function fetchOrdersByDevice(deviceId: string) {
  return request<RepairOrderResponse[]>(http.get(`/api/order/device/${deviceId}`))
}

/** 指派抢修处理人 */
export function assignOrder(orderId: string, data: RepairOrderAssignRequest) {
  return request<RepairOrderResponse>(http.put(`/api/order/${orderId}/assign`, data))
}

/** 更新工单状态（如标记完成） */
export function updateOrderStatus(orderId: string, data: RepairOrderStatusUpdateRequest) {
  return request<RepairOrderResponse>(http.put(`/api/order/${orderId}/status`, data))
}

/** 查询工单现场照片元数据 */
export function fetchOrderPhotos(orderId: string) {
  return request<RepairOrderPhotoResponse[]>(http.get(`/api/order/${orderId}/photos`))
}

/** 上传到场照或完工照 */
export function uploadOrderPhoto(
  orderId: string,
  stage: RepairOrderPhotoStage,
  file: File,
  location?: { latitude?: number; longitude?: number; accuracy?: number },
) {
  const formData = new FormData()
  formData.append('file', file)
  formData.append('stage', stage)
  formData.append('capturedAt', new Date().toISOString())
  if (location?.latitude != null) formData.append('latitude', String(location.latitude))
  if (location?.longitude != null) formData.append('longitude', String(location.longitude))
  if (location?.accuracy != null) formData.append('accuracy', String(location.accuracy))
  return request<RepairOrderPhotoResponse>(
    http.post(`/api/order/${orderId}/photos`, formData, {
      timeout: 60000,
    }),
  )
}

/** 删除未完成工单上的现场照片 */
export function deleteOrderPhoto(orderId: string, photoId: string) {
  return request<void>(http.delete(`/api/order/${orderId}/photos/${photoId}`))
}

/** 读取受保护的图片内容；不能使用公开静态 URL，避免绕过 JWT */
export function fetchOrderPhotoContent(orderId: string, photoId: string) {
  return http.get(`/api/order/${orderId}/photos/${photoId}/content`, { responseType: 'blob' })
}

/**
 * 维修建议：基于候选管段第一段（P1）的四维评分，生成多因素机理 / 动作 / 组合风险建议。
 * 失败时返回降级默认建议（available=false，level=中风险）。
 */
export function fetchOrderAdvice(orderId: string) {
  return request<RepairAdviceResponse>(http.get(`/api/order/${orderId}/advice`))
}

/**
 * 一键导入 2024 历史工单：把 risk_burst_event 表里的爆管记录回填为 repair_order 已完成工单。
 * 返回结构：{ totalBursts, existingHistoryOrders, toInsert, inserted, status, dryRun }
 */
export function backfillHistoryOrders(dryRun = false) {
  return request<{
    dryRun: boolean
    totalBursts: number
    existingHistoryOrders: number
    toInsert: number
    inserted: number
    totalHistoryOrders?: number
    status: string
  }>(http.post(`/api/order/admin/backfill-history${dryRun ? '?dryRun=true' : ''}`))
}

/** 回滚历史回填产生的工单（仅清掉 model_version = history-backfill-2024 的记录）。 */
export function rollbackBackfilledOrders() {
  return request<{ deleted: number; status: string }>(http.delete('/api/order/admin/backfill-history'))
}
