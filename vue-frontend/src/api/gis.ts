/**
 * 读取管网 GeoJSON / shp，统一转换为 WGS84 经纬度。
 * - 新版 GeoJSON 由 `db/export_pipe_geojson.py` 从 `risk_pipe`（EPSG:4490）导出，
 *   文件头带 `crs_srid: 4490` 与 `geom_version`，坐标已是经纬度，不再做投影反算；
 * - 旧版（横轴墨卡托、无 crs_srid）与 shp/dbf 仍按 .prj 用 proj4 反算，保持兼容。
 */
import * as shapefile from 'shapefile'
import proj4 from 'proj4'
import { http, request } from '@/utils/request'
import type { GisOverviewResponse, LeakPoint } from '@/types/gis'
import type { EmergencyActiveState } from '@/types/emergency'

// 历史本地投影（旧 DemoPipes.shp / 未迁移的 GeoJSON）：
//   CGCS2000 / Transverse_Mercator, lat_0=30, lon_0=106.25, k=1, x_0=0, y_0=0
// 仅注册一次
proj4.defs(
  'CGCS2000_LOCAL_HECHUAN',
  '+proj=tmerc +lat_0=30 +lon_0=106.25 +k=1 +x_0=0 +y_0=0 +ellps=GRS80 +units=m +no_defs'
)

const FROM_PROJ = 'CGCS2000_LOCAL_HECHUAN'
const TO_PROJ = 'EPSG:4326'

export interface PipeProps {
  /** 业务编号 (DBF.BH) */
  bh: string
  /** 唯一 ID (DBF.ID) */
  id: number
  /** 管径 mm (DBF.GJ) */
  diameter: number
  /** 管龄 (DBF.PIPEAGE，年) */
  pipeAge: number
  /** 已用年限 (DBF.JSNF，年份或日期) */
  installYear: string
  /** 压力 MPa (DBF.PRESS) */
  pressure: number
  /** 流量 m³/h (DBF.FLOW) */
  flow: number
  /** 流速 m/s (DBF.VELOC) */
  velocity: number
  /** 运行状态 (DBF.OPSST，GBK 中文已 UTF-8 解码) */
  opsStatus: string
  /** 巡检频次 次/年 (DBF.INSPF) */
  inspectFreq: number
  /** 最近巡检 (DBF.LSTINSP) */
  lastInspect: string
  /** 道路名 (DBF.SZDL / SZDLS) */
  roadName: string
  /** 材料 (DBF.CL，英文) */
  material: string
  /** 接口 (DBF.JOINTT) */
  jointType: string
  /** 埋深 m（台账 BURDEP；旧数据源回退 DBF.GWLEV） */
  buryDepth: number
  /** 地质 (DBF.GEO) */
  geo: string
  /** 路况 (DBF.RDTYPE) */
  roadType: string
  /** 交通量 (DBF.TRAF) */
  traffic: string
  /** 周边建筑密度 (DBF.BLDENS) */
  bldDensity: string
  /** 历史事故次数 (DBF.ACCID) */
  accidentCount: number
  /** CO2 修复次数 (DBF.REPCO2) */
  repairCount: number
  /** 翻新年份 (DBF.RENYR) */
  renYear: number
  /** 规则分 0-100（新版库导出；旧数据源为 DBF.RISK） */
  risk: number
  /** 风险等级（四档，库导出时由后端 LevelRules 生成） */
  riskLevel?: string
  /** 导入时的原始风险分 DBF.RISK（仅展示/追溯，不参与着色） */
  originalRisk?: number
  /** 埋深是否缺失（true 表示 3D 按默认 -1.5 m 渲染） */
  depthEstimated?: boolean
  /** 路面类型（部分数据源提供） */
  surfaceType?: string
  /** 管材中文名（部分数据源提供） */
  materialCN?: string
  /** 接口/敷设方式（部分数据源提供） */
  installType?: string
  /** 周边环境（部分数据源提供） */
  surrounding?: string
  /** 权属单位（部分数据源提供） */
  owner?: string
}

export interface PipeFeature {
  type: 'Feature'
  properties: PipeProps
  geometry: { type: 'LineString'; coordinates: [number, number][] }
}

export interface PipeLoadResult {
  type: 'FeatureCollection'
  features: PipeFeature[]
  bbox: { lngMin: number; lngMax: number; latMin: number; latMax: number }
  total: number
  /** 几何版本（库导出文件头 geom_version；shp/旧文件为 null） */
  geomVersion: string | null
  /** 坐标参考系（库导出为 4490；shp/旧文件为 null，按本地投影反算） */
  crsSrid: number | null
}

function num(v: unknown, fallback = 0): number {
  const n = Number(v)
  return Number.isFinite(n) ? n : fallback
}
function str(v: unknown): string {
  if (v == null) return ''
  return String(v).trim()
}

/**
 * 把已被默认 cp1252 解码成乱码的字符串还原为原始 GBK 字符串。
 * DBF 中文字段是 GBK/GB2312 字节，但 shapefile 库默认按 cp1252 解码，
 * 导致中文显示为 mojibake。这里把字符按 charCode 当 latin1 字节回收，
 * 再用 TextDecoder('gbk') 重新解码。
 */
function fixGbk(v: unknown): string {
  const s = str(v)
  if (!s) return s
  // 如果字符串是合法 utf-8, 优先直接返回（数据源已经是 UTF-8 的情况）
  // 启发：如果全 ASCII 直接返回，无需二次解码
  let asciiOnly = true
  for (let i = 0; i < s.length; i++) {
    if (s.charCodeAt(i) > 0x7f) { asciiOnly = false; break }
  }
  if (asciiOnly) return s
  const bytes = new Uint8Array(s.length)
  for (let i = 0; i < s.length; i++) bytes[i] = s.charCodeAt(i) & 0xff
  try {
    return new TextDecoder('gbk', { fatal: false }).decode(bytes).trim()
  } catch {
    return s
  }
}

/**
 * 读取已经过 GBK→UTF-8 预处理的 GeoJSON（由 db/export_pipe_geojson.py 从库导出）。
 * 中文（SZDL 道路名 / OPSST 运行状态 / JOINTT 接口 / GEO 地质 / RDTYPE 路况 等）
 * 已经是 UTF-8，不需要再二次解码。
 * 库导出的文件头带 `crs_srid: 4490`，坐标已是经纬度；旧版文件（无该标记）
 * 仍是 CGCS2000_tmerc，需要做反向投影才能落到天地图（WGS84）。
 */
export async function loadPipesFromGeoJson(url: string): Promise<PipeLoadResult> {
  // 关键：vite dev 给 geojson 的 Content-Type 是 application/geo+json，浏览器 fetch().json()
  // 会按 Latin1 解码 UTF-8 字节 → 中文乱码。必须 raw arrayBuffer + TextDecoder('utf-8')。
  // 加 ?ts= 防止任何层级的 HTTP 缓存干扰。
  let text:string
  if(url.startsWith('/api/')) {const payload=await request<any>(http.get(url));text=JSON.stringify(payload)}
  else {const sep=url.includes('?')?'&':'?';const r=await fetch(url+sep+'ts='+Date.now(),{cache:'no-store'});if(!r.ok)throw new Error(`读取地图失败：${r.status}`);text=new TextDecoder('utf-8').decode(await r.arrayBuffer())}
  const fc = JSON.parse(text) as {
    type: 'FeatureCollection'
    crs_srid?: number
    geom_version?: string
    features?: { type: 'Feature'; geometry: { type: string; coordinates: unknown }; properties: Record<string, unknown> }[]
  }
  // 库导出的坐标已是 EPSG:4490 经纬度，跳过 proj4；旧文件继续按本地投影反算
  const alreadyLonLat = fc.crs_srid === 4490
  const features: PipeFeature[] = []
  let lngMin = Infinity, lngMax = -Infinity, latMin = Infinity, latMax = -Infinity
  let badCount = 0

  for (const f of fc.features ?? []) {
    if (f.type !== 'Feature') continue
    // 跳过 properties 为空的脏数据
    if (!f.properties || typeof f.properties !== 'object' || Object.keys(f.properties).length === 0) continue
    if (f.properties['bh'] == null && f.properties['BH'] == null && f.properties['id'] == null && f.properties['ID'] == null) continue
    const rawCoords = f.geometry.type === 'LineString'
      ? (f.geometry.coordinates as [number, number][])
      : f.geometry.type === 'MultiLineString'
        ? ((f.geometry.coordinates as [number, number][][]).flatMap(seg => seg))
        : []
    const newCoords: [number, number][] = []
    for (const [x, y] of rawCoords) {
      if (!Number.isFinite(x) || !Number.isFinite(y)) continue
      let lng: number, lat: number
      if (alreadyLonLat) {
        lng = x
        lat = y
        if (Math.abs(lng) > 180 || Math.abs(lat) > 90) {
          badCount++
          continue
        }
      } else {
        try {
          ;[lng, lat] = proj4(FROM_PROJ, TO_PROJ, [x, y])
        } catch {
          badCount++
          continue
        }
      }
      if (!Number.isFinite(lng) || !Number.isFinite(lat)) {
        badCount++
        continue
      }
      newCoords.push([lng, lat])
      if (lng < lngMin) lngMin = lng
      if (lng > lngMax) lngMax = lng
      if (lat < latMin) latMin = lat
      if (lat > latMax) latMax = lat
    }
    if (newCoords.length < 2) continue
    features.push({
      type: 'Feature',
      properties: mapProps(f.properties || {}),
      geometry: { type: 'LineString', coordinates: newCoords },
    })
  }

  if (badCount) console.warn(`[gis] 跳过 ${badCount} 个无效坐标点`)
  return {
    type: 'FeatureCollection',
    features,
    bbox: { lngMin, lngMax, latMin, latMax },
    total: features.length,
    geomVersion: typeof fc.geom_version === 'string' ? fc.geom_version : null,
    crsSrid: typeof fc.crs_srid === 'number' ? fc.crs_srid : null,
  }
}

/**
 * 通用字段归一化：输入可能是 DBF 原始大写键 (BH/GJ/LMX...)，
 * 可能是 build_geojson.py 已经转好的小写键 (bh/diameter/roadName...)，
 * 直接映射到 PipeProps（小写业务键）。缺失字段用默认值。
 *
 * @param gbk 中文字段是否需要做 GBK 还原。GeoJSON 里的中文已经是 UTF-8，
 *            再走一次 fixGbk 会把好数据二次解码成乱码，所以默认 false；
 *            只有浏览器直读原始 DBF（cp1252 mojibake）时才传 true。
 */
function mapProps(raw: Record<string, unknown>, gbk = false): PipeProps {
  const get = (k: string, lk: string): unknown =>
    raw[k] !== undefined ? raw[k] : raw[lk]
  const gn = (k: string, lk: string): number => num(get(k, lk))
  const gs = (k: string, lk: string): string => str(get(k, lk))
  const gg = (k: string, lk: string): string => (gbk ? fixGbk(get(k, lk)) : str(get(k, lk)))
  return {
    id: gn('ID', 'id'),
    bh: gs('BH', 'bh'),
    diameter: gn('GJ', 'diameter'),
    pipeAge: gn('PIPEAGE', 'pipeAge'),
    installYear: gs('JSNF', 'installYear'),
    pressure: gn('PRESS', 'pressure'),
    flow: gn('FLOW', 'flow'),
    velocity: gn('VELOC', 'velocity'),
    opsStatus: gg('OPSST', 'opsStatus'),
    inspectFreq: gn('INSPF', 'inspectFreq'),
    lastInspect: gs('LSTINSP', 'lastInspect'),
    roadName: gg('SZDLS', 'roadName') || gg('SZDL', 'roadName'),
    material: gs('CL', 'material'),
    materialCN: gs('CLCN', 'materialCN') || undefined,
    jointType: gg('JOINTT', 'jointType'),
    // 埋深取台账 BURDEP（depth_m）；旧数据源没有 BURDEP 时回退 GWLEV
    buryDepth: gn('BURDEP', 'buryDepth') || gn('GWLEV', 'buryDepth'),
    geo: gg('GEO', 'geo'),
    roadType: gg('RDTYPE', 'roadType'),
    traffic: gg('TRAF', 'traffic'),
    bldDensity: gg('BLDENS', 'bldDensity'),
    accidentCount: gn('ACCID', 'accidentCount'),
    repairCount: gn('REPCO2', 'repairCount'),
    renYear: gn('RENYR', 'renYear'),
    risk: gn('RISK', 'risk'),
    riskLevel: gs('RISKLEVEL', 'riskLevel') || undefined,
    originalRisk: raw['originalRisk'] === undefined ? undefined : num(raw['originalRisk']),
    depthEstimated: raw['depthEstimated'] === true,
    surfaceType: gs('LMX', 'surfaceType') || undefined,
    installType: gs('INSTYPE', 'installType') || undefined,
    surrounding: gs('FAC', 'surrounding') || undefined,
    owner: gs('QSDW', 'owner') || undefined,
  }
}

/**
 * 浏览器侧读取 shp + dbf，转成 WGS84 经纬度。
 * 注意：DBF 中文是 GBK/GB2312，浏览器 fetch 直接 ArrayBuffer 后需要做解码。
 */
export async function loadPipesFromShapefile(shpUrl: string, dbfUrl: string): Promise<PipeLoadResult> {
  const [shpResp, dbfResp] = await Promise.all([fetch(shpUrl), fetch(dbfUrl)])
  if (!shpResp.ok) throw new Error(`读取 shp 失败：${shpResp.status}`)
  if (!dbfResp.ok) throw new Error(`读取 dbf 失败：${dbfResp.status}`)
  const shpBuf = await shpResp.arrayBuffer()
  const dbfBuf = await dbfResp.arrayBuffer()

  // shapefile 库接受 ArrayBuffer，按 streaming 风格读出 GeoJSON Features
  const source = await shapefile.open(shpBuf, dbfBuf)
  const features: PipeFeature[] = []
  let lngMin = Infinity, lngMax = -Infinity, latMin = Infinity, latMax = -Infinity
  let badCount = 0

  // eslint-disable-next-line no-constant-condition
  while (true) {
    const r = await source.read()
    if (r.done) break
    const f = r.value as { type: 'Feature'; geometry: { type: string; coordinates: unknown }; properties: Record<string, unknown> }
    if (f.type !== 'Feature') continue
    // 仅取 LineString / MultiLineString
    const rawCoords = f.geometry.type === 'LineString'
      ? (f.geometry.coordinates as [number, number][])
      : f.geometry.type === 'MultiLineString'
        ? ((f.geometry.coordinates as [number, number][][]).flatMap(seg => seg))
        : []
    const newCoords: [number, number][] = []
    for (const [x, y] of rawCoords) {
      if (!Number.isFinite(x) || !Number.isFinite(y)) continue
      let lng: number, lat: number
      try {
        ;[lng, lat] = proj4(FROM_PROJ, TO_PROJ, [x, y])
      } catch {
        badCount++
        continue
      }
      if (!Number.isFinite(lng) || !Number.isFinite(lat)) {
        badCount++
        continue
      }
      newCoords.push([lng, lat])
      if (lng < lngMin) lngMin = lng
      if (lng > lngMax) lngMax = lng
      if (lat < latMin) latMin = lat
      if (lat > latMax) latMax = lat
    }
    if (newCoords.length < 2) continue
    features.push({
      type: 'Feature',
      properties: mapProps(f.properties || {}, true),
      geometry: { type: 'LineString', coordinates: newCoords },
    })
  }

  if (badCount) console.warn(`[gis] 跳过 ${badCount} 个无效坐标点`)

  return {
    type: 'FeatureCollection',
    features,
    bbox: { lngMin, lngMax, latMin, latMax },
    total: features.length,
    geomVersion: null,
    crsSrid: null,
  }
}

// ── 后端 REST 封装（数字孪生大屏 / GIS 页使用）────────────────────────────

export function fetchGisOverview() {
  return request<GisOverviewResponse>(http.get('/api/gis/overview'))
}

export function fetchLeakPoints() {
  return request<LeakPoint[]>(http.get('/api/gis/leak-points'))
}

export function fetchEmergencyActive() {
  return request<EmergencyActiveState>(http.get('/api/emergency/active'))
}

export function clearEmergencyActive() {
  return request(http.post('/api/emergency/clear'))
}

// ── P2-5 管段几何编辑（拖动顶点 / 打断 / 合并 / 拓扑校验）─────────────────

export interface PipeTopologyIssue {
  type: string
  message: string
}

export interface PipeTopology {
  /** 端点连通判定容差（米） */
  toleranceM: number
  valid: boolean
  validReason: string | null
  /** 起点 1 米内相连的其他管段数 */
  startLinks: number
  /** 终点 1 米内相连的其他管段数 */
  endLinks: number
  /** 与前一顶点重合的顶点索引 */
  duplicateVertexIndexes: number[]
  neighbors: { pipeNo: string; gapM: number; coordinates?: [number, number][] }[]
  issues: PipeTopologyIssue[]
}

export interface PipeGeomRevision {
  id: number
  action: 'edit' | 'split' | 'merge' | 'create' | 'rollback'
  relatedPipeNo: string | null
  reason: string
  operator: string
  lengthBefore: number | null
  lengthAfter: number | null
  oldWkt: string | null
  newWkt: string | null
  /** 是否可一键回退（打断/新增/合并需后端持有足够快照） */
  rollbackable: boolean
  revisedAt: string | null
}

export interface PipeGeometryDetail {
  pipeNo: string
  pipeId: number
  coordinates: [number, number][]
  lengthM: number
  points: number
  geomSource: string
  /** 管材（新增管段时默认继承） */
  material?: string
  /** 管径 mm（新增管段时默认继承） */
  diameterMm?: number
  /** 压力 MPa（新增管段时默认继承） */
  pressureMpa?: number
  /** 埋深 m（新增管段时默认继承） */
  depthM?: number
  topology: PipeTopology
  revisions: PipeGeomRevision[]
}

export interface PipeRestoredFeature {
  pipeNo: string
  pipeId: number
  coordinates: [number, number][]
  properties: Record<string, unknown>
}

export interface PipeGeometryUpdateResult extends PipeGeometryDetail {
  /** 地图读的是烘焙 GeoJSON，写库后需重跑 db/export_pipe_geojson.py 才在新会话生效 */
  bakedGeojsonStale?: boolean
  message?: string
  /** 回退时被删除的管段号（撤销打断 / 新增） */
  removedPipeNos?: string[]
  /** 回退时恢复的管段（撤销合并） */
  restoredPipes?: PipeRestoredFeature[]
}

export interface PipeSplitPart {
  pipeNo: string
  pipeId: number
  lengthM: number
  /** 该段位于原管段的哪一侧：start=起点侧（前段），end=终点侧（后段） */
  side: 'start' | 'end'
  coordinates: [number, number][]
}

export interface PipeSplitResult {
  kept: PipeSplitPart
  created: PipeSplitPart
  totalLengthM?: number
  distanceM?: number
  fromEnd?: boolean
  swapNames?: boolean
  topology: PipeTopology
  bakedGeojsonStale?: boolean
  message?: string
}

export interface PipeSplitParams {
  /** 打断距离（米）；fromEnd=true 时从终点量取 */
  distanceM: number
  /** 距离从终点算（默认从起点算） */
  fromEnd?: boolean
  /** 前段使用新管段号、原管段号留给后段（默认前段保留原号） */
  swapNames?: boolean
  newPipeNo: string
  reason: string
}

export interface PipeMergeResult {
  pipeNo: string
  coordinates: [number, number][]
  lengthM: number
  removedPipeNo: string
  topology: PipeTopology
  bakedGeojsonStale?: boolean
  message?: string
}

// ── P2-5 追加：从锚点管段延伸 / 补录新管道 ─────────────────────────────

export interface PipeCreateParams {
  /** 锚点端：start=从锚点管段起点延伸，end=从终点延伸 */
  anchorEnd: 'start' | 'end'
  /** 新增点（不含锚点本身），按绘制顺序 */
  points: [number, number][]
  reason: string
  /** 以下属性为空表示继承锚点管段 */
  material?: string
  diameterMm?: number
  pressureMpa?: number
  depthM?: number
}

export interface PipeCreateSegment {
  pipeNo: string
  pipeId: number
  lengthM: number
  /** 两点一段：[起点, 终点] */
  coordinates: [number, number][]
  /** 转折点标记：existing_anchor / turn_point 等 */
  nodeRoles: string[]
}

export interface PipeCreateResult {
  anchorPipeNo: string
  anchorEnd: 'start' | 'end'
  created: PipeCreateSegment[]
  pipeNos: string[]
  totalLengthM: number
  /** 末点 1 米内没有其他管段端点（延伸/补录场景） */
  freeEnd: boolean
  topology: PipeTopology
  bakedGeojsonStale?: boolean
  message?: string
}

export function fetchPipeGeometry(pipeNo: string) {
  return request<PipeGeometryDetail>(http.get(`/api/gis/pipes/${encodeURIComponent(pipeNo)}/geometry`))
}

export function updatePipeGeometry(pipeNo: string, coordinates: [number, number][], reason: string) {
  return request<PipeGeometryUpdateResult>(
    http.put(`/api/gis/pipes/${encodeURIComponent(pipeNo)}/geometry`, { coordinates, reason }),
  )
}

export function splitPipe(pipeNo: string, params: PipeSplitParams) {
  return request<PipeSplitResult>(
    http.post(`/api/gis/pipes/${encodeURIComponent(pipeNo)}/split`, params),
  )
}

export function mergePipes(pipeNo: string, absorbPipeNo: string, reason: string) {
  return request<PipeMergeResult>(
    http.post(`/api/gis/pipes/${encodeURIComponent(pipeNo)}/merge`, { absorbPipeNo, reason }),
  )
}

/** 从锚点管段的起点 / 终点延伸或补录新管道（后端按两点一段拆分为多条管段） */
export function createPipes(anchorPipeNo: string, params: PipeCreateParams) {
  return request<PipeCreateResult>(
    http.post(`/api/gis/pipes/${encodeURIComponent(anchorPipeNo)}/create`, params),
  )
}

/** 回退到某条修订记录修改前的几何（后端会再写一条 rollback 修订） */
export function rollbackPipeGeometry(pipeNo: string, revisionId: number, reason: string) {
  return request<PipeGeometryUpdateResult>(
    http.post(`/api/gis/pipes/${encodeURIComponent(pipeNo)}/rollback`, { revisionId, reason }),
  )
}

export interface PipeResetResult {
  /** true 表示本次只记录了基线，没有改动地图 */
  initialized: boolean
  baselinePipes: number
  removedPipes?: number
  restoredPipes?: number
  updatedPipes?: number
  clearedRevisions?: number
  totalPipes: number
  message: string
}

/** 开发阶段辅助：一键把全部管段几何/管段清单还原到初始基线 */
export function resetPipes(reason: string) {
  return request<PipeResetResult>(http.post('/api/gis/pipes/reset', { reason }))
}