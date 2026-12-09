import { http, request } from '@/utils/request'
import type { ChangePasswordRequest, LoginRequest, LoginResponse, UserInfoResponse } from '@/types/auth'

/** 用户登录 */
export function login(data: LoginRequest) {
  return request<LoginResponse>(http.post('/api/auth/login', data))
}

/** 获取当前登录用户信息（含权限树） */
export function fetchCurrentUser() {
  return request<UserInfoResponse>(http.get('/api/auth/me'))
}

/** 退出当前会话 */
export function logout() {
  return request(http.post('/api/auth/logout'))
}

/** 修改密码 */
export function changePassword(data: ChangePasswordRequest) {
  return request(http.post('/api/auth/change-password', data))
}

export type { LoginResponse }
