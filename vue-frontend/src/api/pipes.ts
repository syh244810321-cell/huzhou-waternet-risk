/**
 * 管道基本信息表 API 客户端（管理员视角）。
 * 后端 → Java auth-service (8081) /api/pipes/properties/*
 *
 * 走全局 axios 实例（@/utils/request）以：
 *  - 自动注入 Bearer 头并处理 401 刷新
 *  - 走 Vite 代理（开发环境）/ 同源（生产），避开 CORS
 *  - 自动解包 ApiResponse.code === 0 的 data 字段
 */
import { http, request } from '@/utils/request'

const PREFIX = '/api/pipes/properties'

export type ColumnType = 'string' | 'number' | 'date'

export interface ColumnDef {
  key: string
  label: string
  type: ColumnType
  filterable: boolean
}

export interface ColumnGroup {
  group: 'basic' | 'hydraulic' | 'operation' | 'environment'
  groupLabel: string
  columns: ColumnDef[]
}

export interface PipePropertyColumns {
  groups: ColumnGroup[]
}

export interface FilterValue {
  value: string
  count: number
}

export interface PipePropertyFilters {
  values: Record<string, FilterValue[]>
}

export interface PipePropertyRow {
  id: number | null
  bh: string
  szdls: string | null
  fields: Record<string, unknown>
}

export interface PageParams {
  keyword?: string
  /** 多维筛选：字段 key -> 选中值列表 */
  filters?: Record<string, string[]>
  page?: number
  size?: number
}

export interface PageResult<T> {
  total: number
  page: number
  size: number
  records: T[]
}

/**
 * 把 PageParams 序列化成 URLSearchParams。
 *
 * 后端期望 `filters=KEY:v1,v2`（单字符串，逗号分隔）；axios 默认会把数组
 * 展开成 `filters=A&filters=B`，所以这里手动拼接，保证多个 filter 字段
 * 都作为独立的 `filters=` 参数发出。
 */
function buildPageSearch(params: PageParams): URLSearchParams {
  const sp = new URLSearchParams()
  if (params.keyword) sp.append('keyword', params.keyword)
  if (params.page !== undefined) sp.append('page', String(params.page))
  if (params.size !== undefined) sp.append('size', String(params.size))
  for (const [k, vs] of Object.entries(params.filters ?? {})) {
    if (!vs || vs.length === 0) continue
    sp.append('filters', `${k}:${vs.join(',')}`)
  }
  return sp
}

export async function getColumns(): Promise<PipePropertyColumns> {
  return request<PipePropertyColumns>(http.get(`${PREFIX}/columns`))
}

export async function getFilters(): Promise<PipePropertyFilters> {
  return request<PipePropertyFilters>(http.get(`${PREFIX}/filters`))
}

export async function getPage(params: PageParams = {}): Promise<PageResult<PipePropertyRow>> {
  const sp = buildPageSearch(params)
  const qs = sp.toString()
  const url = qs ? `${PREFIX}/page?${qs}` : `${PREFIX}/page`
  return request<PageResult<PipePropertyRow>>(http.get(url))
}