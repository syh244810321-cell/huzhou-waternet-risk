/**
 * 历史管网图（离线烘焙数据集）的图结构 + 树上路径。
 *
 * 背景：`public/models/3dtiles/pipes_web.json` 里的管网是**一棵连通树**
 * （504 节点 / 503 边 / 无环，已实测），来自真实 `PipeLine.dxf` + `PipePoint.csv`。
 * 树的性质带来两个好处：
 *   1. 任意两个节点之间的路径**唯一**，不需要寻路算法，LCA 上下行即可；
 *   2. 设备挂到节点上之后，"设备之间的管道"可以精确地沿着真实管道画出来。
 *
 * 本模块同时负责「设备 → 节点」映射的加载（由 `tools/bake-device-nodes.mjs`
 * 烘焙成 `device_nodes.json`）。2D 一张图与 3D 大屏共用本模块，保证同台设备
 * 在两处的落点、以及同一条管段的走线完全一致。
 *
 * 所有坐标对外都是**宁波经纬度**（已由 geo.ts 的 transformOldPipeCoord 换算）。
 */
import { resolveDeviceCoordinate, transformOldPipeCoord } from './geo'

export interface PipeGraph {
  /** 节点 id → 宁波经纬度 [lng, lat] */
  coord: Map<number, [number, number]>
  /** 节点 id → 邻居 id 列表 */
  adj: Map<number, number[]>
  /** 以 root 为根的父指针（root 指向自身） */
  parent: Map<number, number>
  /** 距 root 的跳数 */
  depth: Map<number, number>
  root: number
  /** 节点总数 / 边总数，用于界面文案 */
  nodeCount: number
  edgeCount: number
}

const PIPES_WEB_URL = '/models/3dtiles/pipes_web.json'
const DEVICE_NODES_URL = '/models/3dtiles/device_nodes.json'

interface PipesWebJson {
  nodes?: { id: number; lng: number; lat: number }[]
  runs?: { segs?: [number, number, number][][] }[]
}

let graph: PipeGraph | null = null
let graphLoading: Promise<PipeGraph | null> | null = null

let deviceNodes: Map<string, number> | null = null
let deviceNodesLoading: Promise<Map<string, number> | null> | null = null

/** 坐标 → 节点 id 的查表键：pipes_web.json 的 segs 端点与 nodes 坐标一致，用定长小数对齐 */
function coordKey(lng: number, lat: number): string {
  return `${lng.toFixed(9)},${lat.toFixed(9)}`
}

/**
 * 加载并构建管网图。重复调用安全（返回同一个 Promise）。
 * 失败时返回 null，调用方需退回原有逻辑（直线 / 逻辑坐标），不阻塞页面。
 */
export function loadPipeGraph(): Promise<PipeGraph | null> {
  if (graphLoading) return graphLoading
  graphLoading = (async () => {
    try {
      const res = await fetch(PIPES_WEB_URL)
      if (!res.ok) throw new Error(`HTTP ${res.status}`)
      const json = (await res.json()) as PipesWebJson

      const coord = new Map<number, [number, number]>()
      const keyToId = new Map<string, number>()
      for (const n of json.nodes ?? []) {
        if (!Number.isFinite(n?.lng) || !Number.isFinite(n?.lat)) continue
        coord.set(n.id, transformOldPipeCoord(n.lng, n.lat))
        keyToId.set(coordKey(n.lng, n.lat), n.id)
      }
      if (!coord.size) throw new Error('nodes 为空')

      const adj = new Map<number, number[]>()
      for (const id of coord.keys()) adj.set(id, [])
      const seen = new Set<string>()
      let edgeCount = 0
      for (const run of json.runs ?? []) {
        for (const poly of run.segs ?? []) {
          for (let i = 0; i < poly.length - 1; i++) {
            const a = keyToId.get(coordKey(poly[i][0], poly[i][1]))
            const b = keyToId.get(coordKey(poly[i + 1][0], poly[i + 1][1]))
            if (a === undefined || b === undefined || a === b) continue
            const ek = a < b ? `${a}|${b}` : `${b}|${a}`
            if (seen.has(ek)) continue
            seen.add(ek)
            adj.get(a)!.push(b)
            adj.get(b)!.push(a)
            edgeCount++
          }
        }
      }
      if (!edgeCount) throw new Error('segs 为空')

      // 以度数最大的节点为根：分支点做根，父子关系更接近管网的实际走向
      let root = coord.keys().next().value as number
      let bestDeg = -1
      for (const [id, nb] of adj) {
        if (nb.length > bestDeg) { bestDeg = nb.length; root = id }
      }

      const parent = new Map<number, number>([[root, root]])
      const depth = new Map<number, number>([[root, 0]])
      const queue: number[] = [root]
      for (let head = 0; head < queue.length; head++) {
        const cur = queue[head]
        for (const nb of adj.get(cur) ?? []) {
          if (parent.has(nb)) continue
          parent.set(nb, cur)
          depth.set(nb, (depth.get(cur) ?? 0) + 1)
          queue.push(nb)
        }
      }

      graph = { coord, adj, parent, depth, root, nodeCount: coord.size, edgeCount }
      return graph
    } catch (err) {
      console.warn('[pipeGraph] 历史管网图加载失败', err)
      return null
    }
  })()
  return graphLoading
}

/** 已加载的管网图（未加载时为 null），供同步调用方使用 */
export function currentPipeGraph(): PipeGraph | null {
  return graph
}

/** 加载「设备 → 节点」映射。重复调用安全。 */
export function loadDeviceNodes(): Promise<Map<string, number> | null> {
  if (deviceNodesLoading) return deviceNodesLoading
  deviceNodesLoading = (async () => {
    try {
      const res = await fetch(DEVICE_NODES_URL)
      if (!res.ok) throw new Error(`HTTP ${res.status}`)
      const json = (await res.json()) as { devices?: Record<string, number> }
      const map = new Map<string, number>()
      for (const [deviceId, nodeId] of Object.entries(json.devices ?? {})) {
        if (Number.isFinite(nodeId)) map.set(deviceId, nodeId)
      }
      deviceNodes = map
      return map
    } catch (err) {
      console.warn('[pipeGraph] 设备节点映射加载失败', err)
      return null
    }
  })()
  return deviceNodesLoading
}

/**
 * 设备落点：设备所在管网节点的宁波经纬度。
 * 图或映射未就绪、或该设备没有映射时返回 null，调用方退回逻辑坐标。
 */
export function deviceNodeCoord(deviceId: string): [number, number] | null {
  if (!graph || !deviceNodes) return null
  const nodeId = deviceNodes.get(deviceId)
  if (nodeId === undefined) return null
  return graph.coord.get(nodeId) ?? null
}

/** 树上唯一路径（节点 id 序列，含两端）。任一节点不在图上时返回空数组。 */
export function pathNodeIds(g: PipeGraph, a: number, b: number): number[] {
  if (!g.coord.has(a) || !g.coord.has(b)) return []
  const up: number[] = []
  const down: number[] = []
  let x = a
  let y = b
  while ((g.depth.get(x) ?? 0) > (g.depth.get(y) ?? 0)) {
    up.push(x)
    x = g.parent.get(x) ?? x
  }
  while ((g.depth.get(y) ?? 0) > (g.depth.get(x) ?? 0)) {
    down.push(y)
    y = g.parent.get(y) ?? y
  }
  while (x !== y) {
    up.push(x)
    const nx = g.parent.get(x)
    const ny = g.parent.get(y)
    if (nx === undefined || ny === undefined || (nx === x && ny === y)) return []
    x = nx
    y = ny
    down.push(y)
  }
  up.push(x)
  return up.concat(down.reverse())
}

/** 树上唯一路径的经纬度折线（含两端）。路径不足两点时返回空数组。 */
export function pathCoords(g: PipeGraph, a: number, b: number): [number, number][] {
  const ids = pathNodeIds(g, a, b)
  if (ids.length < 2) return []
  const pts: [number, number][] = []
  for (const id of ids) {
    const c = g.coord.get(id)
    if (c) pts.push(c)
  }
  return pts.length >= 2 ? pts : []
}

/**
 * 两台设备之间、沿历史管网的走线。
 *
 * 返回折线经纬度（含两端设备所在节点）；设备没有映射、或两者在树上不连通时
 * 返回空数组，调用方退回「两点直线」。
 */
export function deviceRoute(fromDeviceId: string, toDeviceId: string): [number, number][] {
  if (!graph || !deviceNodes) return []
  const a = deviceNodes.get(fromDeviceId)
  const b = deviceNodes.get(toDeviceId)
  if (a === undefined || b === undefined) return []
  return pathCoords(graph, a, b)
}

/**
 * 把任意经纬度吸附到最近的**管网节点**（不是最近管段上的点）。
 *
 * 用于没有设备归属的要素（例如漏点）。返回 null 表示图未就绪。
 */
export function nearestNode(lng: number, lat: number): [number, number] | null {
  if (!graph) return null
  const cosLat = Math.cos((lat * Math.PI) / 180)
  let best: [number, number] | null = null
  let bestD = Number.POSITIVE_INFINITY
  for (const c of graph.coord.values()) {
    const dx = (c[0] - lng) * cosLat
    const dy = c[1] - lat
    const d = dx * dx + dy * dy
    if (d < bestD) {
      bestD = d
      best = c
    }
  }
  return best
}

/** 图是否已就绪（设备落点/走线是否可用） */
export function pipeGraphReady(): boolean {
  return !!graph && !!deviceNodes
}

/**
 * 设备的最终落点（宁波经纬度）—— 2D 与 3D 都必须走这里，保证两处一致。
 *
 * 优先取烘焙好的节点映射：设备精确长在管网节点上，不再被 clamp 到管网边缘。
 * 图或映射尚未就绪时退回「逻辑坐标 + 吸附到最近管段」，保证界面不出空白。
 */
export function resolveDevicePlacement(zoneId: number, deviceId: string): [number, number] {
  const onNode = deviceNodeCoord(deviceId)
  if (onNode) return onNode
  // 图或映射尚未就绪、或该设备不在映射里：退回逻辑坐标，并尽量吸附到最近的
  // 管网节点（仍然落在管网上）；图也加载失败时才用纯逻辑坐标兜底。
  const logical = resolveDeviceCoordinate(zoneId, deviceId)
  return nearestNode(logical[0], logical[1]) ?? logical
}

/**
 * 管段两端的落点：优先用两端**设备**的节点坐标，
 * 拿不到映射时（例如 SRC- 虚拟水源）退回传入坐标并吸附到最近节点。
 */
export function resolveSegmentEnds(
  fromNode: string,
  toNode: string,
  fromFallback: [number, number],
  toFallback: [number, number],
): { from: [number, number]; to: [number, number] } {
  const from = fromNode ? deviceNodeCoord(fromNode) : null
  const to = toNode ? deviceNodeCoord(toNode) : null
  return {
    from: from ?? nearestNode(fromFallback[0], fromFallback[1]) ?? fromFallback,
    to: to ?? nearestNode(toFallback[0], toFallback[1]) ?? toFallback,
  }
}
