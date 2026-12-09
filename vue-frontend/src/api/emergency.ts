import { http, request } from '@/utils/request'
import type { BurstSimulateRequest, BurstSimulateResponse } from '@/types/emergency'

/** 爆管关阀 / 停水范围推演 */
export function simulateBurst(requestBody: BurstSimulateRequest) {
  return request<BurstSimulateResponse>(http.post('/api/emergency/simulate', requestBody))
}
