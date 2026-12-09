<script setup lang="ts">
/**
 * 管网地图视图（管网管道 shapefile 直驱）。
 *
 * 数据流：
 *   1. onMounted → fetch public/gis/DemoPipes.{shp,dbf}
 *   2. shapefile 库解析 + proj4 反算 CGCS2000_Local_Hechuan → WGS84 经纬度
 *   3. 按管径/状态/压力/流量构造 L7 LineLayer（管道）
 *   4. 按管径/状态构造 L7 PointLayer（管道中点采样点），点击弹窗
 *
 * 删除的硬编码元素（shp 数据里没有的点位设施）：
 *   - 闸阀/消防栓/水表/排气阀等点位 FACILITIES（418 条）
 *   - 故障段 FAULTS（用规则分 / 风险等级体现风险，无需额外覆盖层）
 *
 * 维修工视角扩展：
 *   - 右上角管段查询框：按 BH / ID 模糊匹配
 *   - 路由 ?pipe=xxx 进入时自动定位、居中、弹窗属性
 *   - 品红虚线"当前管段"高亮覆盖层
 */
import { computed, onMounted, onUnmounted, ref, shallowRef, watch } from 'vue'
import { useRoute } from 'vue-router'
import { HeatmapLayer, LineLayer, PointLayer, RasterLayer, Scene } from '@antv/l7'
import { Map } from '@antv/l7-maps'
import { Popup } from '@antv/l7-component'

import {
  loadPipesFromGeoJson,
  type PipeCreateResult,
  type PipeFeature,
  type PipeGeometryUpdateResult,
  type PipeLoadResult,
  type PipeMergeResult,
  type PipeProps,
  type PipeSplitResult,
} from '@/api/gis'
import {
  RISK_LEVELS,
  RISK_LEVEL_COLORS,
  RISK_LEVEL_RANGES,
  riskColorOf,
  riskLevelOf,
} from '@/utils/riskLevel'
import type { PriorityItem } from '@/api/risk'
import { probeBasemap, tileUrlAt } from '@/utils/basemap'
import { useAuthStore } from '@/stores/auth'
import PipeGeomEditor from './PipeGeomEditor.vue'

// hazardHeat: 叠加「事故 / 维护」历史问题热力图
// minimal:    只留地图画布，隐藏搜索条 / 控制面板 / 图例（嵌到别的页面时用）
const props = withDefaults(defineProps<{ hazardHeat?: boolean; minimal?: boolean; assessmentRows?: PriorityItem[]; assessmentYear?: number }>(), {
  hazardHeat: false,
  minimal: false,
})

// 嵌入场景下向父组件广播选中的管段；不影响独立页使用
const emit = defineEmits<{
  (e: 'pipe-selected', payload: { id?: number; bh?: string } | null): void
  // 用户在管段 popup 里点了「显示更多」按钮，父组件据此弹窗展示完整属性表
  (e: 'show-detail', payload: { id?: number; bh?: string }): void
}>()

// 与数字孪生大屏共用环境配置，生产环境通过 .env.production.local 配置。
const TD_TK = (import.meta.env.VITE_TIANDITU_KEY ?? '').trim()

const assessmentSet = computed(()=>props.assessmentRows ? new Set(props.assessmentRows.map(p=>p.BH)) : null)
function inAssessment(p:PipeFeature){return !assessmentSet.value || assessmentSet.value.has(p.properties.bh)}
function visiblePipes(){return pipes.filter(p=>inAssessment(p)&&p.properties.diameter>=minDiameter.value&&p.properties.risk>=riskThreshold.value)}
function syncAssessment(){const values=new globalThis.Map(props.assessmentRows?.map(p=>[p.BH,p]));for(const p of pipes){const row=values.get(p.properties.bh);if(row){p.properties.risk=row.total;p.properties.riskLevel=row.level;if((row as any).age_years!=null)p.properties.pipeAge=(row as any).age_years}};applyDiameter()}
watch(()=>props.assessmentRows,syncAssessment)

// ============== 状态 ==============
const containerRef = ref<HTMLDivElement>()
const loading = ref(true)
const errorMsg = ref('')
const mapWarning = ref('')
const usingFallbackBasemap = ref(false)
const referenceBasemap = ref(true)
let applyBasemapMode: (() => void) | null = null
watch(referenceBasemap, () => applyBasemapMode?.())
let mapLoadTimer: ReturnType<typeof setTimeout> | null = null
let disposeBasemapCheck: (() => void) | null = null

const basemapStatus = ref<'local' | 'loading' | 'tianditu' | 'osm' | 'unavailable'>('local')
const basemapLabel = computed(() => ({ local: '脱敏管网图 · 本地显示', loading: '参考底图加载中', tianditu: '参考底图：天地图', osm: '参考底图：OpenStreetMap', unavailable: '参考底图不可用' })[basemapStatus.value])
const TDT_VEC = `https://t1.tianditu.gov.cn/DataServer?T=vec_w&X={x}&Y={y}&L={z}&tk=${TD_TK}`
const TDT_LABELS = `https://t1.tianditu.gov.cn/DataServer?T=cva_w&X={x}&Y={y}&L={z}&tk=${TD_TK}`
const OSM_TILES = 'https://tile.openstreetmap.org/{z}/{x}/{y}.png'

const totalCount = ref(0)
/** 几何版本（库导出文件头 geom_version），用于核对页面数据与库内几何是否同源 */
const geomVersion = ref<string | null>(null)
const center = ref<[number, number]>([109.757, 33.127])  // 由 bbox 计算
const zoom = ref(13)

const route = useRoute()
const auth = useAuthStore()

// 几何编辑（P2-5）：gis:edit 与只读看图分离，普通用户只能看
const sceneRef = shallowRef<any>(null)
const editingGeom = ref(false)
/** 几何编辑器处于绘制态：此时屏蔽地图点选管段，避免误选把编辑器重置 */
const geomDrawing = ref(false)
const canEditGeom = computed(() => !props.minimal && auth.hasPerm('api:gis:edit'))

// 显示图层 / 模式
const showPipes = ref(true)
// 'risk'   按规则分四档色（≥75/≥60/≥45，与后端 LevelRules 一致）
// 'pressure' 按 PRESS 渐变
// 'flow'  按 FLOW 渐变
// 'material' 按管材离散色
// 'age'   按管龄渐变（0 年绿 → 60 年以上深红）
const displayMode = ref<'risk' | 'pressure' | 'flow' | 'material' | 'age'>('risk')

// 危险因素过滤（0~100，按规则分显示大于该阈值的管道）
const riskThreshold = ref(0)

// 管段查询：顶部搜索框 + URL ?pipe=xxx 自动定位
const searchKeyword = ref('')
const currentPipe = ref<PipeFeature | null>(null)
const searchHint = ref('')

// 下拉候选：内存里 pipes 加载完后派生（label 给输入框值，id 给定位）
//   pipes 是普通变量（非响应式），用 version 触发 computed 重算
const pipesVersion = ref(0)
const pipeOptions = computed(() => {
  pipesVersion.value  // 建立依赖
  // 按 BH / ID 字典序排；管段很多时方便用户浏览
  return [...pipes]
    .sort((a, b) => {
      const ka = a.properties.bh || String(a.properties.id ?? '')
      const kb = b.properties.bh || String(b.properties.id ?? '')
      return ka.localeCompare(kb)
    })
    .map(p => ({
      id: p.properties.id,
      label: p.properties.bh || String(p.properties.id ?? ''),
      diameter: p.properties.diameter,
      roadName: p.properties.roadName,
    }))
})

// ============== L7 实例 ==============
let scene: Scene | null = null
let pipeLayer: LineLayer | null = null
let pressureLayer: LineLayer | null = null
let flowLayer: LineLayer | null = null
let riskLayer: LineLayer | null = null
let highlightLayer: LineLayer | null = null
/** Shift 悬停预选层：青色光晕，鼠标移到管段上即出现，点击选中 */
let hoverLayer: LineLayer | null = null
let hoveredPipeId: number | null = null
/** 当前鼠标下方的管段：Shift 后按下时无需再动鼠标也能立刻预选 */
let lastHoveredPipe: PipeFeature | null = null
const shiftDown = ref(false)
let heatLayer: HeatmapLayer | null = null
// L7 链式 API 的返回值类型是 ILayer，这里保留 any 以便 setData/on 复用
let pointLayer: any = null
let currentPopup: Popup | null = null
/** 弹窗来源：hover=悬浮停留自动弹出；explicit=搜索/路由/显式打开 */
let popupSource: 'hover' | 'explicit' | null = null
let hoverPopupTimer: number | null = null
let hoverPopupPipeId: number | null = null
/** 当前弹窗展示的是哪条管段（悬浮弹窗据此避免抖动重开） */
let popupPipeId: number | null = null
/** 鼠标在管段上停留多久才弹窗（ms）：点击只高亮，不立刻弹窗挡住地图 */
const HOVER_POPUP_DELAY = 650

// 全量数据（一次性加载）
let pipes: PipeFeature[] = []
/** 管段整体包围盒：恢复全局视角时用于 fitBounds */
let pipeBBox: { lngMin: number; latMin: number; lngMax: number; latMax: number } | null = null

/**
 * 几何编辑器需要的精简管段数据（管段号 + 坐标）：用于节点吸附与相交校验。
 * pipes 非响应式，用 pipesVersion 建立依赖。
 */
const geomEditorPipes = computed(() => {
  pipesVersion.value
  return pipes
    .filter(p => !!p.properties.bh)
    .map(p => ({ pipeNo: p.properties.bh, coordinates: p.geometry.coordinates }))
})

// L7 弹窗 inline 字体：所有内嵌 HTML 必须直接写在 style 上，不能依赖 CSS 继承（L7 库可能晚注入样式）
const POPUP_FONT_STYLE =
  "font-family:-apple-system,BlinkMacSystemFont,'Segoe UI','PingFang SC','Hiragino Sans GB','Microsoft YaHei','微软雅黑','Noto Sans SC','Source Han Sans SC','WenQuanYi Micro Hei',Roboto,'Helvetica Neue',Arial,sans-serif;"

// ============== 颜色映射 ==============
// 当前管段高亮：品红虚线。管网图层已占用蓝/青/绿/黄/橙/红/紫，品红不在其中，才不会和风险色混淆
const HIGHLIGHT_COLOR = '#ff2ee6'
// Shift 悬停预选色：青色光晕，和品红「已选中」区分开
const HOVER_COLOR = '#22d3ee'

// 历史问题热力图色带：蓝 → 青 → 绿 → 黄 → 橙 → 红
// 红只留给最上面那一小撮（大修多/事故多），小问题聚在一起也只到青绿
const HAZARD_RAMP = {
  colors: ['#1d4ed8', '#22d3ee', '#22c55e', '#facc15', '#f97316', '#dc2626'],
  positions: [0, 0.12, 0.28, 0.45, 0.62, 0.8],
}
// 管材离散色：库导出统一为英文规范名；旧数据源可能是中文，一并兼容
const MATERIAL_COLOR: Record<string, string> = {
  'Ductile Iron': '#3498db',
  'Steel': '#9b59b6',
  'PE': '#1abc9c',
  'UPVC': '#e67e22',
  'Cast Iron': '#7f8c8d',
  'Self-stressing': '#f1c40f',
  'Metal': '#c0392b',
} as const

const MATERIAL_ALIAS: Record<string, string> = {
  球墨铸铁: 'Ductile Iron',
  钢管: 'Steel',
  PE管: 'PE',
  UPVC管: 'UPVC',
  铸铁管: 'Cast Iron',
  自应力管: 'Self-stressing',
  金属管: 'Metal',
}

function materialColor(material: string): string {
  const key = MATERIAL_ALIAS[material] ?? material
  return MATERIAL_COLOR[key] ?? '#999999'
}

// 图例：管材只在管材视图显示；压力/流量用与着色函数一致的渐变色条
const MATERIAL_LEGEND = Object.entries(MATERIAL_ALIAS).map(([name, en]) => ({
  name,
  color: MATERIAL_COLOR[en] ?? '#999999',
}))
const PRESSURE_GRADIENT =
  'linear-gradient(90deg, rgb(52,152,219) 0%, rgb(46,204,113) 50%, rgb(241,196,15) 75%, rgb(231,76,60) 100%)'
const FLOW_GRADIENT =
  'linear-gradient(90deg, rgb(174,214,241) 0%, rgb(52,152,219) 50%, rgb(125,60,152) 100%)'
const AGE_GRADIENT =
  'linear-gradient(90deg, rgb(46,204,113) 0%, rgb(241,196,15) 50%, rgb(230,126,34) 75%, rgb(192,57,43) 100%)'

function pressureColor(v: number): string {
  const t = Math.max(0, Math.min(1, (v - 0.05) / 0.55))
  const stops: [number, [number, number, number]][] = [
    [0.0, [52, 152, 219]],
    [0.5, [46, 204, 113]],
    [0.75, [241, 196, 15]],
    [1.0, [231, 76, 60]],
  ]
  return lerp(stops, t)
}

function flowColor(v: number): string {
  // DBF.FLOW 多数在 0~300；少数 > 1000
  const t = Math.max(0, Math.min(1, v / 1200))
  const stops: [number, [number, number, number]][] = [
    [0.0, [174, 214, 241]],
    [0.5, [52, 152, 219]],
    [1.0, [125, 60, 152]],
  ]
  return lerp(stops, t)
}

function ageColor(v: number): string {
  // 实测管龄 0~93 年，中位数 13 年；60 年以上统一按最老档着色
  const t = Math.max(0, Math.min(1, v / 60))
  const stops: [number, [number, number, number]][] = [
    [0.0, [46, 204, 113]],
    [0.5, [241, 196, 15]],
    [0.75, [230, 126, 34]],
    [1.0, [192, 57, 43]],
  ]
  return lerp(stops, t)
}

function lerp(stops: Array<[number, [number, number, number]]>, t: number): string {
  for (let i = 0; i < stops.length - 1; i++) {
    const cur = stops[i]!
    const nxt = stops[i + 1]!
    const [t0, c0] = cur
    const [t1, c1] = nxt
    if (t >= t0 && t <= t1) {
      const k = (t - t0) / (t1 - t0 || 1)
      const r = Math.round(c0[0] + (c1[0] - c0[0]) * k)
      const g = Math.round(c0[1] + (c1[1] - c0[1]) * k)
      const b = Math.round(c0[2] + (c1[2] - c0[2]) * k)
      return `rgb(${r},${g},${b})`
    }
  }
  const last = stops[stops.length - 1]?.[1] ?? [0, 0, 0]
  return `rgb(${last[0]},${last[1]},${last[2]})`
}

// 按模式生成底色
function baseColor(p: PipeFeature): string {
  const pr = p.properties
  switch (displayMode.value) {
    case 'risk':
      return riskColorOf(pr.risk, pr.riskLevel)
    case 'pressure':
      return pressureColor(pr.pressure)
    case 'flow':
      return flowColor(pr.flow)
    case 'material':
      return materialColor(pr.material)
    case 'age':
      return ageColor(pr.pipeAge)
  }
}

/** 压力/流量用灰色底 + 渐变覆盖层；其余模式直接按底色绘制 */
function usesOverlay(): boolean {
  return displayMode.value === 'pressure' || displayMode.value === 'flow'
}

// 压力 / 流量模式：底层管线显示灰色作为底色，让覆盖层渐变突出
// 注意：pipeLayer 的 size 绑定在 diameter 字段上，缺了它线宽会算成 NaN 导致整层不渲染
function baseFeatures(list: PipeFeature[]): GeoJSON.FeatureCollection {
  return {
    type: 'FeatureCollection',
    features: list.map(p => ({
      type: 'Feature',
      properties: {
        id: p.properties.id,
        color: usesOverlay() ? '#666666' : baseColor(p),
        diameter: p.properties.diameter,
      },
      geometry: p.geometry,
    })),
  }
}

function baseLineGeoJSON(): GeoJSON.FeatureCollection {
  return baseFeatures(visiblePipes())
}

function riskLineGeoJSON(): GeoJSON.FeatureCollection {
  return {
    type: 'FeatureCollection',
    features: visiblePipes().map(p => ({
      type: 'Feature',
      properties: {
        id: p.properties.id,
        color: riskColorOf(p.properties.risk, p.properties.riskLevel),
        diameter: p.properties.diameter,
      },
      geometry: p.geometry,
    })),
  }
}

// 把单条管道切 N 段，沿段生成 (coords, value) 序列，用于压力/流量覆盖层
function pressureSegmentsGeoJSON(pipes: PipeFeature[], segCount = 6): GeoJSON.FeatureCollection {
  const features: GeoJSON.Feature[] = []
  for (const p of pipes) {
    const path = p.geometry.coordinates
    if (path.length < 2) continue
    const src = p.properties.pressure
    const dst = src  // Static snapshot; no hydraulic solver or invented pressure gradient
    const n = Math.max(2, Math.min(segCount, path.length - 1))
    for (let i = 0; i < n; i++) {
      const t0 = i / n, t1 = (i + 1) / n
      const a = path[Math.min(path.length - 1, Math.floor(t0 * (path.length - 1)))]
      const b = path[Math.min(path.length - 1, Math.floor(t1 * (path.length - 1)))]
      if (!a || !b) continue
      const value = src + (dst - src) * ((t0 + t1) / 2)
      features.push({
        type: 'Feature',
        properties: { id: p.properties.id, color: pressureColor(value), value },
        geometry: { type: 'LineString', coordinates: [a, b] },
      })
    }
  }
  return { type: 'FeatureCollection', features }
}

function flowSegmentsGeoJSON(pipes: PipeFeature[], segCount = 6): GeoJSON.FeatureCollection {
  const features: GeoJSON.Feature[] = []
  for (const p of pipes) {
    const path = p.geometry.coordinates
    if (path.length < 2) continue
    const src = p.properties.flow
    const dst = src  // Attribute snapshot, no simulated hydraulic gradient
    const n = Math.max(2, Math.min(segCount, path.length - 1))
    for (let i = 0; i < n; i++) {
      const t0 = i / n, t1 = (i + 1) / n
      const a = path[Math.min(path.length - 1, Math.floor(t0 * (path.length - 1)))]
      const b = path[Math.min(path.length - 1, Math.floor(t1 * (path.length - 1)))]
      if (!a || !b) continue
      const value = src + (dst - src) * ((t0 + t1) / 2)
      features.push({
        type: 'Feature',
        properties: { id: p.properties.id, color: flowColor(value), value },
        geometry: { type: 'LineString', coordinates: [a, b] },
      })
    }
  }
  return { type: 'FeatureCollection', features }
}

// 管道中点采样点（点击弹窗用）：从 path 取中点
function pipeMidPoints(pipes: PipeFeature[]): GeoJSON.FeatureCollection<GeoJSON.Point> {
  return {
    type: 'FeatureCollection',
    features: pipes.map(p => {
      const path = p.geometry.coordinates
      const mid = path[Math.floor(path.length / 2)] ?? path[0]
      return {
        type: 'Feature',
        properties: { ...p.properties } as GeoJSON.GeoJsonProperties,
        geometry: { type: 'Point', coordinates: mid } as GeoJSON.Point,
      }
    }),
  }
}

// 当前管段高亮（品红虚线）
function highlightGeoJSON(p: PipeFeature | null): GeoJSON.FeatureCollection {
  if (!p) return { type: 'FeatureCollection', features: [] }
  return {
    type: 'FeatureCollection',
    features: [{ type: 'Feature', properties: { id: p.properties.id }, geometry: p.geometry }],
  }
}

// ============== Shift 悬停预选（拟选择）==============
/** 按住 Shift 把鼠标移到管段上：青色光晕预选；单击即选中该管段 */
function showHoverPreview(p: PipeFeature | null) {
  if (!hoverLayer) return
  const id = p ? p.properties.id ?? null : null
  if (id === hoveredPipeId) return
  hoveredPipeId = id
  hoverLayer.setData(highlightGeoJSON(p))
  if (p) hoverLayer.show()
  else hoverLayer.hide()
}

// ============== 像素级命中判断（不依赖 L7 图层拾取） ==============
/** 管段包围盒索引，用于把 mousemove 的候选范围缩到很小 */
let pipeBoxes: Array<{ p: PipeFeature; minLng: number; minLat: number; maxLng: number; maxLat: number }> = []

function buildPipeBoxes() {
  pipeBoxes = []
  for (const p of pipes) {
    const cs = (p.geometry as any)?.coordinates as [number, number][] | undefined
    if (!cs?.length) continue
    let minLng = Infinity
    let minLat = Infinity
    let maxLng = -Infinity
    let maxLat = -Infinity
    for (const c of cs) {
      if (c[0] < minLng) minLng = c[0]
      if (c[0] > maxLng) maxLng = c[0]
      if (c[1] < minLat) minLat = c[1]
      if (c[1] > maxLat) maxLat = c[1]
    }
    pipeBoxes.push({ p, minLng, minLat, maxLng, maxLat })
  }
}

function pointSegDist2(px: number, py: number, a: { x: number; y: number }, b: { x: number; y: number }) {
  const dx = b.x - a.x
  const dy = b.y - a.y
  const len2 = dx * dx + dy * dy
  let t = len2 > 0 ? ((px - a.x) * dx + (py - a.y) * dy) / len2 : 0
  t = Math.max(0, Math.min(1, t))
  const cx = a.x + t * dx
  const cy = a.y + t * dy
  return (px - cx) * (px - cx) + (py - cy) * (py - cy)
}

/**
 * 按屏幕像素距离找最近的管段。
 * 之前直接依赖 L7 的 `pipeLayer.on('mousemove')`，但 L7 拾取按 zIndex 倒序命中即 break，
 * 上面任何一层（风险层/高亮层/预选层…）都会把 mousemove 吃掉，导致 Shift 预选完全没有反应。
 * 这里改为在原生 maplibre 的 mousemove 上自己做几何命中，稳定可控。
 */
function nearestPipeAt(map: any, x: number, y: number, maxPx = 10): PipeFeature | null {
  const zoom = typeof map.getZoom === 'function' ? map.getZoom() : 14
  const tol = (360 / (512 * Math.pow(2, zoom))) * maxPx
  const ll = map.unproject([x, y])
  const lat = ll?.lat ?? 0
  const lng = ll?.lng ?? 0
  const lngTol = tol / Math.max(0.1, Math.cos((lat * Math.PI) / 180))
  let best: PipeFeature | null = null
  let bestD2 = maxPx * maxPx
  for (const b of pipeBoxes) {
    if(!inAssessment(b.p)||b.p.properties.diameter<minDiameter.value||b.p.properties.risk<riskThreshold.value)continue
    if (lng < b.minLng - lngTol || lng > b.maxLng + lngTol) continue
    if (lat < b.minLat - tol || lat > b.maxLat + tol) continue
    const cs = (b.p.geometry as any)?.coordinates as [number, number][] | undefined
    if (!cs?.length) continue
    let prev: { x: number; y: number } | null = null
    for (const c of cs) {
      const pt = map.project(c)
      if (prev) {
        const d2 = pointSegDist2(x, y, prev, pt)
        if (d2 < bestD2) {
          bestD2 = d2
          best = b.p
        }
      }
      prev = pt
    }
  }
  return best
}

/** 最近一次鼠标事件里的 Shift 状态：即使窗口没拿到焦点（如点击前）也能判断 */
let pointerShift = false
const shiftActive = () => shiftDown.value || pointerShift

/** 原生地图实例：L7 的 Scene.map 在不同版本里可能是包装层，也可能是 maplibre 本身 */
function nativeMapApi(): any {
  const s: any = scene
  if (!s) return null
  if (typeof s.getMap === 'function') {
    const m = s.getMap()
    if (m && typeof m.getZoom === 'function') return m
  }
  const service: any = s.map
  if (service?.map && typeof service.map.getZoom === 'function') return service.map
  if (service && typeof service.getZoom === 'function') return service
  return null
}

/**
 * 原生容器事件驱动悬停预选 + 单击选中（点击不再弹窗）。
 *
 * 不挂在 maplibre 的 mousemove/click 上，原因有二：
 *  1. maplibre 的 click 在按住 Shift 时会被 BoxZoomHandler 接管（Shift+拖拽框选放大），
 *     实测 Shift+click 根本不触发 click，选中不了；
 *  2. L7 图层的拾取会被上层图层截断，mousemove 也不可靠。
 * 这里直接在容器上用 capture 阶段监听：单击=高亮选中；鼠标在管段上停留 HOVER_POPUP_DELAY 后才弹属性窗。
 */
function bindNativeHover() {
  const map: any = nativeMapApi()
  const target: HTMLElement | null = containerRef.value ?? null
  if (!map || !target) return

  // Shift 现在是「预选」修饰键，关闭 maplibre 的 Shift+拖拽框选放大
  map.boxZoom?.disable?.()

  const canvas: HTMLCanvasElement | null =
    map.getCanvas?.() ?? (target.querySelector('canvas') as HTMLCanvasElement | null)
  /** 鼠标位置 → 地图画布像素坐标（与 map.project 同一坐标系） */
  const toLocal = (ev: MouseEvent) => {
    const rect = (canvas ?? target).getBoundingClientRect()
    return { x: ev.clientX - rect.left, y: ev.clientY - rect.top }
  }
  /**
   * 只排除 L7 弹窗等覆盖层：maplibre 的 canvas 是 pointer-events:none，
   * 真实鼠标事件实际落在 .l7-marker-container 上，所以不能要求 target 必须是 canvas。
   */
  const onMapSurface = (ev: Event) => {
    const t = ev.target as Element | null
    if (!t) return false
    return !(typeof (t as any).closest === 'function' && t.closest('.l7-popup'))
  }

  let raf = 0
  let pending: { x: number; y: number } | null = null
  const run = () => {
    raf = 0
    if (!pending) return
    const hit = nearestPipeAt(map, pending.x, pending.y, 10)
    lastHoveredPipe = hit
    if (containerRef.value) containerRef.value.style.cursor = hit ? 'pointer' : ''
    onHoverPipe(hit)
    if (hit && shiftActive()) {
      showHoverPreview(hit)
    } else showHoverPreview(null)
  }

  target.addEventListener(
    'mousemove',
    (ev: MouseEvent) => {
      if (!onMapSurface(ev)) {
        // 指针在弹窗等覆盖层上：暂停管段悬停判定，也不收起已弹出的悬浮弹窗
        pending = null
        lastHoveredPipe = null
        showHoverPreview(null)
        if (containerRef.value) containerRef.value.style.cursor = ''
        if (hoverPopupTimer !== null) {
          window.clearTimeout(hoverPopupTimer)
          hoverPopupTimer = null
        }
        return
      }
      pending = toLocal(ev)
      pointerShift = ev.shiftKey
      if (shiftDown.value !== pointerShift) shiftDown.value = pointerShift
      if (!raf) raf = requestAnimationFrame(run)
    },
    true,
  )

  target.addEventListener(
    'mouseleave',
    () => {
      lastHoveredPipe = null
      pointerShift = false
      showHoverPreview(null)
      clearHoverPopupTimers()
      hoverPopupPipeId = null
      // 已弹出的属性窗不因鼠标移开而收起，只有点击弹窗以外的地方才关闭
    },
    true,
  )

  // Shift + 单击选中（普通单击也走这里）。capture 阶段先拿到事件，即使 maplibre 内部处理了也不影响
  target.addEventListener(
    'click',
    (ev: MouseEvent) => {
      // 新管道绘制中：不响应点选管段，避免误选导致编辑器重置
      if (geomDrawing.value) return
      if (!onMapSurface(ev)) return
      const p = toLocal(ev)
      const hit = nearestPipeAt(map, p.x, p.y, 10)
      if (!hit) return
      if (ev.shiftKey) ev.stopPropagation()
      showHoverPreview(null)
      // 点击只高亮选中，不弹属性窗（弹窗改由悬浮停留触发，避免挡住地图）
      // 点击管段本身也算「点了弹窗以外的地方」，收起现有弹窗
      closeCurrentPopup()
      focusPipe(hit, { popup: false })
    },
    true,
  )
}

function onShiftKey(e: KeyboardEvent) {
  if (e.key !== 'Shift') return
  const down = e.type === 'keydown'
  if (shiftDown.value === down) return
  shiftDown.value = down
  if (!down) showHoverPreview(null)
  else if (lastHoveredPipe) showHoverPreview(lastHoveredPipe)
}

function onShiftBlur() {
  shiftDown.value = false
  showHoverPreview(null)
}

// ============== 历史问题热力图（事故 / 大修维护） ==============
/**
 * 把"出过问题"的管段转成热力点：
 *   严重度 = 历史事故次数 × 3 + 大修/改造(CO₂ 修复)次数
 *   权重   = 0.05 + 0.95 × (严重度 / 最大严重度)^2.5
 * 用 2.5 次幂把"小问题"压下去：只有 1 次事故或 1 次修复的管段权重仅 0.05 出头，
 * 就算成片聚集也热不起来；只有大修多、事故多的管段才顶到 1.0 显红。
 * 沿管段路径采样（最多 6 个点），长管不会只剩一个热度点。
 */
function hazardHeatPoints(list: PipeFeature[]): GeoJSON.FeatureCollection<GeoJSON.Point> {
  let maxSeverity = 1
  for (const p of list) {
    const sev = (p.properties.accidentCount ?? 0) * 3 + (p.properties.repairCount ?? 0)
    if (sev > maxSeverity) maxSeverity = sev
  }

  const features: GeoJSON.Feature<GeoJSON.Point>[] = []
  for (const p of list) {
    const accidents = p.properties.accidentCount ?? 0
    const repairs = p.properties.repairCount ?? 0
    const severity = accidents * 3 + repairs
    if (severity <= 0) continue

    const path = p.geometry.coordinates
    if (!path.length) continue
    const weight = 0.05 + 0.95 * Math.pow(severity / maxSeverity, 2.5)
    const step = Math.max(1, Math.floor(path.length / 6))
    for (let i = 0; i < path.length; i += step) {
      const pt = path[i]
      if (!pt) continue
      features.push({
        type: 'Feature',
        properties: { weight, accidents, repairs, id: p.properties.id, bh: p.properties.bh },
        geometry: { type: 'Point', coordinates: pt },
      })
    }
  }
  return { type: 'FeatureCollection', features }
}

function addHazardHeatLayer() {
  if (!scene || heatLayer) return
  heatLayer = new HeatmapLayer({ zIndex: 20 })
    .source(hazardHeatPoints(pipes))
    .size('weight', [0.05, 1])
    .style({
      intensity: 1.6,
      radius: 16,
      rampColors: HAZARD_RAMP,
      opacity: 0.78,
    }) as unknown as HeatmapLayer
  scene.addLayer(heatLayer)
}

watch(
  () => props.hazardHeat,
  (on) => {
    if (!scene) return
    if (on) {
      addHazardHeatLayer()
    } else if (heatLayer) {
      scene.removeLayer(heatLayer)
      heatLayer = null
    }
  },
)

// ============== 管段查询 ==============
/**
 * 按关键字在内存数组中查找管段（BH 精确 / ID 精确 / 关键字包含匹配）
 * 返回 0 / 1 / 多条：多于 1 条返回 null，让上层展示列表
 */
function findPipeByKeyword(raw: string): { exact: PipeFeature | null; matches: PipeFeature[] } {
  const kw = (raw || '').trim()
  if (!kw) return { exact: null, matches: [] }
  const matches: PipeFeature[] = []
  let exact: PipeFeature | null = null
  for (const p of visiblePipes()) {
    const bh = String(p.properties.bh || '')
    const id = String(p.properties.id)
    if (bh === kw || id === kw) {
      exact = p
      matches.push(p)
    } else if (kw.length >= 2 && (bh.includes(kw) || id.includes(kw))) {
      matches.push(p)
    }
  }
  return { exact, matches }
}

/** 外部（如漏损统计的事故排行榜）触发定位时的挂起关键字：地图/数据未就绪则等就绪后再执行 */
let pendingFocusKeyword: string | null = null

/**
 * 供父组件调用：按管段编号(BH)/ID 定位并聚焦。
 * 地图或管段数据尚未加载完成时先记下关键字，init 完成后自动补一次。
 */
function focusByKeyword(raw: string, opts: { popup?: boolean } = {}): boolean {
  const kw = (raw || '').trim()
  if (!kw) return false
  const { exact, matches } = findPipeByKeyword(kw)
  const target = exact ?? matches[0] ?? null
  if (!target) {
    pendingFocusKeyword = kw
    return false
  }
  pendingFocusKeyword = null
  if (!props.minimal) {
    searchKeyword.value = kw
    searchHint.value = `命中管段 ${target.properties.bh || target.properties.id}`
  }
  focusPipe(target, { popup: opts.popup ?? false })
  return true
}

/**
 * 按管段实际包围盒计算合适的定位缩放：让整条管段（含少量边距）刚好铺满视野。
 * mpp0 = 156543.03392 * cos(lat)，z = log2(mpp0 * viewPx / (2 * bboxMeters))；
 * 短管 / 单点管段用 2 m 下限兜住，避免算出过高缩放，最后 clamp 到 [12, 19]。
 */
function locateZoomForPipe(p: PipeFeature): number {
  const path = p.geometry.coordinates ?? []
  if (!path.length) return 15
  let lngMin = Infinity
  let lngMax = -Infinity
  let latMin = Infinity
  let latMax = -Infinity
  for (const c of path) {
    if (c[0] < lngMin) lngMin = c[0]
    if (c[0] > lngMax) lngMax = c[0]
    if (c[1] < latMin) latMin = c[1]
    if (c[1] > latMax) latMax = c[1]
  }
  const latMid = (latMin + latMax) / 2
  const cosLat = Math.max(0.05, Math.cos((latMid * Math.PI) / 180))
  // 经度方向按当前纬度折算成米；2 m 下限避免极短管段把缩放顶满
  const bboxW = Math.max(2, (lngMax - lngMin) * 111320 * cosLat)
  const bboxH = Math.max(2, (latMax - latMin) * 110540)

  const el: HTMLElement | null =
    containerRef.value ??
    (scene as any)?.getMap?.()?.getContainer?.() ??
    (scene as any)?.map?.map?.getContainer?.() ??
    null
  const viewW = el?.clientWidth || 800
  const viewH = el?.clientHeight || 600

  const mpp0 = 156543.03392 * cosLat
  const z = Math.min(
    Math.log2((mpp0 * viewW) / (2 * bboxW)),
    Math.log2((mpp0 * viewH) / (2 * bboxH)),
  )
  return Math.min(19, Math.max(12, z))
}

function focusPipe(p: PipeFeature | null, opts: { popup?: boolean; flyTo?: boolean; zoom?: number } = {}) {
  currentPipe.value = p
  if (!p) editingGeom.value = false
  if (highlightLayer) {
    highlightLayer.setData(highlightGeoJSON(p))
    p ? highlightLayer.show() : highlightLayer.hide()
  }
  if (!p) {
    closeCurrentPopup()
    broadcastSelected(null)
    return
  }
  broadcastSelected(p)
  const path = p.geometry.coordinates
  const mid = path[Math.floor(path.length / 2)] ?? path[0]
  if (opts.flyTo !== false && scene) {
    const targetZoom = opts.zoom ?? locateZoomForPipe(p)
    const s: any = scene as any
    // 优先级 1：L7 自己的 setCenter + getScene().panTo（动画）
    // 优先级 2：底层 maplibre flyTo / jumpTo（mapbox fallback）
    // 优先级 3：直接 setCenter（无动画兜底）
    if (typeof s.setCenter === 'function') {
      s.setCenter(mid)
    }
    if (typeof s.setZoom === 'function') {
      s.setZoom(targetZoom)
    }
    // 带动画平移（再调一次 panTo 不冲突，只是让视觉上移动）
    try {
      const inner = s.getScene?.()
      if (inner && typeof inner.panTo === 'function') {
        inner.panTo(mid, { duration: 800, animate: true })
      }
    } catch {
      // panTo 失败不影响立即定位
    }
    // 兜底：如果 L7 包装层没有 setZoom，尝试 maplibre flyTo
    try {
      const map: any = s.getMap?.()
      if (map && typeof map.flyTo === 'function') {
        map.flyTo({ center: mid, zoom: targetZoom, speed: 1.4 })
      }
    } catch {}
  }
  if (opts.popup !== false) {
    showPipePopup(mid, p)
  } else {
    // 只定位不弹窗（点击选中、多匹配定位）：顺手收掉残留弹窗
    closeCurrentPopup()
  }
}

function searchPipe() {
  const kw = searchKeyword.value.trim()
  if (!kw) {
    searchHint.value = ''
    focusPipe(null)
    return
  }
  const { exact, matches } = findPipeByKeyword(kw)
  if (exact) {
    searchHint.value = `命中管段 ${exact.properties.bh || exact.properties.id}`
    focusPipe(exact)
  } else if (matches.length > 1) {
    // 多匹配：仍弹列表，但同时把视野移到第一条匹配的位置（自动居中）
    searchHint.value = `匹配到 ${matches.length} 条，已定位第一条 ${matches[0]!.properties.bh || matches[0]!.properties.id}`
    focusPipe(matches[0]!, { popup: false }) // 不弹窗，只居中+放大
    showMatchList(matches)
  } else if (matches.length === 1) {
    searchHint.value = `命中管段 ${matches[0]!.properties.bh || matches[0]!.properties.id}`
    focusPipe(matches[0]!)
  } else {
    searchHint.value = '未找到匹配管段'
    focusPipe(null)
  }
}

let matchListPopup: Popup | null = null
function showMatchList(list: PipeFeature[]) {
  if (!scene) return
  if (matchListPopup) {
    scene.removePopup(matchListPopup)
    matchListPopup = null
  }
  const html = `
    <div style="${POPUP_FONT_STYLE}min-width:240px;color:#fff;font-size:12px;line-height:1.6;max-height:300px;overflow:auto;">
      <div style="${POPUP_FONT_STYLE}font-weight:bold;color:#f39c12;margin-bottom:6px;">匹配 ${list.length} 条管段（点击定位）</div>
      ${list.slice(0, 50).map(p => `
        <div class="match-row" data-id="${p.properties.id}" style="${POPUP_FONT_STYLE}padding:4px 6px;border-bottom:1px solid rgba(255,255,255,.1);cursor:pointer;">
          <b>${p.properties.bh || ('管段-' + p.properties.id)}</b> · DN${p.properties.diameter} · ${p.properties.roadName || '-'}
        </div>
      `).join('')}
      ${list.length > 50 ? `<div style="${POPUP_FONT_STYLE}color:#95a5a6;padding:4px 6px;">仅显示前 50 条，请缩小关键字范围</div>` : ''}
    </div>
  `
  const popup = new Popup({ offsets: [0, 0], closeButton: true, closeOnClick: false })
  // 显示在视野中心
  popup.setLngLat(center.value)
  popup.setHTML(html)
  scene.addPopup(popup)
  matchListPopup = popup
  // 事件委托点击定位
  setTimeout(() => {
    const el = (popup as unknown as { getContentElement?: () => HTMLElement | null }).getContentElement?.()
      || (popup as unknown as { getElement?: () => HTMLElement | null }).getElement?.()
      || document.querySelector('.l7-popup-content')
    if (!el) return
    el.querySelectorAll<HTMLElement>('.match-row').forEach((row) => {
      row.addEventListener('click', () => {
        const id = Number(row.getAttribute('data-id'))
        const target = list.find(p => p.properties.id === id)
        if (target) {
          if (matchListPopup && scene) { scene.removePopup(matchListPopup); matchListPopup = null }
          focusPipe(target)
        }
      })
    })
  }, 0)
}

function showPipePopup(lngLat: [number, number], p: PipeFeature, source: 'hover' | 'explicit' = 'explicit') {
  if (!scene) return
  closeCurrentPopup()
  const props = p.properties
  const matColor = materialColor(props.material)
  const riskLevel = riskLevelOf(props.risk, props.riskLevel)
  const riskCol = RISK_LEVEL_COLORS[riskLevel]
  const depthText = props.buryDepth > 0
    ? `${props.buryDepth} m`
    : `缺失（三维按 1.5 m 估算）`
  showPopup(lngLat, `
    <div style="${POPUP_FONT_STYLE}min-width:460px;max-width:600px;color:#fff;font-size:12px;line-height:1.5;">
      <div style="${POPUP_FONT_STYLE}font-weight:bold;color:${HIGHLIGHT_COLOR};font-size:14px;margin-bottom:6px;">
        ⭐ 当前管段 · ${props.bh || ('管段-' + props.id)}
      </div>
      <div style="${POPUP_FONT_STYLE}display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:3px 12px;background:rgba(255,255,255,0.08);padding:6px 8px;border-radius:4px;margin-bottom:6px;overflow-wrap:anywhere;">
        <div style="${POPUP_FONT_STYLE}">📍 道路: <b>${props.roadName || '-'}</b>${props.roadType ? ' · <span style="color:#95a5a6;">' + props.roadType + '</span>' : ''}${props.surfaceType ? ' · <span style="color:#95a5a6;">' + props.surfaceType + '</span>' : ''}</div>
        <div style="${POPUP_FONT_STYLE}">🧱 管材: <b style="${POPUP_FONT_STYLE}color:${matColor};">${props.material || '-'}</b>${props.materialCN ? ' · <span style="color:#95a5a6;">' + props.materialCN + '</span>' : ''}</div>
        <div style="${POPUP_FONT_STYLE}">📏 管径: <b>DN${props.diameter} mm</b></div>
        <div style="${POPUP_FONT_STYLE}">🔌 接口: <b>${props.jointType || '-'}</b>${props.installType ? ' · <span style="color:#95a5a6;">' + props.installType + '</span>' : ''}</div>
        <div style="${POPUP_FONT_STYLE}">⏳ 管龄: <b>${props.pipeAge} 年</b></div>
        <div style="${POPUP_FONT_STYLE}">📅 铺设: <b>${props.installYear || '-'}</b></div>
        <div style="${POPUP_FONT_STYLE}">📐 埋深: <b>${depthText}</b></div>
        <div style="${POPUP_FONT_STYLE}">🏘 周边: <b>${props.surrounding || '-'}</b></div>
        <div style="${POPUP_FONT_STYLE}">🏢 权属: <b>${props.owner || '-'}</b></div>
        <div style="${POPUP_FONT_STYLE}">💧 压力: <b>${props.pressure} MPa</b></div>
        <div style="${POPUP_FONT_STYLE}">🌊 流量: <b>${props.flow} m³/h</b></div>
        <div style="${POPUP_FONT_STYLE}">🚄 流速: <b>${props.velocity} m/s</b></div>
        <div style="${POPUP_FONT_STYLE}">📋 状态: <b>${props.opsStatus || '-'}</b></div>
        <div style="${POPUP_FONT_STYLE}">🛠 事故次数: <b>${props.accidentCount}</b></div>
        <div style="${POPUP_FONT_STYLE}">🔧 CO₂ 修复次数: <b>${props.repairCount}</b></div>
      </div>
      <div style="${POPUP_FONT_STYLE}background:${riskCol}33;border:1px solid ${riskCol};padding:6px 8px;border-radius:4px;margin-bottom:8px;">
        <div style="${POPUP_FONT_STYLE}color:${riskCol};font-weight:bold;font-size:13px;">
          ⚠ 风险评分: ${props.risk}（${riskLevel} ${RISK_LEVEL_RANGES[riskLevel]}）
        </div>
      </div>
      <button
        type="button"
        data-detail-btn
        data-id="${props.id ?? ''}"
        data-bh="${props.bh ?? ''}"
        style="${POPUP_FONT_STYLE}width:100%;background:#2563eb;color:#fff;border:0;border-radius:4px;padding:6px 10px;cursor:pointer;font-size:12px;font-weight:600;"
      >显示更多</button>
    </div>
  `, source)
  popupPipeId = p.properties.id
}

// ============== 初始化 ==============
async function init() {
  if (!containerRef.value) return

  try {
    loading.value = true
    errorMsg.value = ''

    // 1) 加载 + 投影反算
    const result: PipeLoadResult = await loadPipesFromGeoJson(props.assessmentRows ? '/api/risk/product/geometry' : '/gis/DemoPipes.geojson')
    pipes = result.features
    syncAssessment()
    totalCount.value = result.total
    geomVersion.value = result.geomVersion
    pipeBBox = result.bbox
    pipesVersion.value++  // 触发 pipeOptions 重算
    buildPipeBoxes()
    center.value = [
      (result.bbox.lngMin + result.bbox.lngMax) / 2,
      (result.bbox.latMin + result.bbox.latMax) / 2,
    ]

    // 2) L7 Scene
    scene = new Scene({
      id: containerRef.value,
      map: new Map({
        center: center.value,
        zoom: zoom.value,
        pitch: 0,
        style: 'blank',
      }),
    })
    sceneRef.value = scene
    scene.on('error', () => { mapWarning.value = '部分地图资源未能加载；管段数据与外部底图状态相互独立。可继续使用下方列表查询。' })

    // 3) 天地图底图 + 注记
    const tdtVec = new RasterLayer({ zIndex: 1 }).source(
      TDT_VEC,
      { parser: { type: 'rasterTile', tileSize: 256 } }
    )
    const tdtCva = new RasterLayer({ zIndex: 2 }).source(
      TDT_LABELS,
      { parser: { type: 'rasterTile', tileSize: 256 } }
    )

    mapLoadTimer = setTimeout(() => {
      if (loading.value) { loading.value = false; errorMsg.value = '地图未能就绪。请检查浏览器图形支持与网络；下方管段列表和风险分析仍可使用。' }
    }, 12000)
    scene.on('loaded', () => {
      if (mapLoadTimer) clearTimeout(mapLoadTimer)
      errorMsg.value = ''
      if (!scene) return
      let primaryAdded = false
      let fallback: ReturnType<RasterLayer['source']> | null = null
      const useFallback = () => {
        if (!scene || !referenceBasemap.value) return
        usingFallbackBasemap.value = true
        if (primaryAdded) { tdtVec.hide(); tdtCva.hide() }
        if (!fallback) {
          fallback = new RasterLayer({ zIndex: 1 }).source(OSM_TILES, { parser: { type: 'rasterTile', tileSize: 256 } })
          scene.addLayer(fallback)
        } else fallback.show()
        disposeBasemapCheck = probeBasemap(
          [tileUrlAt(OSM_TILES, center.value, zoom.value)],
          () => { basemapStatus.value = 'osm'; mapWarning.value = '' },
          () => { basemapStatus.value = 'unavailable'; mapWarning.value = '参考底图加载失败；关闭参考底图即可继续查看脱敏管网图。' },
        )
      }
      applyBasemapMode = () => {
        disposeBasemapCheck?.()
        mapWarning.value = ''
        usingFallbackBasemap.value = false
        fallback?.hide()
        if (!referenceBasemap.value) {
          if (primaryAdded) { tdtVec.hide(); tdtCva.hide() }
          basemapStatus.value = 'local'
          return
        }
        basemapStatus.value = 'loading'
        if (!TD_TK) { useFallback(); return }
        if (!primaryAdded) {
          scene?.addLayer(tdtVec)
          scene?.addLayer(tdtCva)
          primaryAdded = true
        } else { tdtVec.show(); tdtCva.show() }
        disposeBasemapCheck = probeBasemap(
          [TDT_VEC, TDT_LABELS].map(template => tileUrlAt(template, center.value, zoom.value)),
          () => { basemapStatus.value = 'tianditu'; mapWarning.value = '' },
          useFallback,
        )
      }
      applyBasemapMode()

      // 主管线层：底色由 displayMode 决定
      pipeLayer = new LineLayer({ zIndex: 10 })
        .source(baseLineGeoJSON())
        .color('color')
        // DBF.GJ (管径 mm) → 屏幕像素粗细
        .size('diameter', (d: number) => Math.max(2, Math.min(11, d / 100)))
        .style({ lineType: 'solid', opacity: 0.95 })
        .active(true) as unknown as LineLayer
      scene.addLayer(pipeLayer)

      // 风险覆盖层（与管线同色，仅用于 RISK 模式下的点击高亮）
      riskLayer = new LineLayer({ zIndex: 11 })
        .source(riskLineGeoJSON())
        .color('color')
        .size('diameter', (d: number) => Math.max(2, Math.min(11, d / 100)))
        .style({ lineType: 'solid', opacity: 0.9 })
        .active(false)
        .select(false) as unknown as LineLayer
      scene.addLayer(riskLayer)

      // 压力覆盖层（zIndex 12，在压力模式下显示）
      pressureLayer = new LineLayer({ zIndex: 12 })
        .source(pressureSegmentsGeoJSON(visiblePipes(), 8))
        .color('color')
        .size(8)
        .style({ lineType: 'solid', opacity: 0.85 })
        .active(false)
        .select(false) as unknown as LineLayer
      pressureLayer.hide()
      scene.addLayer(pressureLayer)

      // 流量覆盖层
      flowLayer = new LineLayer({ zIndex: 12 })
        .source(flowSegmentsGeoJSON(visiblePipes(), 8))
        .color('color')
        .size(8)
        .style({ lineType: 'solid', opacity: 0.85 })
        .active(false)
        .select(false) as unknown as LineLayer
      flowLayer.hide()
      scene.addLayer(flowLayer)

      // 当前管段高亮层（品红虚线，始终在最上）
      highlightLayer = new LineLayer({ zIndex: 14 })
        .source(highlightGeoJSON(null))
        .color(HIGHLIGHT_COLOR)
        .size(12)
        .style({ lineType: 'dash', dashArray: [14, 8], opacity: 1 })
        .active(false)
        .select(false) as unknown as LineLayer
      highlightLayer.hide()
      scene.addLayer(highlightLayer)

      // Shift 悬停预选层（青色光环，压在品红当前管段之上）
      hoverLayer = new LineLayer({ zIndex: 15 })
        .source(highlightGeoJSON(null))
        .color(HOVER_COLOR)
        .size(16)
        .style({ lineType: 'solid', opacity: 0.9 })
        .active(false)
        .select(false) as unknown as LineLayer
      hoverLayer.hide()
      scene.addLayer(hoverLayer)

      // 管道中点点层（点击弹窗）
      pointLayer = new PointLayer({ zIndex: 13 })
        .source(pipeMidPoints(pipes))
        .shape('circle')
        .size(0)
        .color('#3498db')
        .active(true)
        .style({ opacity: 0 })
      // 使用透明点 + 大 hitArea 让管线点击更稳定：size=0 让它隐形但能接收事件
      scene.addLayer(pointLayer)

      // 点击管线 → 聚焦（品红虚线高亮 + 居中 + 放大 + 详情弹窗）
      // 不用 L7 图层拾取，也不用 maplibre 的 click：统一由容器原生事件 + 像素级最近管段命中处理，
      // 光标 + Shift 悬停预选（青色）也在其中绑定
      bindNativeHover()

      // 历史问题热力图（事故 / 大修维护）：漏损统计分析页开启
      if (props.hazardHeat) addHazardHeatLayer()

      loading.value = false
      console.log('[MapView] 加载完成，共', pipes.length, '条管段')
      applyDisplayMode()

      // 地图就绪后再处理 URL ?pipe=xxx（避免数据未加载）
      handleRouteQuery()

      // 父组件先点了排行榜、地图还没就绪时，这里补一次定位
      if (pendingFocusKeyword) {
        const kw = pendingFocusKeyword
        pendingFocusKeyword = null
        focusByKeyword(kw)
      }
    })
  } catch (e: any) {
    console.error('MapView 初始化失败:', e)
    errorMsg.value = e?.message || String(e)
    loading.value = false
    if (mapLoadTimer) clearTimeout(mapLoadTimer)
  }
}

function handleRouteQuery() {
  const q = route.query?.pipe
  if (!q || !pipes.length) return
  const kw = String(q)
  searchKeyword.value = kw
  searchPipe()
}

watch(() => route.query?.pipe, () => handleRouteQuery())

function showPopup(lngLat: [number, number], html: string, source: 'hover' | 'explicit' = 'explicit') {
  if (!scene) return
  closeCurrentPopup()
  // 注意：Popup 默认 maxWidth=240px，会给容器打上内联 width，导致黑色背景被卡窄、内容溢出
  // closeOnClick 关掉：L7 自带的点击关闭只会 hide() 留下隐藏 DOM，这里统一由文档级点击处理
  const popup = new Popup({ offsets: [0, 0], closeButton: true, closeOnClick: false, maxWidth: '660px' })
  popup.setLngLat(lngLat)
  popup.setHTML(html)
  scene.addPopup(popup)
  currentPopup = popup
  popupSource = source
  // L7 自带的关闭按钮/ESC 走 hide()/remove()，同步清空状态，避免下次悬停因状态残留不再弹出
  const syncClosed = () => {
    if (currentPopup !== popup) return
    currentPopup = null
    popupSource = null
    popupPipeId = null
    hoverPopupPipeId = null
  }
  popup.on('close', syncClosed)
  popup.on('hide', syncClosed)

  setTimeout(() => {
    const el = (popup as unknown as { getContentElement?: () => HTMLElement | null }).getContentElement?.()
      || (popup as unknown as { getElement?: () => HTMLElement | null }).getElement?.()
      || document.querySelector('.l7-popup-content')
    if (!el) return
    // 事件委托：popup 内部的「显示更多」按钮被点击 → 向父组件广播 show-detail
    el.querySelectorAll<HTMLElement>('[data-detail-btn]').forEach((btn) => {
      btn.addEventListener('click', (ev: Event) => {
        ev.stopPropagation()
        const id = Number(btn.getAttribute('data-id'))
        const bh = btn.getAttribute('data-bh') || undefined
        emit('show-detail', { id: Number.isFinite(id) ? id : undefined, bh })
      })
    })
  }, 0)
}

function clearHoverPopupTimers() {
  if (hoverPopupTimer !== null) {
    window.clearTimeout(hoverPopupTimer)
    hoverPopupTimer = null
  }
}

function closeCurrentPopup() {
  clearHoverPopupTimers()
  hoverPopupPipeId = null
  popupSource = null
  popupPipeId = null
  if (currentPopup && scene) {
    try {
      scene.removePopup(currentPopup)
    } catch {
      /* 忽略：L7 可能已自行移除 */
    }
  }
  currentPopup = null
}

/**
 * 文档级点击：点「弹窗以外」的地方才收起属性窗（鼠标移开不管），
 * 点在弹窗内部（含「显示更多」、滚动条）不收起。
 */
function onDocumentClickForPopup(ev: MouseEvent) {
  if (!currentPopup) return
  const t = ev.target as Element | null
  if (t && typeof (t as any).closest === 'function' && t.closest('.l7-popup')) return
  closeCurrentPopup()
}

/**
 * 悬浮停留弹窗：同一管段只计一次时，停留 HOVER_POPUP_DELAY 后才弹出；
 * 只弹窗，不改当前选中管段、不移动视野。点击管段不会触发它。
 * 弹出后不会因鼠标移开而收起，等用户点击弹窗以外的地方再关。
 */
function onHoverPipe(hit: PipeFeature | null) {
  if (geomDrawing.value) return
  if (!hit) {
    // 指针离开管段：只取消本次停留计时，已弹出的弹窗保持
    clearHoverPopupTimers()
    hoverPopupPipeId = null
    return
  }
  const id = hit.properties.id
  // 该管段的悬浮弹窗已经显示：保持现状，避免轻微抖动导致关了又开
  if (popupSource === 'hover' && popupPipeId === id) return
  if (hoverPopupPipeId === id) return
  hoverPopupPipeId = id
  clearHoverPopupTimers()
  const path = hit.geometry.coordinates
  const mid = path[Math.floor(path.length / 2)] ?? path[0]
  if (!mid) return
  hoverPopupTimer = window.setTimeout(() => {
    hoverPopupTimer = null
    if (geomDrawing.value) return
    const cur = lastHoveredPipe
    if (!cur || cur.properties.id !== id) return
    // 换到另一条管段：新弹窗弹出时才替换旧弹窗，旧弹窗在此之前保持可见
    showPipePopup(mid, hit, 'hover')
  }, HOVER_POPUP_DELAY)
}

function applyDisplayMode() {
  if (!pipeLayer || !riskLayer || !pressureLayer || !flowLayer) return
  // 重算底层管线的颜色
  pipeLayer.setData(baseLineGeoJSON())
  riskLayer.setData(riskLineGeoJSON())
  // riskLayer 是压在 pipeLayer 之上的同色风险层，只在风险模式显示；否则会把管材/管龄色盖住
  if (displayMode.value === 'risk') {
    riskLayer.show()
  } else {
    riskLayer.hide()
  }

  if (displayMode.value === 'pressure') {
    pressureLayer.setData(pressureSegmentsGeoJSON(visiblePipes(), 8))
    pressureLayer.show()
    flowLayer.hide()
  } else if (displayMode.value === 'flow') {
    flowLayer.setData(flowSegmentsGeoJSON(visiblePipes(), 8))
    flowLayer.show()
    pressureLayer.hide()
  } else {
    pressureLayer.hide()
    flowLayer.hide()
  }
}

function applyFilter() {
  // 风险阈值过滤只对 pipeLayer / riskLayer 生效（pressure/flow 仍显示所有）
  if (!pipeLayer || !riskLayer) return
  const filtered = visiblePipes()
  const fc2 = makeFC(filtered.map(p => ({
    type: 'Feature' as const,
    properties: { id: p.properties.id, color: riskColorOf(p.properties.risk, p.properties.riskLevel), diameter: p.properties.diameter },
    geometry: p.geometry,
  })))
  pipeLayer.setData(baseFeatures(filtered))
  riskLayer.setData(fc2)
}

function makeFC(features: GeoJSON.Feature[]): GeoJSON.FeatureCollection {
  return { type: 'FeatureCollection', features }
}

// 切换管径可见性：在 risk/material 模式下，最小管径做阈值
const minDiameter = ref(0)
function applyDiameter() {
  if (!pipeLayer || !riskLayer || !pressureLayer || !flowLayer) return
  const filtered = visiblePipes()
  pipeLayer.setData(baseFeatures(filtered))
  riskLayer.setData(makeFC(filtered.map(p => ({
    type: 'Feature' as const,
    properties: { id: p.properties.id, color: riskColorOf(p.properties.risk, p.properties.riskLevel), diameter: p.properties.diameter },
    geometry: p.geometry,
  }))))
  pressureLayer.setData(pressureSegmentsGeoJSON(filtered, 8))
  flowLayer.setData(flowSegmentsGeoJSON(filtered, 8))
}

watch(displayMode, () => applyDisplayMode())
watch(riskThreshold, () => applyFilter())
watch(minDiameter, () => applyDiameter())

/**
 * 几何编辑写库成功：把新坐标同步到内存要素并重建图层，
 * 当前会话立即看到新线；重新烘焙 GeoJSON 后新会话才会默认生效。
 */
function onGeomApplied(payload: {
  action: 'edit' | 'split' | 'merge' | 'create' | 'rollback'
  data: PipeGeometryUpdateResult | PipeSplitResult | PipeMergeResult | PipeCreateResult
}) {
  const { action, data } = payload
  const replaceGeom = (pipeNo: string, coordinates: [number, number][]) => {
    const target = pipes.find(p => p.properties.bh === pipeNo)
    if (target) target.geometry = { type: 'LineString', coordinates }
  }

  if (action === 'edit') {
    const d = data as PipeGeometryUpdateResult
    replaceGeom(d.pipeNo, d.coordinates)
  } else if (action === 'split') {
    const d = data as PipeSplitResult
    replaceGeom(d.kept.pipeNo, d.kept.coordinates)
    const src = pipes.find(p => p.properties.bh === d.kept.pipeNo)
    if (src) {
      pipes.push({
        type: 'Feature',
        properties: { ...src.properties, id: d.created.pipeId, bh: d.created.pipeNo },
        geometry: { type: 'LineString', coordinates: d.created.coordinates },
      })
    }
  } else if (action === 'create') {
    const d = data as PipeCreateResult
    // 新管段继承锚点管段的属性（材质 / 管径 / 压力等），再覆盖自有的号与 id
    const anchor = pipes.find(p => p.properties.bh === d.anchorPipeNo)
    for (const seg of d.created) {
      pipes.push({
        type: 'Feature',
        properties: {
          ...(anchor?.properties ?? {}),
          id: seg.pipeId,
          bh: seg.pipeNo,
        } as PipeProps,
        geometry: { type: 'LineString', coordinates: seg.coordinates },
      })
    }
  } else if (action === 'merge') {
    const d = data as PipeMergeResult
    replaceGeom(d.pipeNo, d.coordinates)
    pipes = pipes.filter(p => p.properties.bh !== d.removedPipeNo)
  } else {
    // rollback：还原目标管段几何 + 移除回退时删掉的管段 + 加回回退时恢复的管段
    const d = data as PipeGeometryUpdateResult
    replaceGeom(d.pipeNo, d.coordinates)
    if (d.removedPipeNos?.length) {
      const gone = new Set(d.removedPipeNos)
      pipes = pipes.filter(p => !gone.has(p.properties.bh))
    }
    for (const rp of d.restoredPipes ?? []) {
      if (pipes.some(p => p.properties.bh === rp.pipeNo)) continue
      pipes.push({
        type: 'Feature',
        properties: { ...rp.properties, id: rp.pipeId, bh: rp.pipeNo } as PipeProps,
        geometry: { type: 'LineString', coordinates: rp.coordinates },
      })
    }
  }

  pipesVersion.value++
  totalCount.value = pipes.length
  // 新增/打断/合并会改变管段集合与坐标，必须重建命中索引，否则新管段无法被选中
  buildPipeBoxes()
  if (pointLayer) pointLayer.setData(pipeMidPoints(pipes))
  applyDiameter()
  if (riskThreshold.value > 0) applyFilter()

  const current = pipes.find(p => p.properties.bh === currentPipe.value?.properties.bh) ?? null
  focusPipe(current, { flyTo: false, popup: false })
}

function onGeomDrawing(active: boolean) {
  geomDrawing.value = active
}

function closeGeomEditor() {
  editingGeom.value = false
  geomDrawing.value = false
}

function togglePipes() {
  showPipes.value = !showPipes.value
  if (!pipeLayer) return
  showPipes.value ? pipeLayer.show() : pipeLayer.hide()
}

function clearSelection() {
  searchKeyword.value = ''
  searchHint.value = ''
  focusPipe(null)
  emit('pipe-selected', null)
}

/**
 * 恢复全局视角：清掉当前选中/弹窗，把视野拉回整张管网的包围盒。
 * 优先用 maplibre fitBounds（自动按画布尺寸算缩放）；取不到时退回初始中心 + 缩放。
 */
function resetView() {
  if (!scene) return
  clearSelection()
  const map: any = nativeMapApi()
  if (map && pipeBBox && typeof map.fitBounds === 'function') {
    map.fitBounds(
      [[pipeBBox.lngMin, pipeBBox.latMin], [pipeBBox.lngMax, pipeBBox.latMax]],
      // 非 minimal 时左侧有控制面板，留出宽度避免管网被面板挡住
      { padding: props.minimal ? 40 : { top: 40, bottom: 40, left: 320, right: 40 }, duration: 700 },
    )
    return
  }
  const s: any = scene as any
  if (typeof s.setCenter === 'function') s.setCenter(center.value)
  if (typeof s.setZoom === 'function') s.setZoom(zoom.value)
}

// 把 focusPipe 包一层：选/取消时向父组件广播
function broadcastSelected(p: PipeFeature | null) {
  emit('pipe-selected', p ? { id: p.properties.id, bh: p.properties.bh } : null)
}

/**
 * 一键还原后重新读取烘焙 GeoJSON，重建管段集合与所有图层数据。
 * 返回管段数，供调用方与库内数量比对。
 */
async function reloadPipes(): Promise<number> {
  const result = await loadPipesFromGeoJson(props.assessmentRows ? '/api/risk/product/geometry' : '/gis/DemoPipes.geojson')
  pipes = result.features
  syncAssessment()
  totalCount.value = result.total
  geomVersion.value = result.geomVersion
  pipeBBox = result.bbox
  pipesVersion.value++
  buildPipeBoxes()
  closeGeomEditor()
  clearSelection()
  applyDisplayMode()
  applyFilter()
  applyDiameter()
  if (pointLayer) pointLayer.setData(pipeMidPoints(pipes))
  return result.total
}

// 父组件可通过 ref 调用：地图定位到指定管段（BH / ID）/ 恢复全局视角 / 重载管段
defineExpose({ focusByKeyword, resetView, reloadPipes })

onMounted(() => {
  window.addEventListener('keydown', onShiftKey, true)
  window.addEventListener('keyup', onShiftKey, true)
  window.addEventListener('blur', onShiftBlur)
  // capture 阶段先于地图点击处理：点弹窗以外的任何地方都收起属性窗
  document.addEventListener('click', onDocumentClickForPopup, true)
  void init()
})
onUnmounted(() => {
  window.removeEventListener('keydown', onShiftKey, true)
  window.removeEventListener('keyup', onShiftKey, true)
  window.removeEventListener('blur', onShiftBlur)
  document.removeEventListener('click', onDocumentClickForPopup, true)
  if (currentPopup && scene) scene.removePopup(currentPopup)
  if (matchListPopup && scene) scene.removePopup(matchListPopup)
  if (mapLoadTimer) clearTimeout(mapLoadTimer)
  disposeBasemapCheck?.()
  applyBasemapMode = null
  scene?.destroy()
})
</script>

<template>
  <div class="map-wrapper" :class="{ 'local-map': !referenceBasemap }">
    <div class="basemap-status" role="status" aria-live="polite">
      <span>{{ basemapLabel }}</span>
      <span title="赛题提供脱敏数据，现有投影标注为假定本地坐标；保留管线形状，不作真实道路配准">脱敏管线 · 位置仅供演示</span>
    </div>
    <a v-if="usingFallbackBasemap" class="basemap-attribution" href="https://www.openstreetmap.org/copyright" target="_blank" rel="noopener noreferrer">© OpenStreetMap contributors</a>
    <div ref="containerRef" class="map-canvas"></div>
    <div v-if="loading" class="loading">加载管网数据中…</div>
    <div v-if="errorMsg || mapWarning" class="error" role="status">{{ errorMsg || mapWarning }}</div>

    <!--
      右上角管段搜索条：上行只放搜索控件，命中提示与「当前管段」信息另起一行，
      否则一行挤不下会把输入框压窄。
    -->
    <div v-if="!props.minimal" class="search-bar">
      <div class="search-row">
        <span class="search-label">🔍 管段查询</span>
        <input
          v-model="searchKeyword"
          type="text"
          class="search-input"
          list="pipe-options"
          placeholder="选择或输入管段编号 (BH) / ID"
          @keydown.enter="searchPipe"
        />
        <datalist id="pipe-options">
          <option v-for="p in pipeOptions" :key="p.id" :value="p.label">
            DN{{ p.diameter }} · {{ p.roadName || '-' }}
          </option>
        </datalist>
        <button class="search-btn" @click="searchPipe">定位</button>
        <button v-if="currentPipe" class="search-btn ghost" @click="clearSelection">清除</button>
      </div>
      <div class="search-shift-tip">
        按住 <kbd>Shift</kbd> 移到管段上：青色预选高亮，单击选中
      </div>
      <div v-if="searchHint || currentPipe" class="search-info">
        <span v-if="searchHint" class="search-hint" :class="{ err: searchHint.includes('未找到') }">
          {{ searchHint }}
        </span>
        <span v-if="currentPipe" class="search-current">
          ⭐ 当前管段：
          <b>{{ currentPipe.properties.bh || ('管段-' + currentPipe.properties.id) }}</b>
          · DN{{ currentPipe.properties.diameter }} · {{ currentPipe.properties.roadName || '-' }}
        </span>
      </div>
    </div>

    <div v-if="!props.minimal" class="panel">
      <h3>🌐 管网地图</h3>
      <p class="meta">
          数据源: <b>risk_pipe</b> 库导出 ({{ totalCount }} 段) ·
          几何版本 <b>{{ geomVersion || '—' }}</b>
        </p>

      <!-- 显示模式 -->
      <div class="section-title">管线着色模式</div>
      <div class="mode-buttons">
        <button
          class="mode-btn"
          :class="{ active: displayMode === 'risk' }"
          @click="displayMode = 'risk'"
        >风险</button>
        <button
          class="mode-btn"
          :class="{ active: displayMode === 'pressure' }"
          @click="displayMode = 'pressure'"
        >压力</button>
        <button
          class="mode-btn"
          :class="{ active: displayMode === 'flow' }"
          @click="displayMode = 'flow'"
        >流量</button>
        <button
          class="mode-btn"
          :class="{ active: displayMode === 'material' }"
          @click="displayMode = 'material'"
        >管材</button>
        <button
          class="mode-btn"
          :class="{ active: displayMode === 'age' }"
          @click="displayMode = 'age'"
        >管龄</button>
      </div>
      <div class="mode-hint">
        <span v-if="displayMode === 'risk'">规则分四档（≥75 高 / ≥60 较高 / ≥45 中 / &lt;45 低）</span>
        <span v-else-if="displayMode === 'pressure'">按 PRESS 渐变（低蓝→高红）</span>
        <span v-else-if="displayMode === 'flow'">按 FLOW 渐变（小→紫）</span>
        <span v-else-if="displayMode === 'age'">按管龄渐变（新绿→老红）</span>
        <span v-else>按管材（CL）着色</span>
      </div>

      <!-- 风险阈值 -->
      <div class="section-title">风险阈值 ≥ {{ riskThreshold }}</div>
      <input
        type="range"
        min="0"
        max="100"
        step="5"
        v-model.number="riskThreshold"
        class="threshold-slider"
      />
      <div class="hint">{{ visiblePipes().length }} 条管段满足</div>

      <!-- 最小管径 -->
      <div class="section-title">最小管径 DN{{ minDiameter }}</div>
      <input
        type="range"
        min="0"
        max="1000"
        step="50"
        v-model.number="minDiameter"
        class="threshold-slider"
      />

      <!-- 几何编辑（P2-5）：仅具备 gis:edit 的账号可见 -->
      <template v-if="canEditGeom">
        <div class="section-title">几何编辑</div>
        <button
          type="button"
          class="geom-entry-btn"
          :class="{ active: editingGeom }"
          :disabled="!currentPipe || !currentPipe.properties.bh"
          @click="editingGeom = !editingGeom"
        >{{ editingGeom ? '关闭几何编辑' : (currentPipe ? '几何编辑：拖动端点 / 打断 / 合并' : '先定位一条管段') }}</button>
      </template>

      <!-- 图层开关 -->
      <div class="section-title">图层</div>
      <label class="row-toggle" title="外部道路仅供参考，未与脱敏管线作真实地理配准">
        <input type="checkbox" v-model="referenceBasemap" />
        道路底图（参考）
      </label>
      <label class="row-toggle">
        <input type="checkbox" :checked="showPipes" @change="togglePipes" />
        管线
      </label>
      <label class="row-toggle">
        <input type="checkbox" checked disabled />
        当前管段高亮
      </label>
    </div>

    <div v-if="!props.minimal" class="legend">
      <strong>管网图例</strong>

      <div v-if="displayMode === 'risk'" class="legend-section">
        <h4>风险分级</h4>
        <div v-for="lv in RISK_LEVELS" :key="lv" class="legend-item">
          <div class="line-swatch" :style="{ background: RISK_LEVEL_COLORS[lv] }"></div>
          <span>{{ lv }}（{{ RISK_LEVEL_RANGES[lv] }}）</span>
        </div>
      </div>

      <div v-else-if="displayMode === 'pressure'" class="legend-section">
        <h4>运行压力 (MPa)</h4>
        <div class="legend-gradient" :style="{ background: PRESSURE_GRADIENT }"></div>
        <div class="legend-scale"><span>0.05</span><span>0.30</span><span>0.60</span></div>
      </div>

      <div v-else-if="displayMode === 'flow'" class="legend-section">
        <h4>流量 (m³/h)</h4>
        <div class="legend-gradient" :style="{ background: FLOW_GRADIENT }"></div>
        <div class="legend-scale"><span>0</span><span>600</span><span>1200</span></div>
      </div>

      <div v-else-if="displayMode === 'age'" class="legend-section">
        <h4>管龄 (年)</h4>
        <div class="legend-gradient" :style="{ background: AGE_GRADIENT }"></div>
        <div class="legend-scale"><span>0</span><span>20</span><span>40</span><span>≥60</span></div>
      </div>

      <div v-else class="legend-section">
        <h4>管材</h4>
        <div v-for="m in MATERIAL_LEGEND" :key="m.name" class="legend-item">
          <div class="line-swatch" :style="{ background: m.color }"></div>
          <span>{{ m.name }}</span>
        </div>
      </div>

      <div class="legend-section">
        <div class="legend-item">
          <div
            class="line-swatch"
            :style="{ background: `repeating-linear-gradient(90deg, ${HIGHLIGHT_COLOR} 0 6px, transparent 6px 10px)` }"
          ></div>
          <span>当前管段（品红虚线）</span>
        </div>
      </div>
    </div>
  <!-- 几何编辑面板（P2-5） -->
    <PipeGeomEditor
      v-if="editingGeom && currentPipe && currentPipe.properties.bh && sceneRef"
      :pipe-no="currentPipe.properties.bh"
      :scene="sceneRef"
      :container="containerRef"
      :pipes="geomEditorPipes"
      @close="closeGeomEditor"
      @drawing="onGeomDrawing"
      @applied="onGeomApplied"
    />
  </div>
</template>

<style scoped>
.basemap-status { position: absolute; top: 16px; left: 16px; height: fit-content; z-index: 1000; display: flex; flex-wrap: wrap; gap: 4px 12px; max-width: calc(100% - 20px); padding: 5px 8px; border-radius: 4px; background: rgba(15,23,42,.9); color: #e2e8f0; font-size: 12px; pointer-events: none; }
.basemap-attribution { position: absolute; bottom: 2px; right: 3px; z-index: 30; padding: 2px 5px; color: #1e40af; background: rgba(255,255,255,.94); font-size: 12px; }

.map-wrapper { width: 100%; height: calc(100vh - 60px); position: relative; }
.local-map .map-canvas { background-color: #0d1b2a; background-image: linear-gradient(rgba(148,163,184,.1) 1px, transparent 1px), linear-gradient(90deg, rgba(148,163,184,.1) 1px, transparent 1px); background-size: 40px 40px; }
.map-canvas { width: 100%; height: 100%; position: relative; z-index: 0; }
.loading {
  position: absolute; top: 50%; left: 50%; transform: translate(-50%, -50%);
  background: rgba(0,0,0,.8); color: #fff; padding: 10px 20px; border-radius: 4px;
  z-index: 1001;
}
.error {
  position: absolute; top: 60px; left: 50%; transform: translateX(-50%);
  background: rgba(231,76,60,.95); color: #fff; padding: 8px 18px; border-radius: 4px;
  font-size: 13px; z-index: 1000;
}

/* 右上角管段搜索条：上下两行（上行搜索控件、下行命中/当前管段） */
.search-bar {
  position: absolute; top: 16px; right: 16px;
  background: rgba(0,0,0,.92); color: #fff;
  padding: 8px 14px; border-radius: 6px;
  display: flex; flex-direction: column; gap: 6px;
  font-size: 13px; border: 1px solid #facc15;
  z-index: 1001; max-width: calc(100% - 32px);
}
.search-row { display: flex; align-items: center; gap: 10px; }
.search-info {
  display: flex; align-items: center; gap: 10px;
  padding-top: 6px; border-top: 1px solid rgba(250, 204, 21, .25);
}
.search-label { color: #facc15; font-weight: 600; }
.search-input {
  border: 1px solid #4b5563; border-radius: 4px; padding: 5px 8px;
  background: #111827; color: #fff; font: inherit; width: 220px;
}
.search-input:focus { outline: 2px solid #facc15; border-color: transparent; }
.search-btn {
  background: #facc15; color: #111827; border: 0; border-radius: 4px;
  padding: 5px 12px; font-weight: 600; cursor: pointer; font: inherit;
}
.search-btn:hover { background: #eab308; }
.search-btn.ghost { background: transparent; color: #facc15; border: 1px solid #facc15; }
.search-btn.ghost:hover { background: rgba(250, 204, 21, .15); }
.search-hint { color: #d1d5db; font-size: 12px; }
.search-shift-tip { color: #9ca3af; font-size: 11px; }
.search-shift-tip kbd {
  background: #1f2937; border: 1px solid #4b5563; border-radius: 3px;
  padding: 0 4px; font-family: inherit; color: #e5e7eb;
}
.search-hint.err { color: #f87171; }
.search-current { color: #facc15; font-size: 12px; }
.search-current b { color: #fff; }

.panel {
  position: absolute; top: 70px; left: 16px;
  background: rgba(0,0,0,.92); color: #fff;
  padding: 12px 14px; border-radius: 6px;
  font-size: 12px; border: 1px solid #ff7800;
  z-index: 1000; max-width: 300px; min-width: 260px;
  max-height: calc(100vh - 92px); overflow-y: auto;
}
.panel h3 { margin: 0 0 6px 0; color: #ff7800; font-size: 14px; }
.meta { margin: 0 0 8px 0; color: #95a5a6; font-size: 11px; }
.link { color: #3498db; }
.section-title { font-size: 11px; color: #f39c12; margin: 8px 0 4px 0; border-bottom: 1px solid rgba(255,255,255,.1); padding-bottom: 4px; }
.row-toggle { display: flex; align-items: center; gap: 6px; padding: 3px 0; font-size: 12px; }
.hint { color: #95a5a6; font-size: 11px; margin-top: 6px; line-height: 1.4; }

.mode-buttons { display: flex; gap: 4px; }
.mode-btn {
  flex: 1; background: rgba(255,255,255,.06); color: #bdc3c7;
  border: 1px solid rgba(255,255,255,.12); border-radius: 3px;
  font-size: 11px; padding: 4px 0; cursor: pointer;
}
.mode-btn.active {
  background: rgba(52,152,219,.5); color: #fff; border-color: rgba(52,152,219,.8);
  box-shadow: 0 0 6px rgba(52,152,219,.5);
}
.mode-hint { font-size: 10px; color: #95a5a6; margin-top: 4px; line-height: 1.4; }

.threshold-slider { width: 100%; }

.geom-entry-btn {
  width: 100%; background: rgba(34,211,238,.12); color: #22d3ee;
  border: 1px solid rgba(34,211,238,.6); border-radius: 4px;
  font-size: 12px; padding: 6px 0; cursor: pointer;
}
.geom-entry-btn.active { background: rgba(34,211,238,.35); color: #fff; }
.geom-entry-btn:disabled { color: #7f8c8d; border-color: rgba(255,255,255,.15); background: transparent; cursor: not-allowed; }

.legend {
  position: absolute; bottom: 16px; right: 16px;
  background: rgba(0,0,0,.88); color: #fff;
  padding: 10px 14px; border-radius: 6px;
  font-size: 12px; max-width: 220px;
  border: 1px solid #3498db; z-index: 1000;
}
.legend strong { color: #3498db; display: block; margin-bottom: 6px; }
.legend-section { padding-top: 4px; margin-top: 6px; border-top: 1px solid rgba(255,255,255,.1); }
.legend-section h4 { margin: 0 0 4px 0; color: #f39c12; font-size: 11px; }
.legend-item { display: flex; align-items: center; gap: 6px; margin: 3px 0; font-size: 11px; }
.line-swatch { width: 24px; height: 4px; border-radius: 2px; }
.legend-gradient { height: 10px; border-radius: 3px; margin: 4px 0 2px; }
.legend-scale { display: flex; justify-content: space-between; color: #95a5a6; font-size: 10px; }
</style>

<style>
/* L7 Popup 全局样式 */
.l7-popup-content {
  background: rgba(0,0,0,0.92) !important;
  border: 1px solid #3498db !important;
  border-radius: 6px !important;
  padding: 12px !important;
  color: #fff !important;
  font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', 'PingFang SC', 'Hiragino Sans GB', 'Microsoft YaHei', '微软雅黑', 'Noto Sans SC', 'Source Han Sans SC', 'WenQuanYi Micro Hei', Arial, sans-serif !important;
  box-shadow: 0 4px 16px rgba(0,0,0,0.5) !important;
}
.l7-popup-close-button { color: #fff !important; }
.match-row:hover { background: rgba(250, 204, 21, .15); }
</style>
