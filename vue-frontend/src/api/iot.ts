import { http, request } from '@/utils/request'
import type { IotStatusResponse, IotTimeseriesResponse } from '@/types/iot'

export function fetchIotTimeseries(deviceId: string, minutes = 10) {
  return request<IotTimeseriesResponse>(
    http.get('/api/iot/timeseries', { params: { deviceId, minutes } }),
  )
}

export function fetchIotChartDevices() {
  return request<IotTimeseriesResponse[]>(http.get('/api/iot/chart-devices'))
}

export function fetchIotStatus() {
  return request<IotStatusResponse>(http.get('/api/iot/status'))
}
