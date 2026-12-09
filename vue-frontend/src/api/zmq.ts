import { http, request } from '@/utils/request'
import type { DashboardSnapshotResponse, ZeroMqStatusResponse } from '@/types/zmq'

/** ZeroMQ 连接状态 */
export function fetchZmqStatus() {
  return request<ZeroMqStatusResponse>(http.get('/api/zmq/status'))
}

/** 实时看板快照（HTTP 轮询兜底） */
export function fetchDashboardSnapshot() {
  return request<DashboardSnapshotResponse>(http.get('/api/zmq/dashboard'))
}
