import { http, request } from '@/utils/request'
import type { UserInfoResponse } from '@/types/auth'

export interface UserCreateRequest {
  username: string
  password: string
  roleId: number
  phone?: string
}

export interface UserUpdateRequest {
  phone?: string
  userStatus?: boolean
}

export interface ResetPasswordRequest {
  newPassword: string
}

export interface AssignRoleRequest {
  roleId: number
}

/** 用户列表 */
export function fetchUserList() {
  return request<UserInfoResponse[]>(http.get('/api/users'))
}

/** 创建用户 */
export function createUser(data: UserCreateRequest) {
  return request<UserInfoResponse>(http.post('/api/users', data))
}

/** 更新用户 */
export function updateUser(id: number, data: UserUpdateRequest) {
  return request<UserInfoResponse>(http.put(`/api/users/${id}`, data))
}

/** 删除用户 */
export function deleteUser(id: number) {
  return request(http.delete(`/api/users/${id}`))
}

/** 重置密码 */
export function resetUserPassword(id: number, data: ResetPasswordRequest) {
  return request(http.post(`/api/users/${id}/reset-password`, data))
}

/** 分配角色 */
export function assignUserRole(id: number, data: AssignRoleRequest) {
  return request(http.put(`/api/users/${id}/role`, data))
}
