<script setup lang="ts">
/**
 * 数字孪生大屏的三维场景层。
 *
 * 职责（**纯只读展示，不参与任何业务计算**）：
 *  1. 真实管网（`public/gis/DemoPipes.geojson`，7288 段，与「管网风险评估」页
 *     同一份数据源；文件由 `db/export_pipe_geojson.py` 从 `risk_pipe` 导出）
 *     以 WGS84 真实坐标渲染成本页的**管网本体**：按规则分四档着色
 *     （≥75 高 / ≥60 较高 / ≥45 中 / <45 低，见 utils/riskLevel.ts），
 *     埋深逐段取台账 BURDEP（缺失回退 1.5 m）。图结构见 `utils/realPipeNet.ts`。
 *
 *  2. 业务管段（`/api/gis/overview` 返回的单分区 5 段实管，另 1 条水源→IN 为
 *     虚拟管段不绘制）**沿真实管网走线**绘制：
 *     两端设备吸附到真实管网节点上，节点间走线取 BFS 最短路径
 *     （真实管网有环，不再是树上的唯一路径）。
 *
 *  3. 天地图底图（NASG 天地图，在合规白名单内）。未配置 VITE_TIANDITU_KEY 时
 *     不加载任何影像，降级为深色地面 —— 绝不会去请求 Bing / OSM 等非合规瓦片。
 *  4. 地面透明度：把地面（球面 + 影像层）整体调透，露出埋在地下的管网。
 *     调到 0 时地面完全消失，只剩彩色管网悬在深色背景上。
 *  5. 叠加 waterpipe_detection 的业务要素：管段监测点（显示各管段自身运行压力）、
 *     噪声异常指示点（坐标重心）。监测点从真实管网上**确定性采样**台账管段
 *     （与设备台账「管段即设备」同一套数据，见 utils/realPipeNet.ts），
 *     长在真实管道上并随管道一起埋在地下 —— 需要调透地面才看得见。
 *
 * 关于「管道在地底下」：真实管网逐段取台账埋深（BURDEP，缺失回退 1.5 m），
 * 业务管段/应急管段没有逐段埋深，统一取 -1.5 m；整片管网位于椭球面以下，
 * 不是贴在地表面的装饰线。
 */
import { onMounted, onUnmounted, ref, watch } from 'vue'
import * as Cesium from 'cesium'
import 'cesium/Build/Cesium/Widgets/widgets.css'
import type { DeviceResponse } from '@/types/device'
import type { BurstSimulateResponse } from '@/types/emergency'
import type { AcousticDemoPoint, GisPipeSegment, LeakPoint } from '@/types/gis'
import type { BaseMapKind } from '@/types/pipe'
import type { DeviceReading } from '@/types/zmq'
import { allReadingsStale } from '@/utils/freshness'
import {
  DEFAULT_MAP_CENTER,
  resolveDeviceCoordinate,
} from '@/utils/geo'
import {
  DEFAULT_BURIAL_DEPTH_M,
  loadRealPipeNet,
  currentRealPipeNet,
  realDeviceRoute,
  realNearestNode,
  realResolveDevicePlacement,
  realResolveSegmentEnds,
  type RealPipeAlert,
  type RealPipeNet,
} from '@/utils/realPipeNet'

const props = withDefaults(
  defineProps<{
    /** 地面不透明度 0~1。1=实体地面，0=地面完全消失 */
    groundAlpha?: number
    devices?: DeviceResponse[]
    telemetry?: DeviceReading[]
    leakPoints?: LeakPoint[]
    /**
     * 声学落点**前端几何演示**（默认不传 = 不演示）。
     *
     * 只在两台噪声记录仪的连线上按固定比例插值一个点，用于讲清"两点之间可以估位置"
     * 这件事。没有真实时延、没有互相关、不代表任何定位精度。
     */
    acousticDemo?: AcousticDemoPoint | null
    /** 业务管段（/api/gis/overview 的 pipeSegments），沿历史管网走线绘制 */
    pipeSegments?: GisPipeSegment[]
    /**
     * 爆管推演结果（/api/emergency/active 的 simulation）。
     * 有值时叠加应急管段图层，并把业务管段压暗成背景。
     */
    emergency?: BurstSimulateResponse | null
    /** 底图类型：img 影像 / vec 矢量（看城市建筑）/ grid 程序化网格 */
    baseMap?: BaseMapKind
    showDevices?: boolean
    showLeaks?: boolean
    showPipes?: boolean
    /** 是否自动巡航（缓慢环绕） */
    autoRotate?: boolean
    /**
     * 真实管网是否用立体管渲染。
     *   true  = PolylineVolume 扫掠圆截面，是**有体积的圆柱**（放大能看出圆管）
     *   false = PolylineGeometry 像素宽线条，是**没有体积的带子**（远景更"轻"）
     * 两者着色口径完全一致（都按规则分四档 + per-instance color）。
     */
    pipe3d?: boolean
    /**
     * 管段接口是否请求失败（后端未启动 / 网络异常）。
     * 用于把"后端挂了取不到"和"接口通了但库里确实没数据"两种情况区分开，
     * 否则两者都会显示成"暂未取到管段数据"，排查时容易被误导。
     */
    pipeLoadFailed?: boolean
  }>(),
  {
    groundAlpha: 1,
    devices: () => [],
    telemetry: () => [],
    leakPoints: () => [],
    acousticDemo: null,
    pipeSegments: () => [],
    emergency: null,
    baseMap: 'img',
    showDevices: true,
    showLeaks: true,
    showPipes: true,
    autoRotate: false,
    pipe3d: true,
    pipeLoadFailed: false,
  },
)

const emit = defineEmits<{
  (e: 'status', payload: { level: 'info' | 'ok' | 'error'; text: string }): void
  /** 真实管网规模（加载完成后报给父组件，用于场景条 / 图例文案） */
  (e: 'network', payload: { segments: number; nodes: number }): void
  /**
   * 管段监测点 + 风险预警，一次性报给父组件。
   *
   * 预警清单（alerts）在这里顺带上报 —— 它和监测点同源，都来自
   * `/gis/DemoPipes.geojson` 的 7288 段台账，不需要另起接口或 WebSocket：
   * 管网一加载完这份清单就是**终态**（管段静态属性，不随时间变），
   * 所以只在这一个事件里发一次，父组件存下来即可。
   */
  (e: 'monitors', payload: {
    total: number
    ledgerTotal: number
    pipes: { bh: string; road: string; pressure: number; flow: number }[]
    /** 预警管段（三条规则筛出，按风险倒序，全量） */
    alerts: RealPipeAlert[]
  }): void
}>()

const containerRef = ref<HTMLDivElement | null>(null)

let viewer: Cesium.Viewer | null = null
let rotateTimer: ReturnType<typeof setInterval> | null = null

/** 业务要素叠加层（每次数据变化整体重建） */
let deviceEntities: Cesium.Entity[] = []
let leakEntities: Cesium.Entity[] = []
/** 声学落点前端演示的实体（默认不生成） */
let acousticDemoEntities: Cesium.Entity[] = []
/** 业务管段（沿真实管网走线的折线） */
let pipeEntities: Cesium.Entity[] = []
/** 应急管段（爆管推演结果，同样沿真实管网走线） */
let emergencyEntities: Cesium.Entity[] = []
/** 真实管网（DemoPipes.geojson，7288 段）批量构建的管线原语 */
let netPrimitive: Cesium.Primitive | null = null

const TD_KEY = (import.meta.env.VITE_TIANDITU_KEY ?? '').trim()

/**
 * 噪声异常指示圆贴地绘制的高度（略抬 0.5m 避免与球面 z-fighting）。
 * 它描述的是"地面附近哪台噪声仪在响"，语义上属于地面测点，所以不埋到地下。
 */
const OVERLAY_HEIGHT = 0

/**
 * 传感器标记的离地高度（米）。
 *
 * 为什么标记不放在管道中心线上：管道本身有 1~2 m 管径，把标记放在中心线上会被
 * 埋进管体里、被深度测试剔掉（实测就是完全看不见）。所以标记抬到地面之上，
 * 再用一根立管连回管点 —— 既保证读数任何视角都能看到，
 * 又能一眼看清这台传感器接在哪根管子上。
 */
const DEVICE_MARKER_HEIGHT = 2

Cesium.Ion.defaultAccessToken = '' // 不使用任何 Cesium Ion 资源，避免引入非合规底图

/** 天地图 WMTS 地址模板（{s} 由 Cesium 按 subdomains 替换） */
const TD_BASE = 'https://t{s}.tianditu.gov.cn'
function tdUrl(layer: string) {
  return (
    `${TD_BASE}/${layer}_w/wmts?service=wmts&request=GetTile&version=1.0.0` +
    `&LAYER=${layer}&tileMatrixSet=w&TileMatrix={TileMatrix}&TileRow={TileRow}` +
    `&TileCol={TileCol}&style=default&format=tiles&tk=${TD_KEY}`
  )
}

function tdImagery(layer: 'img' | 'cia' | 'vec' | 'cva') {
  return new Cesium.WebMapTileServiceImageryProvider({
    url: tdUrl(layer),
    layer,
    style: 'default',
    format: 'tiles',
    tileMatrixSetID: 'w',
    subdomains: ['0', '1', '2', '3', '4', '5', '6', '7'],
    maximumLevel: 18,
  })
}

/**
 * 没配 key / 用户主动选"网格"时的兜底底图：程序化经纬网格。
 *
 * 为什么不是"就留一块纯黑"：那样地面不透明时整个场景是一片死黑，
 * 看起来像"地图没加载出来"，也没法判断管网落在哪。网格提供空间参照，
 * 且完全离线、零合规风险。
 */
function gridImagery() {
  return new Cesium.GridImageryProvider({
    cells: 6,
    color: Cesium.Color.fromCssColorString('#2E6FA8'),
    glowColor: Cesium.Color.fromCssColorString('#0B1A2B').withAlpha(0.35),
    glowWidth: 3,
    backgroundColor: Cesium.Color.fromCssColorString('#07182B'),
  })
}

/**
 * 压力 -> 颜色。
 *
 * 标定对齐「管网风险评估」页的 `MapViewEmbed.pressureColor`：
 * 把 **0.05 ~ 0.60 MPa** 映射到 0~1，再走 蓝→绿→黄→红 四段渐变。
 *
 * ⚠ 为什么不再按 `v / 1.6` 三档分色（旧实现）：本数据集压力只落在
 * **0.18 ~ 0.55 MPa**，除以 1.6 后 t 全在 0.11~0.34 —— 于是
 * **5 段业务管段 + 56 个监测点圆点全部挤进最低色档 `#313695` 深蓝**，
 * 深蓝压在深色背景上等于隐形，颜色一点信息都没传达。
 *
 * ⚠ 2D 版 `/gis/map`（`components/gis/OlMapView.vue`）已经删掉，这里对齐
 * **还在产品里**的那一套：风险评估页的色标。
 */
function pressureColor(press: number | null | undefined): Cesium.Color {
  const t = Math.min(1, Math.max(0, ((press ?? 0) - 0.05) / 0.55))
  const stops: [number, [number, number, number]][] = [
    [0.0, [52, 152, 219]], // 低压 · 蓝
    [0.5, [46, 204, 113]], // 绿
    [0.75, [241, 196, 15]], // 黄
    [1.0, [231, 76, 60]], // 高压 · 红
  ]
  for (let i = 0; i < stops.length - 1; i++) {
    const [t0, c0] = stops[i]!
    const [t1, c1] = stops[i + 1]!
    if (t <= t1) {
      const k = t1 === t0 ? 0 : (t - t0) / (t1 - t0)
      return Cesium.Color.fromBytes(
        Math.round(c0[0] + (c1[0] - c0[0]) * k),
        Math.round(c0[1] + (c1[1] - c0[1]) * k),
        Math.round(c0[2] + (c1[2] - c0[2]) * k),
      )
    }
  }
  const last = stops[stops.length - 1]![1]
  return Cesium.Color.fromBytes(last[0], last[1], last[2])
}

// ---------------------------------------------------------------------------
// ---------------------------------------------------------------------------
// 真实管网：public/gis/DemoPipes.geojson（7288 段），真实坐标渲染
//
// 与「管网风险评估」页同一份数据源（库 risk_pipe 导出，EPSG:4490 经纬度），
// 按规则分四档着色，渲染在管线真实的地理位置。图结构（设备挂接 /
// 走线）见 utils/realPipeNet.ts。
// ---------------------------------------------------------------------------

/**
 * 线条模式的像素线宽。PolylineColorAppearance 按几何批渲染，宽度全场景统一。
 * 注意这是**屏幕像素**宽度 —— 与立体管模式（世界坐标半径）不是一回事。
 */
const REAL_PIPE_LINE_WIDTH = 2.5

/**
 * 真实管网的立体管半径（米）与截面边数。
 *
 * ⚠ 半径是**视觉夸张**的，不是真实管径：管网跨度约 8 km，真实 300 mm 的管子
 * 在这个尺度下不足 0.1 像素、根本看不见（这正是原先用像素宽线条的原因，
 * 那时固定 2.5 px）。4 m 半径 ≈ 8 m 直径，在默认视角下约 2 像素，
 * 与原来的线条观感相当；放大后则能看到圆管体积。
 *
 * 边数取 8 而不是 12：7288 段 × 平均 2.32 顶点 → 12 边约 23 万三角形、
 * 8 边约 15 万。两者对 GPU 都不算事，但 8 边已足够看不出棱角，
 * 且截面点少 1/3，几何构建（Web Worker）更快。
 */
const REAL_PIPE_TUBE_RADIUS_M = 4
const REAL_PIPE_TUBE_SIDES = 8

/** 真实管网规模统计与包围盒，用于相机定位与界面文案 */
let pipeStats = { segments: 0, nodes: 0 }
let netBounds: RealPipeNet['bounds'] | null = null

/**
 * 拉起真实管网（geojson 解析 + 建图 + 设备吸附，见 utils/realPipeNet.ts），
 * 并把规模报给父组件用于场景条 / 图例文案。
 */
async function loadPipeNet() {
  const loaded = await loadRealPipeNet()
  if (loaded) {
    netBounds = loaded.bounds
    pipeStats = { ...loaded.stats }
    emit('network', { segments: pipeStats.segments, nodes: pipeStats.nodes })
  } else {
    netBounds = null
    pipeStats = { segments: 0, nodes: 0 }
    emit('network', { segments: 0, nodes: 0 })
  }
}

/**
 * 把真实管网构建成一条批量渲染的 Cesium 管线原语。
 *
 * 7288 段合并为**一个** Primitive（几何实例 × N + 一种外观），
 * 每条管线按规则分四档着色（utils/riskLevel.ts）。`asynchronous: true` 让几何构建进 Web Worker，
 * 不阻塞主线程。
 *
 * ## 两种模式（props.pipe3d）
 *
 * **立体管（默认）**：把圆截面沿折线扫掠成 PolylineVolume，每根管都有真实的
 * 圆柱体积 —— 放大能看出圆管、前后遮挡关系正确。
 * 注意 Cesium **没有** `PolylineVolumeColorAppearance`，所以颜色要走
 * per-instance color：配 `PerInstanceColorAppearance` +
 * `ColorGeometryInstanceAttribute`，且 geometry 的 vertexFormat 必须是
 * `PerInstanceColorAppearance.VERTEX_FORMAT`，否则属性对不上、着色器链接失败
 * （整个管网直接不显示）。
 *
 * **线条**：PolylineGeometry 的宽度是**屏幕像素**，几何上是一张没有体积的带子 ——
 * 远景更"轻"、几何量几乎为零，但平视时像扁线，放大也不会变成管子。
 * 供大屏在低配机器上降级、或做 A/B 对比用。
 */
async function loadPipeNetwork() {
  if (!viewer) return
  if (netPrimitive) {
    viewer.scene.primitives.remove(netPrimitive)
    netPrimitive = null
  }
  const loaded = currentRealPipeNet()
  if (!loaded) return

  const use3d = props.pipe3d
  const shape = use3d ? tubeShape(REAL_PIPE_TUBE_RADIUS_M, REAL_PIPE_TUBE_SIDES) : null
  const instances: Cesium.GeometryInstance[] = []

  for (const p of loaded.pipes) {
    const color = Cesium.Color.fromCssColorString(p.color)
    // 埋深逐段取台账 BURDEP（缺失时 realPipeNet 已回退 -1.5 m）
    const positions = Cesium.Cartesian3.fromDegreesArrayHeights(
      p.line.flatMap(([lng, lat]) => [lng, lat, p.depthM]),
    )
    instances.push(
      new Cesium.GeometryInstance({
        geometry: use3d
          ? new Cesium.PolylineVolumeGeometry({
              polylinePositions: positions,
              shapePositions: shape!,
              vertexFormat: Cesium.PerInstanceColorAppearance.VERTEX_FORMAT,
            })
          : new Cesium.PolylineGeometry({
              positions,
              width: REAL_PIPE_LINE_WIDTH,
              colors: p.line.map(() => color),
              colorsPerVertex: true,
              arcType: Cesium.ArcType.NONE,
            }),
        // 线条模式颜色走几何自带顶点色，立体管模式走 per-instance color
        ...(use3d
          ? { attributes: { color: Cesium.ColorGeometryInstanceAttribute.fromColor(color) } }
          : {}),
      }),
    )
  }

  const primitive = viewer.scene.primitives.add(
    new Cesium.Primitive({
      geometryInstances: instances,
      appearance: use3d
        // flat: false = 用顶点法线做平滑着色（管子看着是圆的）；
        // flat: true 会按面法线渲染，管壁会出现明显棱面
        ? new Cesium.PerInstanceColorAppearance({ flat: false, translucent: false })
        : new Cesium.PolylineColorAppearance({ translucent: false }),
      asynchronous: true,
    }),
  )
  primitive.show = props.showPipes
  netPrimitive = primitive
}

/** 真实管网包围球：用于相机定位与"重置视角" */
function computePipeBounds(): { center: Cesium.Cartesian3; radius: number } | null {
  if (!netBounds) return null

  const { lngMin, lngMax, latMin, latMax } = netBounds
  const center = Cesium.Cartesian3.fromDegrees((lngMin + lngMax) / 2, (latMin + latMax) / 2, 0)
  const corners = [
    Cesium.Cartesian3.fromDegrees(lngMin, latMin, 0),
    Cesium.Cartesian3.fromDegrees(lngMax, latMin, 0),
    Cesium.Cartesian3.fromDegrees(lngMin, latMax, 0),
    Cesium.Cartesian3.fromDegrees(lngMax, latMax, 0),
  ]
  const radius = Math.max(...corners.map((c) => Cesium.Cartesian3.distance(center, c)))
  return { center, radius }
}

// ---------------------------------------------------------------------------
// 设备落点：直接落到它在 pipe_topology 里的真实管点上
// ---------------------------------------------------------------------------

/** 应用地面透明度：球面 + 影像层一起调，0 时彻底关掉球体 */
function applyGroundAlpha(a: number) {
  if (!viewer) return
  const globe = viewer.scene.globe
  const base = Cesium.Color.fromCssColorString('#0B1A2B')

  if (a <= 0.02) {
    // 地面完全消失：球体关掉，管道直接悬在深色背景上
    globe.show = false
    viewer.scene.backgroundColor = Cesium.Color.fromCssColorString('#04101E')
    return
  }

  globe.show = true
  viewer.scene.backgroundColor = Cesium.Color.fromCssColorString('#04101E')
  globe.baseColor = Cesium.Color.fromAlpha(base, a)

  // 影像层（若接了天地图）跟着一起透
  for (let i = 0; i < viewer.imageryLayers.length; i++) {
    viewer.imageryLayers.get(i).alpha = a
  }

  // 球面半透明：这就是"地面透明、露出地下管网"的关键
  globe.translucency.enabled = a < 0.995
  globe.translucency.frontFaceAlpha = a
}

/**
 * 切换底图图层。会清空现有影像层后重新加载。
 *
 * 天地图三选一（都需要 VITE_TIANDITU_KEY）：
 *   img  影像底图 + 影像注记 —— 看真实楼顶/地表
 *   vec  矢量底图 + 矢量注记 —— 看建筑轮廓与路网，深色大屏更清晰
 *   grid 程序化经纬网格 —— 无需 key，完全离线
 *
 * 没有 key 时无论选哪个都会退到网格，并提示去配 key。
 */
function applyBaseMap(kind: string) {
  if (!viewer) return
  viewer.imageryLayers.removeAll()

  const wantGrid = kind === 'grid' || !TD_KEY
  if (wantGrid) {
    viewer.imageryLayers.addImageryProvider(gridImagery())
    emit('status', {
      level: 'info',
      text: TD_KEY
        ? '当前底图：程序化经纬网格'
        : '底图未接入：当前为程序化经纬网格（配置 VITE_TIANDITU_KEY 后切换为天地图）',
    })
    applyGroundAlpha(props.groundAlpha)
    return
  }

  try {
    const [base, label] = kind === 'vec' ? (['vec', 'cva'] as const) : (['img', 'cia'] as const)
    const baseLayer = viewer.imageryLayers.addImageryProvider(tdImagery(base))
    viewer.imageryLayers.addImageryProvider(tdImagery(label))
    // 压暗 + 降饱和：卫星影像是很亮的，不压暗的话前方深色数据面板会"发灰"、
    // 文字对比度掉下来（实测过 0.82 仍然偏亮，这里再压一档）
    baseLayer.brightness = 0.7
    baseLayer.saturation = 0.85
    emit('status', {
      level: 'ok',
      text: kind === 'vec' ? '天地图矢量底图已接入（建筑轮廓 + 路网）' : '天地图影像底图已接入',
    })
  } catch (err) {
    emit('status', { level: 'error', text: `天地图加载失败：${(err as Error)?.message ?? err}` })
    viewer.imageryLayers.addImageryProvider(gridImagery())
  }

  // imageryLayers.removeAll() 会把之前设置的 alpha 一起清掉，必须重放透明度
  applyGroundAlpha(props.groundAlpha)
}

function clearOverlays(list: Cesium.Entity[]) {
  if (!viewer) return
  for (const e of list) viewer.entities.remove(e)
  list.length = 0
}

/** 匹配设备号（HZ01-IN / HZ01-TA / HZ01-NO 这类） */
const DEVICE_ID_RE = /[A-Z]{2}\d{2}-[A-Z]{2}/g

/**
 * 业务/应急管段用「套管」形式绘制（polylineVolume），而不是 polyline。
 *
 * 为什么不用 polyline：它的 `width` 依赖 GPU 的 ALIASED_LINE_WIDTH_RANGE ——
 * 实测无头 SwiftShader 环境下只有 [1,1]，线被降级成 1px，再被半透明地面一冲就看不见；
 * 而且贴地细线还有深度精度问题。改用半径 5m 的实体套管（比真实管网的 2.5px
 * 细线醒目一圈，突出"这是业务选中的管段"），
 * 套在管网外面：宽度由几何决定，任何渲染环境下都稳定可见，
 * 埋深与管网一致 —— 地面不透明时同样被遮住，调透地面才看得见。
 */
const OVERLAY_TUBE_RADIUS_M = 5

/** 套管截面：半径 radiusM 的正 sides 边形（默认十二边形，够圆） */
function tubeShape(radiusM: number, sides = 12): Cesium.Cartesian2[] {
  const points: Cesium.Cartesian2[] = []
  for (let i = 0; i < sides; i++) {
    const angle = (i / sides) * Math.PI * 2
    points.push(new Cesium.Cartesian2(Math.cos(angle) * radiusM, Math.sin(angle) * radiusM))
  }
  return points
}

/**
 * 噪声异常指示点落位。
 *
 * 后端是按**旧的**设备逻辑坐标插值算出 `leakPoint.lng/lat` 的；设备改挂
 * 真实管网节点后这些坐标已失效。这里把该点在旧 A-B 连线上的投影比例 t 求出来，
 * 再套用到 A、B 两台设备**新**的节点位置上，保住「落在两台噪声仪之间」
 * 这个语义，避免指示圈跑到管网边缘去。
 */
function leakCoord(p: LeakPoint): [number, number] {
  const ids = [...new Set(`${p.leakId ?? ''} ${p.pipeSegment ?? ''}`.match(DEVICE_ID_RE) ?? [])]
  const byId = new globalThis.Map(props.devices.map((d) => [d.deviceId, d]))
  const anchored = ids
    .map((id) => byId.get(id))
    .filter((d): d is DeviceResponse => !!d)
    .map((d) => ({
      now: realResolveDevicePlacement(d.zoneId, d.deviceId)
        ?? resolveDeviceCoordinate(d.zoneId, d.deviceId),
      old: resolveDeviceCoordinate(d.zoneId, d.deviceId),
    }))
  if (anchored.length === 0) return realNearestNode(p.lng, p.lat) ?? [p.lng, p.lat]
  if (anchored.length === 1) return anchored[0].now

  const [a, b] = anchored
  const dx = b.old[0] - a.old[0]
  const dy = b.old[1] - a.old[1]
  const span = dx * dx + dy * dy
  let t = 0.5
  if (span > 1e-18) {
    t = Math.min(1, Math.max(0, ((p.lng - a.old[0]) * dx + (p.lat - a.old[1]) * dy) / span))
  }
  return [a.now[0] + (b.now[0] - a.now[0]) * t, a.now[1] + (b.now[1] - a.now[1]) * t]
}

/**
 * 重建业务管段图层（沿真实管网走线的折线）。
 *
 * 走线取两端设备在真实管网上的 BFS 最短路径（utils/realPipeNet.ts），
 * 拿不到映射时退回两端直线。业务管段没有逐段埋深，统一取默认 1.5 m
 * （真实管网按台账 BURDEP 逐段取），所以地面不透明时同样被遮住 ——
 * 调透地面才看得见，与"管道埋在地下"的物理直觉一致。
 */
function rebuildPipeOverlay() {
  if (!viewer) return
  clearOverlays(pipeEntities)
  if (!props.showPipes || !props.pipeSegments.length) return

  const readings = new globalThis.Map<string, DeviceReading>()
  for (const r of props.telemetry) readings.set(r.deviceId, r)

  // 推演进行中 → 业务管段压暗成背景，把视觉重心让给应急着色
  // （应急的红 #dc2626 / 琥珀 #d97706 与业务管段的红 #d73027 / 琥珀 #fdae61 几乎同色，
  //   两层同时高饱和就分不出哪条是爆管了。2D 一张图是同一套处理。）
  // 采集整体停摆（读数全部过期）时同样压暗：否则三维管线会继续显示**冻结的压力配色**，
  // 看起来像数据还在流动。
  const muted = !!props.emergency
    || allReadingsStale((props.devices ?? []).map((d) => d.deviceId), readings)

  for (const seg of props.pipeSegments) {
    const route = realDeviceRoute(seg.fromNode, seg.toNode)
    const line: [number, number][] = route.length >= 2
      ? route
      : (() => {
          const ends = realResolveSegmentEnds(
            seg.fromNode,
            seg.toNode,
            [seg.fromLng, seg.fromLat],
            [seg.toLng, seg.toLat],
          )
          return [ends.from, ends.to]
        })()
    if (line.length < 2) continue

    const fromReading = readings.get(seg.fromNode)
    const toReading = readings.get(seg.toNode)
    const press = seg.avgPress ?? fromReading?.avgPress ?? toReading?.avgPress ?? null

    pipeEntities.push(
      viewer.entities.add({
        polylineVolume: {
          positions: Cesium.Cartesian3.fromDegreesArrayHeights(
            line.flatMap(([lng, lat]) => [lng, lat, -DEFAULT_BURIAL_DEPTH_M]),
          ),
          shape: tubeShape(OVERLAY_TUBE_RADIUS_M),
          material: muted
            ? Cesium.Color.fromCssColorString('#788498').withAlpha(0.5)
            : pressureColor(press),
        },
      }),
    )
  }
}

/**
 * 重建应急管段图层（爆管推演结果）。
 *
 * 与 2D 一张图同一套语义：
 *   BURST    红色粗实线 —— 爆管损坏管段
 *   OUTAGE   琥珀虚线   —— 停水管段（两端都断水）
 *   ISOLATED 灰蓝虚线   —— 关阀隔离管段
 * 走线同样取两端设备在真实管网上的 BFS 路径，埋深与管网一致，
 * 所以地面不透明时会被正常遮住 —— 调透地面才看得见。
 */
function rebuildEmergencyOverlay() {
  if (!viewer) return
  clearOverlays(emergencyEntities)
  const result = props.emergency
  if (!props.showPipes || !result?.affectedSegments?.length) return

  for (const seg of result.affectedSegments) {
    // 虚拟水源管段（SYN-SRC-*）不画：它是 NetworkTopologyLoader 加载时合成的、
    // 不在 pipe_topology 里，落到地图上只能拿分区中心兜底，画出来是一条位置没有
    // 意义的短线。「进水总阀已关」这条信息由抽屉里的关阀清单承载。
    if (seg.fromNode.toUpperCase().startsWith('SRC-')
        || seg.toNode.toUpperCase().startsWith('SRC-')) {
      continue
    }

    const route = realDeviceRoute(seg.fromNode, seg.toNode)
    const line: [number, number][] = route.length >= 2
      ? route
      : (() => {
          const ends = realResolveSegmentEnds(
            seg.fromNode,
            seg.toNode,
            realResolveDevicePlacement(seg.zoneId, seg.fromNode)
              ?? resolveDeviceCoordinate(seg.zoneId, seg.fromNode),
            realResolveDevicePlacement(seg.zoneId, seg.toNode)
              ?? resolveDeviceCoordinate(seg.zoneId, seg.toNode),
          )
          return [ends.from, ends.to]
        })()
    if (line.length < 2) continue

    // 三种状态靠颜色区分：爆管=红 / 停水=琥珀 / 关阀隔离=灰蓝。
    // 这里不能用虚线材质 —— PolylineDashMaterialProperty 需要 v_polylineAngle varying，
    // 而 polylineVolume 不生成它，套上去会直接让着色器链接失败、整个场景报错停渲染。
    let color = Cesium.Color.fromCssColorString('#d97706')
    if (seg.status === 'BURST') {
      color = Cesium.Color.fromCssColorString('#dc2626')
    } else if (seg.status === 'ISOLATED') {
      color = Cesium.Color.fromCssColorString('#64748b')
    }

    emergencyEntities.push(
      viewer.entities.add({
        polylineVolume: {
          positions: Cesium.Cartesian3.fromDegreesArrayHeights(
            line.flatMap(([lng, lat]) => [lng, lat, -DEFAULT_BURIAL_DEPTH_M]),
          ),
          // 爆管段套管略粗一圈，与停水/隔离段拉开层次
          shape: tubeShape(seg.status === 'BURST'
            ? OVERLAY_TUBE_RADIUS_M + 2
            : OVERLAY_TUBE_RADIUS_M),
          material: color,
        },
      }),
    )
  }
}

/**
 * 重建监测点图层。
 *
 * 设备台账在本项目里是「管段视角」——每条管段就是一条台账记录。
 * 监测点从真实管网**确定性采样**台账管段（8×8 网格，每格取一条管道的
 * 中点，见 utils/realPipeNet.ts），标记直接显示**该管段自身**的运行
 * 压力（与台账行内同源同值），颜色按压力着色（红=高 蓝=低）。
 */
function rebuildDeviceOverlay() {
  if (!viewer) return
  clearOverlays(deviceEntities)
  if (!props.showDevices) return

  const points = currentRealPipeNet()?.monitorPoints ?? []

  for (const mp of points) {
    const color = pressureColor(mp.pressure)

    // ---- 标记：立在地面之上，显示该管段的运行压力（台账同源数值）----
    deviceEntities.push(
      viewer.entities.add({
        position: Cesium.Cartesian3.fromDegrees(mp.lng, mp.lat, DEVICE_MARKER_HEIGHT),
        point: {
          pixelSize: 13,
          color,
          outlineColor: Cesium.Color.WHITE,
          outlineWidth: 3,
        },
        label: {
          text: mp.pressure.toFixed(2),
          font: '600 12px sans-serif',
          fillColor: Cesium.Color.WHITE,
          outlineColor: Cesium.Color.fromCssColorString('#04101E'),
          outlineWidth: 3,
          style: Cesium.LabelStyle.FILL_AND_OUTLINE,
          pixelOffset: new Cesium.Cartesian2(0, -18),
          // 标签豁免深度测试：大屏的核心信息是"哪段管段压力多少"，不该被任何几何挡住
          disableDepthTestDistance: Number.POSITIVE_INFINITY,
        },
      }),
    )

    // ---- 立管：从标记垂直下到管点，一眼看清这个监测点接在哪根管子上。
    //      管道埋深约 1.5 m，地面不透明时立管会被正常遮住（符合物理直觉）。
    //      所以再在管点处放一个小锚球（椭球），地面半透/全透时一眼能看见。----
    deviceEntities.push(
      viewer.entities.add({
        polyline: {
          positions: Cesium.Cartesian3.fromDegreesArrayHeights([
            mp.lng, mp.lat, DEVICE_MARKER_HEIGHT,
            mp.lng, mp.lat, -DEFAULT_BURIAL_DEPTH_M,
          ]),
          // 加宽 + 实体线 + 满不透明度：默认地面下管线不可见，立管是唯一能看见的"连接"
          width: 2.5,
          material: color.withAlpha(0.95),
        },
      }),
    )
    // ---- 锚点：管点处的实心圆点 + 颜色描边。depthTest 关掉 → 地面再厚也透得出来。
    //      让"监测点长在管道上"在任何视角、任何地面透明度下都能一眼看到。----
    deviceEntities.push(
      viewer.entities.add({
        position: Cesium.Cartesian3.fromDegrees(mp.lng, mp.lat, -DEFAULT_BURIAL_DEPTH_M),
        point: {
          pixelSize: 12,
          color: color.withAlpha(0.85),
          outlineColor: Cesium.Color.fromCssColorString('#ffffff'),
          outlineWidth: 2,
          disableDepthTestDistance: Number.POSITIVE_INFINITY,
        },
      }),
    )
  }
}

function rebuildLeakOverlay() {
  if (!viewer) return
  clearOverlays(leakEntities)
  if (!props.showLeaks) return

  for (const p of props.leakPoints) {
    // 噪声异常指示点见 leakCoord：把后端按旧坐标算出的插值比例，套用到两台设备
    // 新的节点位置上，与吸附后的设备/管段保持一致
    const [lng, lat] = leakCoord(p)
    leakEntities.push(
      viewer.entities.add({
        position: Cesium.Cartesian3.fromDegrees(lng, lat, OVERLAY_HEIGHT),
        ellipse: {
          semiMajorAxis: Math.max(p.errorRadiusM, 1),
          semiMinorAxis: Math.max(p.errorRadiusM, 1),
          material: Cesium.Color.fromCssColorString('#ff4d4f').withAlpha(0.22),
          outline: true,
          outlineColor: Cesium.Color.fromCssColorString('#ff4d4f'),
          outlineWidth: 2,
          height: 0.5,
        },
      }),
    )
    leakEntities.push(
      viewer.entities.add({
        position: Cesium.Cartesian3.fromDegrees(lng, lat, OVERLAY_HEIGHT),
        point: {
          pixelSize: 13,
          color: Cesium.Color.fromCssColorString('#ff4d4f'),
          outlineColor: Cesium.Color.WHITE,
          outlineWidth: 2,
          disableDepthTestDistance: Number.POSITIVE_INFINITY,
        },
        label: {
          text: '噪',
          font: '500 11px sans-serif',
          fillColor: Cesium.Color.WHITE,
          style: Cesium.LabelStyle.FILL,
          pixelOffset: new Cesium.Cartesian2(0, 0),
          disableDepthTestDistance: Number.POSITIVE_INFINITY,
        },
      }),
    )
  }
}

/**
 * 声学落点演示层（默认关闭）：在两台噪声记录仪的连线上按固定比例插一个青绿点。
 * 纯几何示意，不读取任何时延/波形数据。
 */
function rebuildAcousticDemoOverlay() {
  if (!viewer) return
  clearOverlays(acousticDemoEntities)
  const demo = props.acousticDemo
  if (!demo) return
  const a = realResolveDevicePlacement(demo.zoneId, demo.sensorA)
    ?? resolveDeviceCoordinate(demo.zoneId, demo.sensorA)
  const b = realResolveDevicePlacement(demo.zoneId, demo.sensorB)
    ?? resolveDeviceCoordinate(demo.zoneId, demo.sensorB)
  if (!a || !b) return

  const t = Math.min(1, Math.max(0, demo.ratio))
  const lng = a[0] + (b[0] - a[0]) * t
  const lat = a[1] + (b[1] - a[1]) * t
  const color = Cesium.Color.fromCssColorString('#0e9384')

  acousticDemoEntities.push(
    viewer.entities.add({
      polyline: {
        positions: Cesium.Cartesian3.fromDegreesArrayHeights([
          a[0], a[1], OVERLAY_HEIGHT,
          b[0], b[1], OVERLAY_HEIGHT,
        ]),
        width: 2,
        material: new Cesium.PolylineDashMaterialProperty({ color }),
        depthFailMaterial: new Cesium.PolylineDashMaterialProperty({ color }),
      },
    }),
  )
  acousticDemoEntities.push(
    viewer.entities.add({
      position: Cesium.Cartesian3.fromDegrees(lng, lat, OVERLAY_HEIGHT),
      point: {
        pixelSize: 11,
        color,
        outlineColor: Cesium.Color.WHITE,
        outlineWidth: 2,
        disableDepthTestDistance: Number.POSITIVE_INFINITY,
      },
      label: {
        text: '声学落点演示（非实测）',
        font: '500 11px sans-serif',
        fillColor: Cesium.Color.WHITE,
        showBackground: true,
        backgroundColor: color.withAlpha(0.6),
        pixelOffset: new Cesium.Cartesian2(0, -22),
        disableDepthTestDistance: Number.POSITIVE_INFINITY,
      },
    }),
  )
}

/** 自动巡航的轨道参数：绕管网包围球中心做水平环绕 */
const orbit = {
  center: null as Cesium.Cartesian3 | null,
  heading: 0,
  pitch: Cesium.Math.toRadians(-48),
  range: 300,
}

/** 按当前轨道参数把相机放到位（lookAt 是以某点为中心的环绕，正好适合巡航） */
function applyOrbit() {
  if (!viewer || !orbit.center) return
  viewer.camera.lookAt(
    orbit.center,
    new Cesium.HeadingPitchRange(orbit.heading, orbit.pitch, orbit.range),
  )
}

/** 把相机对准管网包围球，并记下轨道参数供巡航/重置复用 */
function focusOnPipes(animated: boolean) {
  if (!viewer) return
  const bounds = computePipeBounds()

  if (bounds) {
    orbit.center = bounds.center
    orbit.range = Math.max(bounds.radius * 2.0, 500)
  } else {
    // 没有管段数据时退到演示区中心，底图与设备点位仍可用
    orbit.center = Cesium.Cartesian3.fromDegrees(DEFAULT_MAP_CENTER[0], DEFAULT_MAP_CENTER[1], 0)
    orbit.range = 1500
  }
  orbit.pitch = Cesium.Math.toRadians(-48)

  if (props.autoRotate) {
    applyOrbit()
    return
  }
  viewer.camera.lookAtTransform(Cesium.Matrix4.IDENTITY)
  viewer.camera.flyToBoundingSphere(new Cesium.BoundingSphere(orbit.center, orbit.range / 2), {
    duration: animated ? 1.8 : 0,
    offset: new Cesium.HeadingPitchRange(orbit.heading, orbit.pitch, orbit.range),
  })
}

/**
 * 自动巡航是否被"预警定位"临时挂起。
 *
 * 巡航靠 setInterval 每 60ms 调一次 `camera.lookAt(orbit.center)`，
 * 而定位用的是 `flyToBoundingSphere`（1.6s 动画）——两者同时在跑的话
 * lookAt 会每 60ms 把相机拽回全景，飞行动画等于没发生。
 * 所以点预警时挂起巡航，复位视角时恢复；不改 `autoRotate` prop，
 * 免得和父组件的开关状态对不上。
 */
let rotatePaused = false

function startRotate() {
  stopRotate()
  if (!viewer) return
  rotateTimer = setInterval(() => {
    if (!viewer || !orbit.center || rotatePaused) return
    orbit.heading += Cesium.Math.toRadians(0.09) // 约 1.5°/s，大屏常见的缓慢环绕
    applyOrbit()
  }, 60)
}

function stopRotate() {
  if (rotateTimer) {
    clearInterval(rotateTimer)
    rotateTimer = null
  }
  // 解除 lookAt 的参考点约束，否则用户没法自由拖动相机
  viewer?.camera.lookAtTransform(Cesium.Matrix4.IDENTITY)
}

/**
 * 把管网加载状态报给父组件。
 *
 * 注意：真实管网来自 `/gis/DemoPipes.geojson` 这个**静态文件**，不依赖后端；
 * 后端只影响设备（设备列表来自接口）。所以两者要分开表述，
 * 否则后端一挂就会误报成"管网加载失败"。
 */
function emitPipeStatus() {
  const loaded = pipeStats.segments > 0
  const bounds = computePipeBounds()
  let level: 'info' | 'ok' | 'error' = 'ok'
  let text: string

  if (loaded) {
    const parts = [`${pipeStats.segments} 段`, `${pipeStats.nodes} 个管点`]
    const monitorCount = currentRealPipeNet()?.monitorPoints.length ?? 0
    if (monitorCount) parts.push(`${monitorCount} 个管段监测点`)
    text =
      `真实管网已加载 · ${parts.join(' / ')}` +
      (bounds ? ` · 覆盖半径 ${Math.round(bounds.radius)} m` : '')
    if (props.pipeLoadFailed) {
      text += '（后端未响应，设备数据缺失）'
      level = 'error'
    }
  } else {
    text = '真实管网加载失败，请检查 public/gis/DemoPipes.geojson'
    level = 'error'
  }

  emit('status', { level, text })
}

onMounted(async () => {
  if (!containerRef.value) return
  emit('status', { level: 'info', text: '正在初始化三维场景…' })

  viewer = new Cesium.Viewer(containerRef.value, {
    infoBox: false,
    selectionIndicator: false,
    sceneModePicker: false,
    baseLayerPicker: false,
    navigationHelpButton: false,
    geocoder: false,
    homeButton: false,
    timeline: false,
    animation: false,
    fullscreenButton: false,
    vrButton: false,
    // 关地形：用椭球面，保证城市尺度的管网与底图对齐
    terrainProvider: new Cesium.EllipsoidTerrainProvider(),
    // 不加载任何默认底图（Cesium 默认会拉 Bing 影像，属合规红线；
    // 传 false = 不添加任何 imagery provider）
    baseLayer: false,
  })

  const scene = viewer.scene

  // 深色天幕
  if (scene.skyBox) scene.skyBox.show = false
  if (scene.skyAtmosphere) scene.skyAtmosphere.show = false
  scene.backgroundColor = Cesium.Color.fromCssColorString('#04101E')
  scene.globe.showGroundAtmosphere = false
  if (scene.sun) scene.sun.show = false
  if (scene.moon) scene.moon.show = false

  // 关键：让地面**真实遮挡**埋在地下 15m 的管网。
  //   true  → 地面不透明时管道被挡住，"地面透明度"滑块才有真实含义（剖开地面才看得见）
  //   false → 管道永远画在地面之上（原 cesium-digital-twin 的做法，透明与否都能看见）
  scene.globe.depthTestAgainstTerrain = true

  // 关掉 Cesium 自带版权条（天地图的署名由界面右下角单独给出）
  const credit = viewer.cesiumWidget.creditContainer as HTMLElement
  credit.style.display = 'none'

  applyBaseMap(props.baseMap)
  applyGroundAlpha(props.groundAlpha)

  // ---- 加载真实管网（来自 /gis/DemoPipes.geojson 静态文件，不依赖后端）----
  await loadPipeNet()
  await loadPipeNetwork()
  focusOnPipes(true)

  // 管段监测点 + 风险预警报给父组件（场景条文案 / 流量压力图 / 预警面板）
  emit('monitors', {
    total: currentRealPipeNet()?.monitorPoints.length ?? 0,
    ledgerTotal: pipeStats.segments,
    pipes: (currentRealPipeNet()?.monitorPoints ?? []).map((p) => ({
      bh: p.id,
      road: p.roadName,
      pressure: p.pressure,
      flow: p.flow,
    })),
    alerts: currentRealPipeNet()?.alerts ?? [],
  })

  emitPipeStatus()

  rebuildDeviceOverlay()
  rebuildPipeOverlay()
  rebuildEmergencyOverlay()
  rebuildLeakOverlay()
  rebuildAcousticDemoOverlay()
  if (props.autoRotate) startRotate()
})

onUnmounted(() => {
  stopRotate()
  viewer?.destroy()
  viewer = null
})

watch(() => props.groundAlpha, applyGroundAlpha)
watch(() => props.baseMap, (v) => applyBaseMap(v))
watch(() => props.showPipes, (v) => {
  if (netPrimitive) netPrimitive.show = v
  rebuildPipeOverlay()
  rebuildEmergencyOverlay()
})
watch(
  () => props.emergency,
  () => {
    // 推演开始/结束会改变业务管段要不要压暗，所以两层都要重建
    rebuildPipeOverlay()
    rebuildEmergencyOverlay()
  },
  { deep: true },
)
watch(
  () => [props.pipeSegments, props.telemetry],
  rebuildPipeOverlay,
  { deep: true },
)
// 监测点是管段静态属性（采样结果确定性），不随遥测变化，只在开关切换时重建
watch(() => props.showDevices, rebuildDeviceOverlay)
watch(() => props.pipeLoadFailed, emitPipeStatus)
// 立体管 / 线条切换：重建管网原语。**不动相机** —— 用户就是想在同一视角下
// 对比两种画法，切完跳回全景反而没法比。
watch(() => props.pipe3d, () => loadPipeNetwork())
watch(() => [props.leakPoints, props.showLeaks], rebuildLeakOverlay, { deep: true })
// 声学落点演示：默认 null（不演示），只有大屏上手动打开示例开关才会生成
watch(() => props.acousticDemo, rebuildAcousticDemoOverlay, { deep: true })
watch(
  () => props.autoRotate,
  (v) => {
    if (v) startRotate()
    else stopRotate()
  },
)

/** 预警联动：当前高亮管段的实体（同一时间只有一条） */
let highlightEntities: Cesium.Entity[] = []

/**
 * 定位并高亮指定管段（预警面板点击联动）。
 *
 * 相机飞到该管段的包围球上，并沿管线套一圈亮黄套管 + 打一个带编号的标签。
 * 找不到编号时静默返回（管网还没加载完时用户可能已经点了列表 ——
 * 不过那时 alerts 也还是空的，其实点不到）。
 */
function focusPipe(bh: string) {
  if (!viewer) return
  clearOverlays(highlightEntities)
  const pipe = currentRealPipeNet()?.pipes.find((p) => p.bh === bh)
  if (!pipe) return

  // 挂起巡航，否则 60ms 一次的 lookAt 会把飞行动画拽回去（见 rotatePaused）
  rotatePaused = true

  // 抬 0.5m 套在管网外面：与管网同一条线，不抬高会 z-fighting 闪成虚线
  const positions = Cesium.Cartesian3.fromDegreesArrayHeights(
    pipe.line.flatMap(([lng, lat]) => [lng, lat, pipe.depthM + 0.5]),
  )
  highlightEntities.push(
    viewer.entities.add({
      polylineVolume: {
        positions,
        // 比业务管段（5m）再粗一圈，保证在彩色管网里一眼认出"就是这条"
        shape: tubeShape(OVERLAY_TUBE_RADIUS_M + 3),
        material: Cesium.Color.fromCssColorString('#FFC700'),
      },
    }),
  )

  // 标签挂在管段中点：预警管段往往很短，飞近后只剩一个小黄块，
  // 没有编号的话演示时说不清"飞到的是哪条"
  const mid = pipe.line[Math.floor(pipe.line.length / 2)]
  highlightEntities.push(
    viewer.entities.add({
      position: Cesium.Cartesian3.fromDegrees(mid[0], mid[1], pipe.depthM + DEVICE_MARKER_HEIGHT),
      label: {
        text: `预警管段 ${pipe.bh}`,
        font: '600 13px sans-serif',
        fillColor: Cesium.Color.fromCssColorString('#FFC700'),
        outlineColor: Cesium.Color.fromCssColorString('#04101E'),
        outlineWidth: 3,
        style: Cesium.LabelStyle.FILL_AND_OUTLINE,
        pixelOffset: new Cesium.Cartesian2(0, -16),
        // 标签豁免深度测试：地面不透明时也必须能看见
        disableDepthTestDistance: Number.POSITIVE_INFINITY,
      },
    }),
  )

  const sphere = Cesium.BoundingSphere.fromPoints(positions)
  viewer.camera.flyToBoundingSphere(sphere, {
    duration: 1.6,
    // 下界留 500m：预警管段常常只有几十米，贴太近会看不到周围管网的走向，
    // 演示时反而说不清"这段管在整张网的什么位置"
    offset: new Cesium.HeadingPitchRange(0, Cesium.Math.toRadians(-45), Math.max(sphere.radius * 5, 500)),
  })

  emit('status', {
    level: 'ok',
    text: `已定位管段 ${pipe.bh} · 黄色高亮，点「复位视角」返回全景`,
  })
}

defineExpose({
  resetView() {
    rotatePaused = false
    focusOnPipes(true)
    emit('status', { level: 'ok', text: '视角已复位到管网全景' })
  },
  focusPipe,
})
</script>

<template>
  <div ref="containerRef" class="pipe-scene" />
</template>

<style scoped>
.pipe-scene {
  width: 100%;
  height: 100%;
  background: #04101e;
}

/* 关掉 Cesium 默认的版权条占位 */
.pipe-scene :deep(.cesium-widget-credits) {
  display: none !important;
}
</style>
