import { http, request } from '@/utils/request'

export interface LoginLogResponse {
  logId: number
  userId: number | null
  userName: string
  loginIp: string
  loginTime: string
  success: boolean
  failReason: string | null
}

/** 最近登录日志 */
export function fetchLoginLogs(limit = 50) {
  return request<LoginLogResponse[]>(http.get('/api/login-logs', { params: { limit } }))
}
