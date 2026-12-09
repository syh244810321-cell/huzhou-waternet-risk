import { http, request } from '@/utils/request'
import type { PermissionTreeNode } from '@/types/auth'

export interface RoleResponse {
  roleId: number
  roleCode: string
  roleName: string
  parentRoleId: number | null
  roleRemark: string | null
}

/** 角色列表 */
export function fetchRoleList() {
  return request<RoleResponse[]>(http.get('/api/roles'))
}

/** 角色已分配权限 ID 列表 */
export function fetchRolePermissionIds(roleId: number) {
  return request<number[]>(http.get(`/api/roles/${roleId}/permissions`))
}

/** 为角色分配权限 */
export function assignRolePermissions(roleId: number, permissionIds: number[]) {
  return request(http.put(`/api/roles/${roleId}/permissions`, { permissionIds }))
}

/** 权限树（全量） */
export function fetchPermissionTree() {
  return request<PermissionTreeNode[]>(http.get('/api/permissions'))
}
