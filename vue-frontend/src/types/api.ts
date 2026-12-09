/**
 * 与后端 {@link com.waternet.backend.common.ApiResponse} 对齐的统一响应体。
 */
export interface ApiResponse<T = unknown> {
  code: number
  message: string
  data: T
}

/**
 * 与后端 {@link com.waternet.backend.common.PageResult} 对齐的分页结构。
 */
export interface PageResult<T> {
  records: T[]
  total: number
  page: number
  size: number
}

/** 业务成功码，与 ErrorCode.SUCCESS 一致 */
export const API_SUCCESS_CODE = 0

/**
 * 令牌无效码，与后端 `ErrorCode.TOKEN_INVALID` 一致。
 *
 * ⚠️ 后端 `GlobalExceptionHandler` 对 `BusinessException` 标了 `@ResponseStatus(HttpStatus.OK)`，
 * 所以这个错误是以 **HTTP 200 + code=1005** 返回的，不能只看 HTTP 状态码。
 * 常见触发：账号在其他设备登录（单设备登录顶掉了旧会话）后再用旧刷新令牌续期。
 */
export const API_TOKEN_INVALID_CODE = 1005
