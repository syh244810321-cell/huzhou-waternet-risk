/**
 * 认证与 RBAC 相关类型，字段命名与 Java DTO 保持一致（camelCase）。
 */

export interface TokenResponse {
  accessToken: string
  refreshToken: string
  accessExpiresIn: number
  refreshExpiresIn: number
}

export interface PermissionTreeNode {
  id: number
  code: string
  name: string
  type: number
  routePath: string | null
  apiPath: string | null
  children: PermissionTreeNode[]
}

export interface UserInfoResponse {
  userId: number
  username: string
  roleId: number
  roleName: string
  phone: string | null
  userStatus: boolean
  mustChangePwd: boolean
  pendingRole: number | null
  createTime: string
  permissions: string[]
  menus: PermissionTreeNode[]
}

export interface LoginResponse {
  token: TokenResponse
  user: UserInfoResponse
  mustChangePassword: boolean
}

export interface LoginRequest {
  username: string
  password: string
}

export interface ChangePasswordRequest {
  oldPassword: string
  newPassword: string
}
