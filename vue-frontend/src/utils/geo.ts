/**
 * GIS 坐标工具。
 *
 * 当前数据库 pipe_device 表未存储经纬度，演示场景下按"分区中心 + 分区内固定管点偏移"
 * 生成确定性坐标，保证同一设备在地图上位置稳定。
 *
 * 演示区中心沿用既有底图中心（WGS84）。
 *
 * 布局（与后端 gis/util/GeoCoordinateResolver.java 完全一致，改一处必须同步改另一处）：
 *   湖州水务单分区 (zone 1) ← 演示区中心（不做东/西/南偏移）
 *
 *   分区内 6 个管点（相对分区中心，单位米）：
 *     IN (0,0) 进水表 · TA (180,120) 末梢表A · TB (180,-120) 末梢表B
 *     PA (-180,0) 压力表A · PB (340,200) · NO (340,-200) 噪声仪
 *
 * 该布局与 pipe_topology 的 6 条管段（入库 5 条实管）一一对应，坐标已由后端
 * PipeGeometrySeeder 写入 pipe_topology.pipe_geom；此处仅作为接口未返回几何时的兜底推算。
 */

/** 演示区域中心（经度, 纬度） */
const DEMO_CENTER: [number, number] = [121.5504, 29.8746]

/**
 * 29.87°N 处 1 米对应的经纬度增量。
 * 经度 1° ≈ 96624 m，纬度 1° ≈ 110850 m（WGS84 椭球，按该纬度实测）。
 */
const DEG_PER_M_LNG = 1 / 96624
const DEG_PER_M_LAT = 1 / 110850

/** 各 DMA 分区中心相对演示区中心的偏移（米，x=正东，y=正北）：单分区固定在中心 */
const ZONE_OFFSET_M: Record<number, [number, number]> = {
  1: [0, 0],
}

/** 分区内各管点相对分区中心的偏移（米），键为设备号后缀 */
const NODE_OFFSET_M: Record<string, [number, number]> = {
  IN: [0, 0],
  TA: [180, 120],
  TB: [180, -120],
  PA: [-180, 0],
  PB: [340, 200],
  NO: [340, -200],
  // N1/N2 挂在 IN→TA 两端（各内缩 10 m），PC/PD/PE 为追加压力计（垂直偏 15 m）
  N1: [8.32, 5.55],
  N2: [171.68, 114.45],
  PC: [172, 132],
  PD: [188, -132],
  PE: [347, -187],
}

/**
 * 将字符串哈希为 0~1 之间的浮点数，仅用于未知设备号后缀的兜底散点。
 */
function hash01(input: string): number {
  let hash = 0
  for (let i = 0; i < input.length; i++) {
    hash = (hash << 5) - hash + input.charCodeAt(i)
    hash |= 0
  }
  return Math.abs(hash % 10000) / 10000
}

/** 分区中心 + 分区内偏移（米）→ WGS84 坐标 [lng, lat] */
function applyOffset(zoneId: number, offsetXM: number, offsetYM: number): [number, number] {
  const zone = ZONE_OFFSET_M[zoneId] ?? [0, 0]
  const eastM = zone[0] + offsetXM
  const northM = zone[1] + offsetYM
  return [DEMO_CENTER[0] + eastM * DEG_PER_M_LNG, DEMO_CENTER[1] + northM * DEG_PER_M_LAT]
}

/** 取设备号后缀（IN/TA/TB/PA/PB/PC/PD/PE/NO/N1/N2）对应的分区内偏移；未知后缀在 200 m 半径内散开 */
function nodeOffset(deviceId: string): [number, number] {
  const dash = deviceId.lastIndexOf('-')
  const suffix = (dash >= 0 ? deviceId.slice(dash + 1) : deviceId).trim().toUpperCase()
  const known = NODE_OFFSET_M[suffix]
  if (known) return known
  const angle = hash01(deviceId) * 2 * Math.PI
  const radius = 120 + hash01(deviceId.split('').reverse().join('')) * 80
  return [Math.cos(angle) * radius, Math.sin(angle) * radius]
}

/**
 * 根据分区 ID 与设备 ID 计算演示用 WGS84 坐标 [lng, lat]。
 */
export function resolveDeviceCoordinate(zoneId: number, deviceId: string): [number, number] {
  const offset = nodeOffset(deviceId)
  return applyOffset(zoneId, offset[0], offset[1])
}

/**
 * 根据分区 ID 计算分区中心坐标，用于漏损热力图聚合展示。
 */
export function resolveZoneCenter(zoneId: number): [number, number] {
  return applyOffset(zoneId, 0, 0)
}

/** OpenLayers 默认视图范围 */
export const DEFAULT_MAP_CENTER = DEMO_CENTER
export const DEFAULT_MAP_ZOOM = 14

/* ============================================================================
 * 历史管网（离线烘焙数据集）的坐标变换
 *
 * 背景：`public/models/3dtiles/` 里的管网（503 段 / 504 管点）来自真实的
 * `PipeLine.dxf` + `PipePoint.csv`，形状比数据库里那 5 段合成拓扑真实得多。
 * 但它**烘培在北京**（锚点见下），跨度只有约 596m × 287m；
 * 而演示区跨度约 1900m × 1100m。
 *
 * 所以要把整套管网"搬"到演示区中心：以北京锚点为原点换算成东/北（米），
 * 乘 PIPE_NET_SCALE 放大，再落回演示区中心。东西向按各自纬度的"米/度"换算，
 * 保证放大后形状不被拉伸变形。
 *
 * ⚠ 后端 / Cesium 的 tileset.modelMatrix 必须用**同一套参数**，改一处要同步改。
 * ========================================================================== */

/** 离线管网数据集的锚点（北京）—— 即 tileset_color.json 里 ENU 帧的原点 */
export const OLD_PIPE_ANCHOR: [number, number] = [116.397428, 39.90923]

/**
 * 离线管网整体放大倍数。
 * 原始 596m × 287m，×3.2 后约 1907m × 919m，基本覆盖设备分布区域。
 */
export const PIPE_NET_SCALE = 3.2

/** 某纬度处 1 经度对应多少米（WGS84 近似） */
function metersPerDegLng(lat: number): number {
  return 111320 * Math.cos((lat * Math.PI) / 180)
}

/** 1 纬度对应的米数（全球近似常数） */
const METERS_PER_DEG_LAT = 110850

/**
 * 把离线管网的原始经纬度（北京）换算到演示区中心。
 *
 * 与 Cesium 端 `tileset.modelMatrix` 的数学保持一致：
 *   local(东,北 米) → ×SCALE → 落到演示区中心
 */
export function transformOldPipeCoord(lng: number, lat: number): [number, number] {
  const eastM = (lng - OLD_PIPE_ANCHOR[0]) * metersPerDegLng(OLD_PIPE_ANCHOR[1])
  const northM = (lat - OLD_PIPE_ANCHOR[1]) * METERS_PER_DEG_LAT
  const scaledEastM = eastM * PIPE_NET_SCALE
  const scaledNorthM = northM * PIPE_NET_SCALE
  return [
    DEMO_CENTER[0] + scaledEastM / metersPerDegLng(DEMO_CENTER[1]),
    DEMO_CENTER[1] + scaledNorthM / METERS_PER_DEG_LAT,
  ]
}

/* ============================================================================
 * 说明：这里曾经有一套「把设备逻辑坐标吸附到历史管网最近管段」的算法。
 *
 * 它已被 utils/pipeGraph.ts 取代 —— 现在设备直接**挂在管网节点**上
 * （映射由 tools/bake-device-nodes.mjs 烘焙），管段沿管网树走线。
 * 旧算法把多台设备 clamp 到了管网边缘（最大偏移 459 m），
 * 且需要在本文件里重复解析一遍 pipes_web.json，与 pipeGraph 形成两份图数据，
 * 所以整体删除，管网只保留 pipeGraph 这一处实现。
 * ========================================================================== */
