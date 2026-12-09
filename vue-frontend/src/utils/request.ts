import axios, { type AxiosError, type InternalAxiosRequestConfig } from 'axios'
import { ElMessage } from 'element-plus'
import { API_SUCCESS_CODE, API_TOKEN_INVALID_CODE, type ApiResponse } from '@/types/api'
import { LS_ACCESS_TOKEN, LS_REFRESH_TOKEN } from '@/constants/storage'

const BASE_URL = import.meta.env.VITE_API_BASE_URL ?? ''

/** 全局 Axios 实例，统一处理鉴权头与令牌刷新 */
export const http = axios.create({
  baseURL: BASE_URL,
  timeout: 30000,
})

/** 刷新接口"明确拒绝"（HTTP 200 但业务码非 0）时抛出，用于与网络错误区分 */
class RefreshRejectedError extends Error {}

/** 是否正在刷新令牌，避免并发刷新 */
let refreshing = false
/** 刷新期间挂起的请求队列；回调收到 null 表示刷新失败，需要一并拒绝 */
let pendingQueue: Array<(token: string | null) => void> = []

function getAccessToken(): string | null {
  return localStorage.getItem(LS_ACCESS_TOKEN)
}

function getRefreshToken(): string | null {
  return localStorage.getItem(LS_REFRESH_TOKEN)
}

/** 取 JWT 的 exp（秒）；解析失败返回 0，视作"最旧" */
function tokenExp(token: string | null | undefined): number {
  if (!token) return 0
  try {
    const payload = JSON.parse(atob(token.split('.')[1] ?? ''))
    return typeof payload?.exp === 'number' ? payload.exp : 0
  } catch {
    return 0
  }
}

function setTokens(access: string, refresh?: string) {
  localStorage.setItem(LS_ACCESS_TOKEN, access)
  if (refresh) {
    localStorage.setItem(LS_REFRESH_TOKEN, refresh)
  }
}

/**
 * 吸收后端通过响应头下发的新 Access Token（活跃续期）。
 *
 * 只在"确实更新"时才写入：后端在剩余有效期 ≤30 分钟时会轮换会话的 access_jti，
 * 并发请求中**先发出、后返回**的旧响应可能带着已被轮换掉的令牌，
 * 无脑覆盖会把刚拿到的新令牌冲掉 → 下一次请求 401。
 */
function absorbNewToken(candidate: string) {
  const current = getAccessToken()
  if (current && tokenExp(candidate) <= tokenExp(current)) return
  setTokens(candidate)
}

function clearTokens() {
  localStorage.removeItem(LS_ACCESS_TOKEN)
  localStorage.removeItem(LS_REFRESH_TOKEN)
}

/** 供登出时调用 */
export function clearAuthStorage() {
  clearTokens()
  localStorage.removeItem('waternet_user_info')
}

/**
 * 失败是否属于"登录态已失效"（应当清空令牌并跳登录页）。
 *
 * 网络错误、超时、5xx 都**不算** —— 那些情况下必须保留令牌，让用户重试即可；
 * 把它们当成未登录，就会出现"后端重启一下，页面就莫名其妙退出登录"。
 */
export function isAuthFailure(err: unknown): boolean {
  const e = err as {
    response?: { status?: number; data?: { code?: number } }
    code?: number
  }
  const status = e?.response?.status
  if (status === 401 || status === 403) return true
  const bizCode = e?.response?.data?.code ?? e?.code
  return bizCode === API_TOKEN_INVALID_CODE
}

http.interceptors.request.use((config: InternalAxiosRequestConfig) => {
  // 重试请求已经在拦截器里显式设过 Authorization，不要用 localStorage 里的旧值覆盖它
  if (!config.headers.Authorization) {
    const token = getAccessToken()
    if (token) {
      config.headers.Authorization = `Bearer ${token}`
    }
  }
  return config
})

http.interceptors.response.use(
  (response) => {
    // 后端可能在响应头中下发新 Access Token
    const newToken = response.headers['x-new-access-token'] as string | undefined
    if (newToken) {
      absorbNewToken(newToken)
    }

    const body = response.data as ApiResponse
    if (body && typeof body.code === 'number' && body.code !== API_SUCCESS_CODE) {
      // 令牌无效：多为账号已在其他端登录（后端单设备登录会顶掉旧会话）。
      // 直接按登出处理，避免页面反复弹错却停在半登录状态。
      if (body.code === API_TOKEN_INVALID_CODE) {
        forceLogout('kicked')
        return Promise.reject(body)
      }
      ElMessage.error(body.message || '请求失败')
      return Promise.reject(body)
    }
    return response
  },
  async (error: AxiosError<ApiResponse>) => {
    const status = error.response?.status
    const original = error.config

    // 401 时尝试用 Refresh Token 续期
    if (status === 401 && original && !original.headers['X-Retry']) {
      const refreshToken = getRefreshToken()
      if (!refreshToken) {
        forceLogout('expired')
        return Promise.reject(error)
      }

      if (refreshing) {
        return new Promise((resolve, reject) => {
          pendingQueue.push((token: string | null) => {
            if (!token) {
              reject(error)
              return
            }
            original.headers.Authorization = `Bearer ${token}`
            original.headers['X-Retry'] = '1'
            resolve(http(original))
          })
        })
      }

      refreshing = true
      let refreshed = ''
      try {
        const { data } = await axios.post<
          ApiResponse<{ accessToken: string; refreshToken: string }>
        >(`${BASE_URL}/api/auth/refresh`, { refreshToken })

        // ⚠️ 必须自己判业务码：后端 GlobalExceptionHandler 对 BusinessException 标了
        //    @ResponseStatus(HttpStatus.OK)，所以"刷新失败"返回的是 HTTP 200 + code≠0，
        //    axios 不会抛错；若直接取 data.data 会得到 undefined 并抛出 TypeError，
        //    进而被下面的 catch 吞掉 —— 那正是"被顶号后静默退出登录"的由来。
        if (data?.code !== API_SUCCESS_CODE || !data?.data?.accessToken) {
          throw new RefreshRejectedError(data?.message || '刷新令牌被拒绝')
        }
        refreshed = data.data.accessToken
        setTokens(data.data.accessToken, data.data.refreshToken)
      } catch (err) {
        pendingQueue.forEach((cb) => cb(null))
        pendingQueue = []
        // 分两类失败，别再一律当成"未登录"：
        // ① 令牌/会话真的失效（含被顶号）→ 只能重新登录
        // ② 网络错误 / 超时 / 后端重启中     → 保留令牌，提示重试
        if (err instanceof RefreshRejectedError || isAuthFailure(err)) {
          forceLogout('kicked')
        } else {
          ElMessage.error('网络异常，登录状态已保留，请稍后重试')
        }
        return Promise.reject(error)
      } finally {
        refreshing = false
      }

      pendingQueue.forEach((cb) => cb(refreshed))
      pendingQueue = []
      original.headers.Authorization = `Bearer ${refreshed}`
      original.headers['X-Retry'] = '1'
      return http(original)
    }

    const msg = error.response?.data?.message ?? error.message ?? '网络异常'
    if (status !== 401) {
      ElMessage.error(msg)
    }
    return Promise.reject(error)
  },
)

/** 清空本地令牌并跳登录页；reason 带在 query 上，登录页据此给出明确提示 */
function forceLogout(reason: 'kicked' | 'expired') {
  clearAuthStorage()
  redirectToLogin(reason)
}

function redirectToLogin(reason?: string) {
  if (window.location.pathname.startsWith('/login')) return
  window.location.href = reason ? `/login?reason=${reason}` : '/login'
}

/** 解包统一响应体的 data 字段 */
export async function request<T>(promise: Promise<{ data: ApiResponse<T> }>): Promise<T> {
  const { data } = await promise
  return data.data as T
}

export { setTokens, getAccessToken, getRefreshToken }
