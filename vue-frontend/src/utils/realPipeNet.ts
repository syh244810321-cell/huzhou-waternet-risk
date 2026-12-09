/**
 * 真实管网（`public/gis/DemoPipes.geojson`，7288 段）的图结构 + 设备挂接。
 *
 * 大屏 3D 场景的**管网本体**：与「管网风险评估」页同一份数据源。
 * 几何由 `db/export_pipe_geojson.py` 从 `risk_pipe.geom`（EPSG:4490）导出，
 * `loadPipesFromGeoJson` 无需再做投影反算；旧版横轴墨卡托文件仍兼容。
 * 渲染在管线的真实地理位置（不再是把外地管网搬到演示区的做法）。
 *
 * 节点 = 管线顶点（按 1e-6° ≈ 0.1 m 网格合并重合点）；边 = 相邻顶点连线。
 * 真实管网存在环，不再具备"树路径唯一"的性质，两节点间走线用 BFS
 * （跳数最少）求取。
 *
 * 设备落点：沿用演示布局的相对关系（湖州水务单分区，分区内
 * IN/TA/TB/PA/PB/PC/PD/PE/NO/N1/N2 管点，偏移见 utils/geo.ts），整体 ×3 铺进
 * 真实管网的包围盒（跨度约 5.7 km，约为演示区的 3 倍），再吸附到最近的
 * 管网节点 —— 确定性计算，同一台设备永远落在同一个节点上。
 */
import { loadPipesFromGeoJson } from '@/api/gis'
import {
  RISK_HIGH_MIN,
  riskColorOf,
  riskLevelOf,
  type RiskLevel,
} from '@/utils/riskLevel'

/**
 * 埋深缺失时的回退值（米，正值）。
 * 统一取 1.5 m，而不是旧版的 15 m —— 15 m 只是为了让管道在远景里离开地面，
 * 与台账真实埋深（1–3 m）相差一个数量级，3D 剖面与纵断面都会失真。
 */
export const DEFAULT_BURIAL_DEPTH_M = 1.5

/**
 * 大屏预警面板展示条数。
 *
 * 三条规则实际命中量很大（本数据集 7288 段里命中 2552 段），全列没有意义，
 * 面板只按风险倒序取前 N 条；命中总数仍由 `alerts.length` 给出，用于面板角标。
 */
export const REAL_ALERT_TOP_N = 10

/** 供 3D 场景直接渲染的一条真实管线 */
export interface RealPipeLine {
  /** WGS84 经纬度折线（顶点 ≥ 2） */
  line: [number, number][]
  /** 四档风险色（与列表/2D 同一套阈值，见 utils/riskLevel.ts） */
  color: string
  /** 风险等级（四档） */
  level: RiskLevel
  /** 管顶高程（负值 = 椭球面以下），取台账 BURDEP，缺失时回退 -1.5 m */
  depthM: number
  /** 埋深是否为回退值（台账缺 BURDEP） */
  depthEstimated: boolean
  /** 管径 mm（缺失为 0） */
  diameterMm: number
  /** 台账管段编号（BH，如 SGD02473408），供预警定位反查几何 */
  bh: string
}

/**
 * 管段监测点 —— 从真实管网**确定性采样**的台账管段。
 *
 * 设备台账是「管段视角」：每条管段就是一条台账记录（共 7288 段），
 * 行内展示该管段的运行压力（DBF.PRESS）与流量（DBF.FLOW）。
 * 大屏监测点与台账同一套数据：按空间网格采样管段，标记直接显示
 * 该管段自身的运行压力 —— 大屏数字与台账行内数字同源同值。
 */
export interface RealMonitorPoint {
  /** 管段编号（台账 BH，如 SGD02473408） */
  id: string
  lng: number
  lat: number
  /** 管段运行压力 MPa（与台账行内同源） */
  pressure: number
  /** 管道流量 m³/h（与台账行内同源） */
  flow: number
  diameterMm: number
  roadName: string
}

/** 监测点采样的网格密度 */
const MONITOR_GRID = 8

/**
 * 管段风险预警 —— 按台账静态属性套三条规则筛出：
 *   ① 风险分 ≥ 75（高风险） ② 运行状态 = 异常  ③ 运行压力越限（<0.25 / >1.5 MPa）
 * 全量存入 net.alerts，按 risk 倒序；界面取前 REAL_ALERT_TOP_N 条展示，
 * 行内字段即 { 管段编号 bh, 道路 road, 预警原因 reasons, 数值 risk/pressure/flow, 等级 level }。
 */
export interface RealPipeAlert {
  /** 管段编号（台账 BH，如 SGD02473408） */
  bh: string
  /** 所在道路 */
  road: string
  /** 风险分（0~100，规则分快照） */
  risk: number
  /** 风险等级（四档，与场景着色同口径，见 utils/riskLevel.ts） */
  level: RiskLevel
  /** 管段运行压力 MPa */
  pressure: number
  /** 管道流量 m³/h */
  flow: number
  /** 命中的预警原因（可多条） */
  reasons: string[]
}

const PRESSURE_MIN = 0.25
const PRESSURE_MAX = 1.5

export interface RealPipeNet {
  /** 节点 id → WGS84 经纬度 */
  coord: Map<number, [number, number]>
  /** 节点 id → 邻居 id 列表 */
  adj: Map<number, number[]>
  /** 设备号 → 节点 id（吸附结果，确定性） */
  deviceNodes: Map<string, number>
  /** 渲染用管线集合 */
  pipes: RealPipeLine[]
  /** 管段监测点（从真实管道采样生成） */
  monitorPoints: RealMonitorPoint[]
  /** 风险预警管段（高风险/运行异常/压力越限，按 risk 倒序，全量；界面取前 REAL_ALERT_TOP_N 条） */
  alerts: RealPipeAlert[]
  /** 规模统计（界面文案用） */
  stats: { segments: number; nodes: number }
  /** WGS84 包围盒 */
  bounds: { lngMin: number; lngMax: number; latMin: number; latMax: number }
}

const REAL_PIPE_GEOJSON_URL = '/gis/DemoPipes.geojson'

let net: RealPipeNet | null = null
let netLoading: Promise<RealPipeNet | null> | null = null

function coordKey(lng: number, lat: number): string {
  return `${lng.toFixed(6)},${lat.toFixed(6)}`
}

/** 某纬度处 1 经度对应多少米（WGS84 近似，与 geo.ts 同一套公式） */
function metersPerDegLng(lat: number): number {
  return 111320 * Math.cos((lat * Math.PI) / 180)
}
const METERS_PER_DEG_LAT = 110850

/**
 * 分区中心相对管网包围盒中心的偏移（米，x=正东，y=正北）。
 * 湖州水务单分区直接位于包围盒中心，不再做东/西/南偏移。
 */
const ZONE_OFFSET_M: Record<number, [number, number]> = {
  1: [0, 0],
}

/** 分区内管点相对分区中心的偏移（米），与 geo.ts 的 NODE_OFFSET_M 同布局 ×3 */
const NODE_OFFSET_M: Record<string, [number, number]> = {
  IN: [0, 0],
  TA: [540, 360],
  TB: [540, -360],
  PA: [-540, 0],
  PB: [1020, 600],
  NO: [1020, -600],
  // N1/N2 挂在 IN→TA 两端，PC/PD/PE 为追加压力计（与 GeoCoordinateResolver 对齐 ×3）
  N1: [24.96, 16.65],
  N2: [515.04, 343.35],
  PC: [516, 396],
  PD: [564, -396],
  PE: [1041, -561],
}

function hash01(input: string): number {
  let hash = 0
  for (let i = 0; i < input.length; i++) {
    hash = (hash << 5) - hash + input.charCodeAt(i)
    hash |= 0
  }
  return Math.abs(hash % 10000) / 10000
}

/** 未知设备号后缀在 ~1.2 km 半径内散开（geo.ts 的 400 m ×3） */
function fallbackNodeOffset(deviceId: string): [number, number] {
  const angle = hash01(deviceId) * 2 * Math.PI
  const radius = 360 + hash01(deviceId.split('').reverse().join('')) * 840
  return [Math.cos(angle) * radius, Math.sin(angle) * radius]
}

/** 设备的"逻辑"落点（未吸附）：包围盒中心 + 分区偏移 + 管点偏移 */
function deviceLogicalCoord(b: RealPipeNet['bounds'], zoneId: number, deviceId: string): [number, number] {
  const centerLng = (b.lngMin + b.lngMax) / 2
  const centerLat = (b.latMin + b.latMax) / 2
  const zone = ZONE_OFFSET_M[zoneId] ?? [0, 0]
  const dash = deviceId.lastIndexOf('-')
  const suffix = (dash >= 0 ? deviceId.slice(dash + 1) : deviceId).trim().toUpperCase()
  const node = NODE_OFFSET_M[suffix] ?? fallbackNodeOffset(deviceId)
  const eastM = zone[0] + node[0]
  const northM = zone[1] + node[1]
  return [
    centerLng + eastM / metersPerDegLng(centerLat),
    centerLat + northM / METERS_PER_DEG_LAT,
  ]
}

/** 暴力最近节点查找（顶点约 1.7 万个，调用方需对结果做缓存） */
function nearestNodeId(n: RealPipeNet, lng: number, lat: number): number | null {
  const cosLat = Math.cos((lat * Math.PI) / 180)
  let bestId: number | null = null
  let bestD = Number.POSITIVE_INFINITY
  for (const [id, c] of n.coord) {
    const dx = (c[0] - lng) * cosLat
    const dy = c[1] - lat
    const d = dx * dx + dy * dy
    if (d < bestD) {
      bestD = d
      bestId = id
    }
  }
  return bestId
}

/** 加载真实管网并建图。重复调用安全（返回同一个 Promise）。失败返回 null。 */
export function loadRealPipeNet(): Promise<RealPipeNet | null> {
  if (netLoading) return netLoading
  netLoading = (async () => {
    try {
      const loaded = await loadPipesFromGeoJson(REAL_PIPE_GEOJSON_URL)

      const bounds = {
        lngMin: loaded.bbox.lngMin,
        lngMax: loaded.bbox.lngMax,
        latMin: loaded.bbox.latMin,
        latMax: loaded.bbox.latMax,
      }

      // 节点合并 + 邻接表
      const coord = new Map<number, [number, number]>()
      const keyToId = new Map<string, number>()
      const adj = new Map<number, number[]>()
      const seenEdges = new Set<string>()
      let edgeCount = 0
      const pipes: RealPipeLine[] = []

      const pushNode = (lng: number, lat: number): number => {
        const key = coordKey(lng, lat)
        let id = keyToId.get(key)
        if (id === undefined) {
          id = coord.size
          keyToId.set(key, id)
          coord.set(id, [lng, lat])
          adj.set(id, [])
        }
        return id
      }

      // 风险预警：三条规则筛出，按 risk 倒序
      const alerts: RealPipeAlert[] = []
      for (const f of loaded.features) {
        const reasons: string[] = []
        if (f.properties.risk >= RISK_HIGH_MIN) reasons.push('高风险')
        if (f.properties.opsStatus === '异常') reasons.push('运行异常')
        if (f.properties.pressure < PRESSURE_MIN) {
          reasons.push(`压力偏低 ${f.properties.pressure.toFixed(2)} MPa`)
        } else if (f.properties.pressure > PRESSURE_MAX) {
          reasons.push(`压力偏高 ${f.properties.pressure.toFixed(2)} MPa`)
        }
        if (reasons.length) {
          alerts.push({
            bh: f.properties.bh,
            road: f.properties.roadName,
            risk: f.properties.risk,
            level: riskLevelOf(f.properties.risk, f.properties.riskLevel),
            pressure: f.properties.pressure,
            flow: f.properties.flow,
            reasons,
          })
        }
      }
      alerts.sort((a, b) => b.risk - a.risk)

      for (const f of loaded.features) {
        const line = f.geometry.coordinates
        if (line.length < 2) continue
        for (let i = 0; i < line.length - 1; i++) {
          const a = pushNode(line[i][0], line[i][1])
          const b = pushNode(line[i + 1][0], line[i + 1][1])
          if (a === b) continue
          const ek = a < b ? `${a}|${b}` : `${b}|${a}`
          if (seenEdges.has(ek)) continue
          seenEdges.add(ek)
          adj.get(a)!.push(b)
          adj.get(b)!.push(a)
          edgeCount++
        }
        const rawDepth = f.properties.buryDepth
        const depthEstimated = !(rawDepth > 0)
        pipes.push({
          line,
          color: riskColorOf(f.properties.risk, f.properties.riskLevel),
          level: riskLevelOf(f.properties.risk, f.properties.riskLevel),
          depthM: -(depthEstimated ? DEFAULT_BURIAL_DEPTH_M : rawDepth),
          depthEstimated,
          diameterMm: f.properties.diameter,
          bh: f.properties.bh,
        })
      }

      if (!coord.size || !edgeCount) throw new Error('管网顶点/边为空')

      // 管段监测点：8×8 网格采样真实管道，每格取第一条落进的管道，
      // 监测点放在该管道中点 —— 确定性生成，同一份数据每次布点一致。
      // 压力/流量取管段自身属性，与设备台账行内展示同源。
      const monitorPoints: RealMonitorPoint[] = []
      const cellPipe = new Map<number, { line: [number, number][]; bh: string; pressure: number; flow: number; diameterMm: number; roadName: string }>()
      const cellW = (bounds.lngMax - bounds.lngMin) / MONITOR_GRID
      const cellH = (bounds.latMax - bounds.latMin) / MONITOR_GRID
      for (const f of loaded.features) {
        const line = f.geometry.coordinates
        if (line.length < 2) continue
        const mid = line[Math.floor(line.length / 2)]
        const col = Math.min(MONITOR_GRID - 1, Math.max(0, Math.floor((mid[0] - bounds.lngMin) / cellW)))
        const row = Math.min(MONITOR_GRID - 1, Math.max(0, Math.floor((mid[1] - bounds.latMin) / cellH)))
        const cell = row * MONITOR_GRID + col
        if (cellPipe.has(cell)) continue
        cellPipe.set(cell, {
          line,
          bh: f.properties.bh,
          pressure: f.properties.pressure,
          flow: f.properties.flow,
          diameterMm: f.properties.diameter,
          roadName: f.properties.roadName,
        })
      }
      for (const p of cellPipe.values()) {
        const mid = p.line[Math.floor(p.line.length / 2)]
        monitorPoints.push({
          id: p.bh,
          lng: mid[0],
          lat: mid[1],
          pressure: p.pressure,
          flow: p.flow,
          diameterMm: p.diameterMm,
          roadName: p.roadName,
        })
      }

      // 设备挂接：逻辑落点 → 吸附最近节点（结果缓存进 deviceNodes，惰性计算）
      const deviceNodes = new Map<string, number>()
      const built: RealPipeNet = {
        coord,
        adj,
        deviceNodes,
        pipes,
        monitorPoints,
        alerts,
        stats: { segments: loaded.total, nodes: coord.size },
        bounds,
      }
      net = built
      return built
    } catch (err) {
      console.warn('[realPipeNet] 真实管网加载失败', err)
      net = null
      return null
    }
  })()
  return netLoading
}

/** 已加载的真实管网（未加载时为 null），供同步调用方使用 */
export function currentRealPipeNet(): RealPipeNet | null {
  return net
}

/** 设备 → 节点 id（含惰性吸附：首次查询时计算并缓存） */
function deviceNodeId(n: RealPipeNet, zoneId: number, deviceId: string): number {
  const cached = n.deviceNodes.get(deviceId)
  if (cached !== undefined) return cached
  const logical = deviceLogicalCoord(n.bounds, zoneId, deviceId)
  const id = nearestNodeId(n, logical[0], logical[1])
  if (id !== null) n.deviceNodes.set(deviceId, id)
  return id as number
}

/** 设备所在管网节点的经纬度。管网未就绪或设备尚未吸附时返回 null。 */
export function realDeviceNodeCoord(deviceId: string): [number, number] | null {
  if (!net) return null
  // 只读缓存：吸附在 realResolveDevicePlacement（有 zoneId）里惰性完成后
  // 写回 deviceNodes，此后本函数与走线/端点解析都能直接命中。
  const id = net.deviceNodes.get(deviceId)
  if (id === undefined) return null
  return net.coord.get(id) ?? null
}

/** BFS 最短路径（跳数最少）的节点 id 序列，含两端；不连通返回空数组 */
function bfsPath(n: RealPipeNet, a: number, b: number): number[] {
  if (a === b) return [a]
  const prev = new Map<number, number>([[a, a]])
  const queue: number[] = [a]
  for (let head = 0; head < queue.length; head++) {
    const cur = queue[head]
    for (const nb of n.adj.get(cur) ?? []) {
      if (prev.has(nb)) continue
      prev.set(nb, cur)
      if (nb === b) {
        const path: number[] = [b]
        let x = b
        while (x !== a) {
          x = prev.get(x)!
          path.push(x)
        }
        return path.reverse()
      }
      queue.push(nb)
    }
  }
  return []
}

/** 两台设备之间沿真实管网的走线（经纬度折线，含两端）。不连通返回空数组。 */
export function realDeviceRoute(fromDeviceId: string, toDeviceId: string): [number, number][] {
  if (!net) return []
  const a = net.deviceNodes.get(fromDeviceId)
  const b = net.deviceNodes.get(toDeviceId)
  if (a === undefined || b === undefined) return []
  const ids = bfsPath(net, a, b)
  if (ids.length < 2) return []
  const pts: [number, number][] = []
  for (const id of ids) {
    const c = net.coord.get(id)
    if (c) pts.push(c)
  }
  return pts.length >= 2 ? pts : []
}

/** 任意经纬度吸附到最近的管网节点。管网未就绪返回 null。 */
export function realNearestNode(lng: number, lat: number): [number, number] | null {
  if (!net) return null
  const id = nearestNodeId(net, lng, lat)
  return id !== null ? net.coord.get(id) ?? null : null
}

/** 管网图是否已就绪 */
export function realPipeNetReady(): boolean {
  return !!net
}

/**
 * 设备的最终落点 —— 3D 大屏使用。
 * 逻辑落点（演示布局 ×3 铺进真实管网包围盒）吸附到最近管网节点，
 * 同台设备永远落在同一个节点上。
 */
export function realResolveDevicePlacement(zoneId: number, deviceId: string): [number, number] | null {
  if (!net) return null
  const id = deviceNodeId(net, zoneId, deviceId)
  return net.coord.get(id) ?? null
}

/**
 * 管段两端的落点：优先用两端设备的节点坐标，
 * 拿不到时退回传入坐标并吸附到最近节点。
 */
export function realResolveSegmentEnds(
  fromNode: string,
  toNode: string,
  fromFallback: [number, number],
  toFallback: [number, number],
): { from: [number, number]; to: [number, number] } {
  if (!net) return { from: fromFallback, to: toFallback }
  const fromId = net.deviceNodes.get(fromNode)
  const toId = net.deviceNodes.get(toNode)
  const from = fromId !== undefined ? net.coord.get(fromId) : undefined
  const to = toId !== undefined ? net.coord.get(toId) : undefined
  return {
    from: from ?? realNearestNode(fromFallback[0], fromFallback[1]) ?? fromFallback,
    to: to ?? realNearestNode(toFallback[0], toFallback[1]) ?? toFallback,
  }
}
