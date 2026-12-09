<script setup lang="ts">
/**
 * P2-5 管段几何编辑器（叠加在地图上）。
 *
 * 操作模型：
 * - 新增管道：先显式选锚点端（起点/终点，不默认）→ 用地图点选/经纬度/方位角+距离逐点确认 →
 *   完成时做拓扑校验 → 保存为 N 条两点管段（属性默认继承锚点管段）。
 * - 打断：按距端点的米数精确打断（支持从起点 / 从终点量取），可切换前段 / 后段谁用新管段号。
 * - 合并：切到「合并」后，面板列出 1 米内相连的管段，点选一条即可合并。
 *
 * 像素与经纬度换算兼容原生 maplibre（project / unproject）与 L7 包装层（lngLatToContainer / containerToLngLat）。
 */
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import {
  createPipes,
  fetchPipeGeometry,
  mergePipes,
  rollbackPipeGeometry,
  splitPipe,
  type PipeCreateParams,
  type PipeCreateResult,
  type PipeGeomRevision,
  type PipeGeometryDetail,
  type PipeGeometryUpdateResult,
  type PipeMergeResult,
  type PipeSplitResult,
} from '@/api/gis'

type Mode = 'create' | 'split' | 'merge'
type AnchorEnd = 'start' | 'end'
type PointMode = 'map' | 'lnglat' | 'bearing'

const props = defineProps<{
  pipeNo: string
  /** L7 Scene 实例：用 scene.getMap() 拿到经纬度/像素换算能力 */
  scene: any
  /** 地图容器 DOM，用于把鼠标位置换算成容器内像素 */
  container?: HTMLElement
  /** 现有管段（管段号 + 坐标），用于节点吸附与相交校验 */
  pipes?: { pipeNo: string; coordinates: [number, number][] }[]
}>()

const emit = defineEmits<{
  (e: 'close'): void
  /** 新增管道进入/退出绘制态：父组件据此屏蔽地图点选管段 */
  (e: 'drawing', active: boolean): void
  (
    e: 'applied',
    payload: {
      action: 'edit' | 'split' | 'merge' | 'create' | 'rollback'
      data: PipeGeometryUpdateResult | PipeSplitResult | PipeMergeResult | PipeCreateResult
    },
  ): void
}>()

const mode = ref<Mode>('create')
const detail = ref<PipeGeometryDetail | null>(null)
const coords = ref<[number, number][]>([])
const pixels = ref<{ x: number; y: number }[]>([])
const splitPixel = ref<{ x: number; y: number } | null>(null)
const loading = ref(false)
const saving = ref(false)
const errorMsg = ref('')
const notice = ref('')
/** 地图顶部瞬时提示（自动消失）：绘制被拦截等即时反馈，避免「点了没反应」 */
const drawTip = ref('')
let drawTipTimer: number | null = null
function showDrawTip(msg: string) {
  drawTip.value = msg
  if (drawTipTimer !== null) window.clearTimeout(drawTipTimer)
  drawTipTimer = window.setTimeout(() => {
    drawTipTimer = null
    drawTip.value = ''
  }, 2600)
}
const reason = ref('')
const absorbPipeNo = ref('')
// 合并候选的悬停预览（鼠标移到候选行上时，也画出合并范围）
const hoverNeighborNo = ref('')

// ── 面板拖动：fixed 悬浮，不受地图容器裁剪 ──────────────────────────
const panelRef = ref<HTMLElement | null>(null)
const panelStyle = ref<Record<string, string>>({})
let dragOffset = { x: 0, y: 0 }
let dragging = false
function startDrag(e: PointerEvent) {
  if (e.button !== 0) return
  const panel = panelRef.value
  if (!panel) return
  const rect = panel.getBoundingClientRect()
  dragOffset = { x: e.clientX - rect.left, y: e.clientY - rect.top }
  dragging = true
  panelStyle.value = { left: `${rect.left}px`, top: `${rect.top}px`, bottom: 'auto' }
  window.addEventListener('pointermove', onDrag)
  window.addEventListener('pointerup', stopDrag)
}
function onDrag(e: PointerEvent) {
  const panel = panelRef.value
  if (!dragging || !panel) return
  const rect = panel.getBoundingClientRect()
  const left = Math.min(Math.max(0, e.clientX - dragOffset.x), window.innerWidth - rect.width)
  const top = Math.min(Math.max(0, e.clientY - dragOffset.y), window.innerHeight - rect.height)
  panelStyle.value = { left: `${left}px`, top: `${top}px`, bottom: 'auto' }
}
function stopDrag() {
  dragging = false
  window.removeEventListener('pointermove', onDrag)
  window.removeEventListener('pointerup', stopDrag)
}
const mergeBox = ref<{ x: number; y: number; w: number; h: number } | null>(null)
// 打断：按米数输入（不再依赖地图点选）
const distanceInput = ref('')
const fromEnd = ref(false)
// 打断后的两段管段号：默认前段保留原管段号，后段填写新号（两个都是输入框，可互换）
const startName = ref('')
const endName = ref('')

// ── 新增管道（create 模式）────────────────────────────────────────
/** 锚点端：必须显式选择，不设默认值 */
const createAnchorEnd = ref<AnchorEnd | ''>('')
/** 已确认的新增点（不含锚点本身） */
const createPoints = ref<[number, number][]>([])
/** 点「完成」后置 true：结束绘制态但保留结果待保存 */
const createDone = ref(false)
const pointMode = ref<PointMode>('map')
/** 待确认点（虚线预览），确认后才落入 createPoints */
const draftPoint = ref<[number, number] | null>(null)
const draftHint = ref('')
const draftPixel = ref<{ x: number; y: number } | null>(null)
const createAnchorPixel = ref<{ x: number; y: number } | null>(null)
const createPixels = ref<{ x: number; y: number }[]>([])
// 三种定点输入
const lngInput = ref('')
const latInput = ref('')
const bearingInput = ref('')
const bearingDistInput = ref('')
// 完成校验结果
const createChecked = ref(false)
const createFreeEnd = ref(false)
const allowFreeEnd = ref(false)
// 继承属性（初始值取 detail）
const createMaterial = ref('')
const createDiameter = ref('')
const createPressure = ref('')
const createDepth = ref('')

const topology = computed(() => detail.value?.topology ?? null)
const neighbors = computed(() =>
  [...(topology.value?.neighbors ?? [])].sort((a, b) => a.gapM - b.gapM),
)
/** 当前要并入的管段：已选中的优先，其次是鼠标悬停的候选 */
const mergeTargetNo = computed(() =>
  mode.value === 'merge' ? absorbPipeNo.value || hoverNeighborNo.value : '',
)
const mergeTarget = computed(
  () => neighbors.value.find((n) => n.pipeNo === mergeTargetNo.value) ?? null,
)
const revisions = computed(() => detail.value?.revisions ?? [])
const canSubmit = computed(() => !saving.value && reason.value.trim().length >= 2)

// ── 新增管道：派生状态 ────────────────────────────────────────────
/** 绘制态：已选锚点端且未点完成 */
const isDrawing = computed(
  () => mode.value === 'create' && createAnchorEnd.value !== '' && !createDone.value,
)
/** 锚点坐标（复用原管段端点，不新建点） */
const anchorPoint = computed<[number, number] | null>(() => {
  const list = detail.value?.coordinates
  if (!list?.length) return null
  return createAnchorEnd.value === 'end' ? list[list.length - 1] : list[0]
})
/** 锚点 + 已确认点 */
const createAllPoints = computed<[number, number][]>(() =>
  anchorPoint.value ? [anchorPoint.value, ...createPoints.value] : [...createPoints.value],
)
/** 当前绘制末点：优先最后一个新点，否则锚点 */
const lastCreatePoint = computed<[number, number] | null>(() => {
  const list = createPoints.value
  if (list.length) return list[list.length - 1]
  return anchorPoint.value
})
const createTotalLengthM = computed(() => {
  const list = createAllPoints.value
  let sum = 0
  for (let i = 0; i < list.length - 1; i += 1) sum += segmentLengthM(list[i], list[i + 1])
  return sum
})
/** 当前段 = 末个落点 → 待确认点 */
const currentSegLengthM = computed(() => {
  const last = lastCreatePoint.value
  const draft = draftPoint.value
  if (!last || !draft) return null
  return segmentLengthM(last, draft)
})
/** 预计新管段号（SGD + 8 位流水，最终由后端分配并查重） */
const pipeNoPreview = computed(() => {
  let max = 0
  for (const p of props.pipes ?? []) {
    const m = /^SGD(\d+)$/.exec(p.pipeNo.trim())
    if (m) {
      const n = Number(m[1])
      if (n > max) max = n
    }
  }
  if (max <= 0) return [] as string[]
  return createPoints.value.map((_, i) => `SGD${String(max + 1 + i).padStart(8, '0')}`)
})
const createSolidPoints = computed(() => {
  const pts: { x: number; y: number }[] = []
  if (createAnchorPixel.value) pts.push(createAnchorPixel.value)
  pts.push(...createPixels.value)
  return pts.map((p) => `${p.x.toFixed(1)},${p.y.toFixed(1)}`).join(' ')
})
const createDraftPoints = computed(() => {
  const last = createPixels.value.length
    ? createPixels.value[createPixels.value.length - 1]
    : createAnchorPixel.value
  const draft = draftPixel.value
  if (!last || !draft) return ''
  return `${last.x.toFixed(1)},${last.y.toFixed(1)} ${draft.x.toFixed(1)},${draft.y.toFixed(1)}`
})
/** 已确认点标记：锚点绿色、转折点橙色 */
const createMarkers = computed(() => {
  const list: { x: number; y: number; kind: 'anchor' | 'turn'; label: string }[] = []
  if (createAnchorPixel.value) {
    list.push({ ...createAnchorPixel.value, kind: 'anchor', label: '锚点' })
  }
  createPixels.value.forEach((p, i) => {
    list.push({ ...p, kind: 'turn', label: createPoints.value.length > 1 ? `转折点 ${i + 1}` : '转折点' })
  })
  return list
})

// ── 米数打断计算 ──────────────────────────────────────────────────
function segmentLengthM(a: [number, number], b: [number, number]) {
  const R = 6371000
  const lat1 = (a[1] * Math.PI) / 180
  const lat2 = (b[1] * Math.PI) / 180
  const dLat = lat2 - lat1
  const dLng = ((b[0] - a[0]) * Math.PI) / 180
  const s =
    Math.sin(dLat / 2) ** 2 + Math.cos(lat1) * Math.cos(lat2) * Math.sin(dLng / 2) ** 2
  return 2 * R * Math.asin(Math.min(1, Math.sqrt(s)))
}

const totalLengthM = computed(() => {
  let sum = 0
  for (let i = 0; i < coords.value.length - 1; i += 1) {
    sum += segmentLengthM(coords.value[i], coords.value[i + 1])
  }
  return sum
})

const distanceValue = computed(() => {
  const v = Number(distanceInput.value)
  return Number.isFinite(v) ? v : NaN
})

/** 打断点经纬度：按米数沿折线行走，fromEnd 时从终点往回量 */
const splitPoint = computed<[number, number] | null>(() => {
  const d = distanceValue.value
  const list = coords.value
  if (!Number.isFinite(d) || d <= 0 || list.length < 2) return null
  const total = totalLengthM.value
  if (d >= total) return null
  const target = fromEnd.value ? total - d : d
  let walked = 0
  for (let i = 0; i < list.length - 1; i += 1) {
    const a = list[i]
    const b = list[i + 1]
    const len = segmentLengthM(a, b)
    if (walked + len >= target) {
      const t = len === 0 ? 0 : (target - walked) / len
      return [a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t]
    }
    walked += len
  }
  return null
})

/** 打断点落在第几条线段上（用于把预览折线拆成前段 / 后段两种颜色） */
const splitSegIndex = computed(() => {
  const d = distanceValue.value
  const list = coords.value
  if (!Number.isFinite(d) || d <= 0 || list.length < 2) return -1
  const total = totalLengthM.value
  if (d >= total) return -1
  const target = fromEnd.value ? total - d : d
  let walked = 0
  for (let i = 0; i < list.length - 1; i += 1) {
    const len = segmentLengthM(list[i], list[i + 1])
    if (walked + len >= target) return i
    walked += len
  }
  return -1
})

/** 起点侧 / 终点侧两段长度（米） */
const startSideLengthM = computed(() => {
  const d = distanceValue.value
  if (!Number.isFinite(d) || !splitPoint.value) return null
  return fromEnd.value ? totalLengthM.value - d : d
})
const endSideLengthM = computed(() => {
  const d = distanceValue.value
  if (!Number.isFinite(d) || !splitPoint.value) return null
  return fromEnd.value ? d : totalLengthM.value - d
})

/** 打断预览：前段（起点侧）绿色、后段（终点侧）橙色，直观看出从哪断 */
const splitPreview = computed(() => {
  const k = splitSegIndex.value
  const sp = splitPixel.value
  if (k < 0 || !sp) return null
  const startPts: string[] = []
  for (let i = 0; i <= k; i += 1) {
    const p = pixels.value[i]
    if (p) startPts.push(`${p.x.toFixed(1)},${p.y.toFixed(1)}`)
  }
  startPts.push(`${sp.x.toFixed(1)},${sp.y.toFixed(1)}`)
  const endPts: string[] = [`${sp.x.toFixed(1)},${sp.y.toFixed(1)}`]
  for (let i = k + 1; i < pixels.value.length; i += 1) {
    const p = pixels.value[i]
    if (p) endPts.push(`${p.x.toFixed(1)},${p.y.toFixed(1)}`)
  }
  return { start: startPts.join(' '), end: endPts.join(' ') }
})

const startIsOriginal = computed(() => startName.value.trim() === props.pipeNo)
const endIsOriginal = computed(() => endName.value.trim() === props.pipeNo)
/** 前段用新号、后段保留原号时为 true（后端按此决定哪段写原行） */
const swapNames = computed(() => !startIsOriginal.value && endIsOriginal.value)
/** 新管段号 = 两个输入框里不是原管段号的那个 */
const newPipeNo = computed(() => (startIsOriginal.value ? endName.value.trim() : startName.value.trim()))

/** 交换按钮只是对调两个输入框的内容 */
function swapNameInputs() {
  const tmp = startName.value
  startName.value = endName.value
  endName.value = tmp
  errorMsg.value = ''
}

/**
 * 拿到真正的地图实例。
 * 注意：L7 的 Scene 没有 getMap()，Scene.map 是地图服务（BaseMapService），
 * 原生 maplibre 实例在它的 .map 属性上。之前只调 getMap() 拿到 null，
 * 导致打断点像素全是 -9999，地图上什么标记都看不到。
 */
function mapApi(): any {
  const s: any = props.scene
  if (!s) return null
  if (typeof s.getMap === 'function') {
    const m = s.getMap()
    if (m) return m
  }
  const service = s.map
  if (service?.map) return service.map
  if (service) return service
  return null
}

/** 经纬度 → 容器像素：原生 maplibre 用 project，L7 包装层用 lngLatToContainer */
function toPixel(map: any, lng: number, lat: number) {
  if (typeof map?.project === 'function') return map.project([lng, lat])
  if (typeof map?.lngLatToContainer === 'function') return map.lngLatToContainer([lng, lat])
  return null
}

/** 容器像素 → 经纬度：原生 maplibre 用 unproject，L7 包装层用 containerToLngLat */
function toLngLat(map: any, x: number, y: number) {
  if (typeof map?.unproject === 'function') return map.unproject([x, y])
  if (typeof map?.containerToLngLat === 'function') return map.containerToLngLat([x, y])
  return null
}

function samePoint(a?: { x: number; y: number } | null, b?: { x: number; y: number } | null) {
  if (!a || !b) return !a && !b
  return Math.abs(a.x - b.x) < 0.2 && Math.abs(a.y - b.y) < 0.2
}

/** 合并范围：当前管段 + 被并入管段的外接矩形（像素，留出边距） */
function computeMergeBox(map: any) {
  const target = mergeTarget.value
  const list = target?.coordinates
  if (!target || !list?.length) return null
  const pts = [...coords.value, ...list]
    .map((c) => toPixel(map, c[0], c[1]))
    .filter(Boolean) as { x: number; y: number }[]
  if (pts.length < 2) return null
  let minX = Infinity
  let minY = Infinity
  let maxX = -Infinity
  let maxY = -Infinity
  for (const p of pts) {
    if (p.x < minX) minX = p.x
    if (p.y < minY) minY = p.y
    if (p.x > maxX) maxX = p.x
    if (p.y > maxY) maxY = p.y
  }
  const pad = 14
  return { x: minX - pad, y: minY - pad, w: maxX - minX + pad * 2, h: maxY - minY + pad * 2 }
}

function sameBox(a: typeof mergeBox.value, b: typeof mergeBox.value) {
  if (!a || !b) return !a && !b
  return (
    Math.abs(a.x - b.x) < 0.2 &&
    Math.abs(a.y - b.y) < 0.2 &&
    Math.abs(a.w - b.w) < 0.2 &&
    Math.abs(a.h - b.h) < 0.2
  )
}

/** 新增管道绘制层的像素换算：锚点 / 已确认点 / 待确认点 */
function updateCreatePixels(map: any) {
  const anchor = anchorPoint.value
  const ap = anchor ? toPixel(map, anchor[0], anchor[1]) : null
  const nextAnchor = ap ? { x: ap.x, y: ap.y } : null
  if (!samePoint(nextAnchor, createAnchorPixel.value)) createAnchorPixel.value = nextAnchor

  const next: { x: number; y: number }[] = []
  for (const c of createPoints.value) {
    const p = toPixel(map, c[0], c[1])
    next.push(p ? { x: p.x, y: p.y } : { x: -9999, y: -9999 })
  }
  const changed =
    next.length !== createPixels.value.length ||
    next.some((p, i) => !samePoint(p, createPixels.value[i]))
  if (changed) createPixels.value = next

  const draft = draftPoint.value
  const dp = draft ? toPixel(map, draft[0], draft[1]) : null
  const nextDraft = dp ? { x: dp.x, y: dp.y } : null
  if (!samePoint(nextDraft, draftPixel.value)) draftPixel.value = nextDraft
}

function updatePixels() {
  const map = mapApi()
  if (!map) return
  const next: { x: number; y: number }[] = []
  for (const c of coords.value) {
    const p = toPixel(map, c[0], c[1])
    next.push(p ? { x: p.x, y: p.y } : { x: -9999, y: -9999 })
  }
  // 有明显变化才回写，避免地图静止时每帧都触发重渲染
  const changed =
    next.length !== pixels.value.length ||
    next.some((p, i) => !samePoint(p, pixels.value[i]))
  if (changed) pixels.value = next

  if (mode.value === 'create') updateCreatePixels(map)

  const sp = splitPoint.value
  const p = sp ? toPixel(map, sp[0], sp[1]) : null
  const nextSplit = p ? { x: p.x, y: p.y } : null
  if (!samePoint(nextSplit, splitPixel.value)) splitPixel.value = nextSplit

  // 合并范围外框：跟着地图平移/缩放一起更新
  const nextBox = computeMergeBox(map)
  if (!sameBox(nextBox, mergeBox.value)) mergeBox.value = nextBox
}

let rafId = 0
function startFollow() {
  const tick = () => {
    updatePixels()
    rafId = requestAnimationFrame(tick)
  }
  rafId = requestAnimationFrame(tick)
}

async function load() {
  loading.value = true
  errorMsg.value = ''
  notice.value = ''
  try {
    const data = await fetchPipeGeometry(props.pipeNo)
    detail.value = data
    const list = data.coordinates.map((c) => [c[0], c[1]] as [number, number])
    coords.value = list.map((c) => [c[0], c[1]] as [number, number])
    absorbPipeNo.value = ''
    hoverNeighborNo.value = ''
    fromEnd.value = false
    startName.value = props.pipeNo
    endName.value = ''
    distanceInput.value = data.lengthM > 0.4 ? (data.lengthM / 2).toFixed(1) : ''
    // 新增管道的默认继承属性
    createMaterial.value = data.material ?? ''
    createDiameter.value = data.diameterMm != null ? String(data.diameterMm) : ''
    createPressure.value = data.pressureMpa != null ? String(data.pressureMpa) : ''
    createDepth.value = data.depthM != null ? String(data.depthM) : ''
    resetCreateState()
    updatePixels()
  } catch (e: any) {
    errorMsg.value = e?.message || '加载管段几何失败'
  } finally {
    loading.value = false
  }
}

// ── 新增管道：几何校验 ────────────────────────────────────────────
function cross(o: [number, number], a: [number, number], b: [number, number]) {
  return (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0])
}

/** 严格内部相交：端点相接（含 T 接）放行，只有真正穿过才返回 true */
function strictIntersect(
  a: [number, number],
  b: [number, number],
  c: [number, number],
  d: [number, number],
) {
  const d1 = cross(c, d, a)
  const d2 = cross(c, d, b)
  const d3 = cross(a, b, c)
  const d4 = cross(a, b, d)
  return ((d1 > 0 && d2 < 0) || (d1 < 0 && d2 > 0)) && ((d3 > 0 && d4 < 0) || (d3 < 0 && d4 > 0))
}

/** 起点 NODE_CROSS_TOLERANCE_M 内的管段视为节点处交叠（吸附误差 / 重复录入老管），不判穿越 */
const NODE_CROSS_TOLERANCE_M = 3

/** 点到线段近似米距（局部等距投影，2 米级判定足够） */
function pointToSegmentM(p: [number, number], a: [number, number], b: [number, number]) {
  const kx = 111320 * Math.cos((p[1] * Math.PI) / 180)
  const ky = 110540
  const ax = (a[0] - p[0]) * kx
  const ay = (a[1] - p[1]) * ky
  const bx = (b[0] - p[0]) * kx
  const by = (b[1] - p[1]) * ky
  const dx = bx - ax
  const dy = by - ay
  const len2 = dx * dx + dy * dy
  const t = len2 === 0 ? 0 : Math.max(0, Math.min(1, -(ax * dx + ay * dy) / len2))
  return Math.hypot(ax + t * dx, ay + t * dy)
}

/** 该管段是否经过 p 附近 tol 米内 */
function pipeNearPoint(cs: [number, number][], p: [number, number], tol: number) {
  if (cs.length === 1) return segmentLengthM(p, cs[0]) <= tol
  for (let i = 0; i < cs.length - 1; i += 1) {
    if (pointToSegmentM(p, cs[i], cs[i + 1]) <= tol) return true
  }
  return false
}

/**
 * 新段穿过哪条现有管段（无则 null）。
 * 起点附近的管段（节点处平行/重叠的相邻管段）放行，否则从端点出发的合理延伸
 * 会被紧贴的两条老管误拦——与后端 NODE_CROSS_TOLERANCE_M 同一条规则。
 */
function crossingPipe(a: [number, number], b: [number, number]) {
  for (const pipe of props.pipes ?? []) {
    const cs = pipe.coordinates
    if (!cs?.length) continue
    if (pipeNearPoint(cs, a, NODE_CROSS_TOLERANCE_M)) continue
    for (let i = 0; i < cs.length - 1; i += 1) {
      if (strictIntersect(a, b, cs[i], cs[i + 1])) return pipe.pipeNo
    }
  }
  return null
}

/** 1 米内最近的现有管段端点（吸附 / 连通判定） */
function nearestNode(p: [number, number]) {
  let best: { pipeNo: string; role: string; coord: [number, number] } | null = null
  let bestD = 1
  for (const pipe of props.pipes ?? []) {
    const cs = pipe.coordinates
    if (!cs?.length) continue
    const ends: [[number, number], string][] =
      cs.length > 1
        ? [[cs[0], '起点'], [cs[cs.length - 1], '终点']]
        : [[cs[0], '起点']]
    for (const [c, role] of ends) {
      // 便宜的度差预筛（约 100 m），避免遍历所有管段做球面距离
      if (Math.abs(c[0] - p[0]) > 0.001 || Math.abs(c[1] - p[1]) > 0.001) continue
      const d = segmentLengthM(p, c)
      if (d <= bestD) {
        bestD = d
        best = { pipeNo: pipe.pipeNo, role, coord: [c[0], c[1]] }
      }
    }
  }
  return best
}

function normalizeBearing(deg: number) {
  return ((deg % 360) + 360) % 360
}

/** 大圆公式：从 from 沿真北顺时针方位角走 distanceM 得到终点 */
function destinationPoint(
  from: [number, number],
  bearingDeg: number,
  distanceM: number,
): [number, number] {
  const R = 6371000
  const br = (normalizeBearing(bearingDeg) * Math.PI) / 180
  const lat1 = (from[1] * Math.PI) / 180
  const lng1 = (from[0] * Math.PI) / 180
  const dr = distanceM / R
  const lat2 = Math.asin(
    Math.sin(lat1) * Math.cos(dr) + Math.cos(lat1) * Math.sin(dr) * Math.cos(br),
  )
  const lng2 =
    lng1 +
    Math.atan2(
      Math.sin(br) * Math.sin(dr) * Math.cos(lat1),
      Math.cos(dr) - Math.sin(lat1) * Math.sin(lat2),
    )
  return [(((lng2 * 180) / Math.PI + 540) % 360) - 180, (lat2 * 180) / Math.PI]
}

// ── 新增管道：地图点选（原生 maplibre click / mousemove）───────────
let drawMap: any = null

function eventLngLat(e: any): [number, number] | null {
  const ll = e?.lngLat
  if (ll && Number.isFinite(ll.lng) && Number.isFinite(ll.lat)) return [ll.lng, ll.lat]
  const map = mapApi()
  const x = e?.point?.x
  const y = e?.point?.y
  if (map && Number.isFinite(x) && Number.isFinite(y)) {
    const p = toLngLat(map, x, y)
    if (p) return [p.lng, p.lat]
  }
  return null
}

function setDraftFromLngLat(ll: [number, number], snap: boolean) {
  if (snap) {
    const node = nearestNode(ll)
    if (node) {
      draftPoint.value = node.coord
      draftHint.value = `已连接至节点 ${node.pipeNo} ${node.role}`
      return
    }
  }
  draftPoint.value = [ll[0], ll[1]]
  draftHint.value = ''
}

function onDrawMove(e: any) {
  if (!isDrawing.value || pointMode.value !== 'map') return
  const ll = eventLngLat(e)
  if (!ll) return
  setDraftFromLngLat(ll, true)
}

function onDrawClick(e: any) {
  if (!isDrawing.value || pointMode.value !== 'map') return
  if (!draftPoint.value) {
    const ll = eventLngLat(e)
    if (!ll) return
    setDraftFromLngLat(ll, true)
  }
  confirmCreatePoint()
}

function attachDrawListeners() {
  const map = mapApi()
  if (!map || typeof map.on !== 'function') return
  if (drawMap === map) return
  detachDrawListeners()
  drawMap = map
  map.on('click', onDrawClick)
  map.on('mousemove', onDrawMove)
}

function detachDrawListeners() {
  if (!drawMap) return
  try {
    drawMap.off?.('click', onDrawClick)
    drawMap.off?.('mousemove', onDrawMove)
  } catch {
    /* 忽略：地图已销毁 */
  }
  drawMap = null
}

// ── 新增管道：右键结束绘制（等同「完成」）─────────────────────────
let ctxContainer: HTMLElement | null = null

function onDrawContextMenu(ev: MouseEvent) {
  if (!isDrawing.value) return
  ev.preventDefault()
  ev.stopPropagation()
  finishCreate()
}

function attachContextMenu() {
  const map = mapApi()
  const el: HTMLElement | null =
    map?.getContainer?.() ?? map?.getMapContainer?.() ?? props.container ?? null
  if (!el || el === ctxContainer) return
  detachContextMenu()
  ctxContainer = el
  el.addEventListener('contextmenu', onDrawContextMenu, true)
}

function detachContextMenu() {
  if (!ctxContainer) return
  ctxContainer.removeEventListener('contextmenu', onDrawContextMenu, true)
  ctxContainer = null
}

// ── 新增管道：落点 / 撤销 / 取消 / 完成 / 保存 ────────────────────
function confirmCreatePoint() {
  if (!isDrawing.value) return
  const p = draftPoint.value
  if (!p) {
    showDrawTip('请先移动鼠标或输入坐标，生成待确认点')
    return
  }
  const last = lastCreatePoint.value
  if (!last) {
    showDrawTip('请先选择起点 / 终点')
    return
  }
  if (segmentLengthM(last, p) < 1) {
    showDrawTip('距离过短，可能为重复点，请重新确认')
    return
  }
  // 自身折线自相交（相邻段共享端点，严格内部相交不会命中）
  const pts = createAllPoints.value
  for (let i = 0; i < pts.length - 1; i += 1) {
    if (strictIntersect(last, p, pts[i], pts[i + 1])) {
      showDrawTip('新增管道自相交，请调整落点')
      return
    }
  }
  const crossed = crossingPipe(last, p)
  if (crossed) {
    showDrawTip(`新增管段将与管段 ${crossed} 相交，请调整落点`)
    return
  }
  createPoints.value = [...createPoints.value, [p[0], p[1]]]
  draftPoint.value = null
  draftHint.value = ''
  lngInput.value = ''
  latInput.value = ''
  createDone.value = false
  createChecked.value = false
  createFreeEnd.value = false
  allowFreeEnd.value = false
  errorMsg.value = ''
  notice.value = ''
  // 方位角模式下按同一方向/距离继续预览下一段
  if (pointMode.value === 'bearing') draftFromBearingInputs()
}

function undoCreatePoint() {
  if (!createPoints.value.length) {
    showDrawTip('没有可撤销的落点')
    return
  }
  createPoints.value = createPoints.value.slice(0, -1)
  draftPoint.value = null
  draftHint.value = ''
  createDone.value = false
  createChecked.value = false
  createFreeEnd.value = false
  allowFreeEnd.value = false
  errorMsg.value = ''
  notice.value = ''
}

function resetCreateState() {
  createAnchorEnd.value = ''
  createPoints.value = []
  draftPoint.value = null
  draftHint.value = ''
  draftPixel.value = null
  createAnchorPixel.value = null
  createPixels.value = []
  createDone.value = false
  createChecked.value = false
  createFreeEnd.value = false
  allowFreeEnd.value = false
  lngInput.value = ''
  latInput.value = ''
  bearingInput.value = ''
  bearingDistInput.value = ''
}

function cancelCreate() {
  resetCreateState()
  errorMsg.value = ''
  notice.value = ''
}

function finishCreate() {
  if (mode.value !== 'create') return
  if (!createAnchorEnd.value) {
    showDrawTip('请先选择起点 / 终点')
    return
  }
  if (!createPoints.value.length) {
    showDrawTip('至少需要绘制 1 段（先确认 1 个新点）')
    return
  }
  const pts = createAllPoints.value
  for (let i = 1; i < pts.length; i += 1) {
    if (segmentLengthM(pts[i - 1], pts[i]) < 1) {
      showDrawTip('存在距离过短的重复顶点，请撤销后重绘')
      return
    }
  }
  for (let i = 0; i < pts.length - 1; i += 1) {
    for (let j = i + 2; j < pts.length - 1; j += 1) {
      if (strictIntersect(pts[i], pts[i + 1], pts[j], pts[j + 1])) {
        showDrawTip('新增管道自相交，请调整位置')
        return
      }
    }
  }
  for (let i = 0; i < pts.length - 1; i += 1) {
    const crossed = crossingPipe(pts[i], pts[i + 1])
    if (crossed) {
      showDrawTip(`第 ${i + 1} 段将与管段 ${crossed} 相交，请调整位置`)
      return
    }
  }
  const end = pts[pts.length - 1]
  const node = nearestNode(end)
  createFreeEnd.value = !node
  createChecked.value = true
  createDone.value = true
  draftPoint.value = null
  draftHint.value = ''
  errorMsg.value = ''
  notice.value = node ? '拓扑校验通过，无孤立端点 / 重复顶点' : ''
}

async function saveCreated() {
  if (!createChecked.value) {
    finishCreate()
    if (!createChecked.value) return
  }
  const why = requireReason()
  if (!why) return
  if (!createAnchorEnd.value) {
    errorMsg.value = '请先选择起点 / 终点'
    return
  }
  if (createFreeEnd.value && !allowFreeEnd.value) {
    errorMsg.value = '存在自由端点，请勾选「允许保留自由端点」后再保存'
    return
  }
  const params: PipeCreateParams = {
    anchorEnd: createAnchorEnd.value,
    points: createPoints.value.map((c) => [c[0], c[1]] as [number, number]),
    reason: why,
  }
  const material = createMaterial.value.trim()
  if (material) params.material = material
  const diameter = Number(createDiameter.value)
  if (createDiameter.value.trim() && Number.isFinite(diameter)) params.diameterMm = diameter
  const pressure = Number(createPressure.value)
  if (createPressure.value.trim() && Number.isFinite(pressure)) params.pressureMpa = pressure
  const depth = Number(createDepth.value)
  if (createDepth.value.trim() && Number.isFinite(depth)) params.depthM = depth

  saving.value = true
  errorMsg.value = ''
  notice.value = ''
  try {
    const data = await createPipes(props.pipeNo, params)
    const msg =
      data.message ||
      `已新增 ${data.created.length} 段管道（共 ${data.totalLengthM.toFixed(1)} m）`
    reason.value = ''
    resetCreateState()
    await load()
    notice.value = msg
    emit('applied', { action: 'create', data })
  } catch (e: any) {
    errorMsg.value = e?.message || '新增管道失败'
  } finally {
    saving.value = false
  }
}

// 经纬度输入：合法即生成虚线预览
function draftFromLngLatInputs() {
  const lng = Number(lngInput.value)
  const lat = Number(latInput.value)
  const ok =
    lngInput.value.trim() !== '' &&
    latInput.value.trim() !== '' &&
    Number.isFinite(lng) &&
    Number.isFinite(lat) &&
    Math.abs(lng) <= 180 &&
    Math.abs(lat) <= 90
  draftPoint.value = ok ? [lng, lat] : null
  draftHint.value = ''
}

// 方位角 + 距离：合法即按大圆公式算出终点预览
function draftFromBearingInputs() {
  const bearing = Number(bearingInput.value)
  const distance = Number(bearingDistInput.value)
  const last = lastCreatePoint.value
  const ok =
    bearingInput.value.trim() !== '' &&
    bearingDistInput.value.trim() !== '' &&
    Number.isFinite(bearing) &&
    Number.isFinite(distance) &&
    distance > 0 &&
    !!last
  draftPoint.value = ok && last ? destinationPoint(last, bearing, distance) : null
  draftHint.value = ''
}

watch([lngInput, latInput], () => {
  if (mode.value !== 'create' || pointMode.value !== 'lnglat' || createDone.value) return
  draftFromLngLatInputs()
})

watch([bearingInput, bearingDistInput], () => {
  if (mode.value !== 'create' || pointMode.value !== 'bearing' || createDone.value) return
  draftFromBearingInputs()
})

// 切换定点方式时清空待确认点，并在经纬度 / 方位角模式下按已有输入重算预览
watch(pointMode, () => {
  draftPoint.value = null
  draftHint.value = ''
  if (mode.value !== 'create' || createDone.value) return
  if (pointMode.value === 'lnglat') draftFromLngLatInputs()
  else if (pointMode.value === 'bearing') draftFromBearingInputs()
})

// ── 提交 ─────────────────────────────────────────────────────────
function requireReason(): string | null {
  const value = reason.value.trim()
  if (value.length < 2) {
    errorMsg.value = '请填写不少于 2 个字的编辑原因'
    return null
  }
  if (value.length > 200) {
    errorMsg.value = '编辑原因不能超过 200 个字'
    return null
  }
  return value
}

function splitError(): string | null {
  const d = distanceValue.value
  const total = totalLengthM.value
  if (!Number.isFinite(d) || d <= 0) return '请填写打断距离（米）'
  if (total < 0.4) return '管段太短，无法打断'
  if (d < 0.2 || d > total - 0.2) {
    return `打断距离需在 0.2 ~ ${(total - 0.2).toFixed(1)} 米之间（全长 ${total.toFixed(1)} 米）`
  }
  const start = startName.value.trim()
  const end = endName.value.trim()
  if (!start || !end) return '前段、后段的管段号都要填写'
  if (start === end) return '两段管段号不能相同'
  if (start !== props.pipeNo && end !== props.pipeNo) {
    return `两段中必须有一段保留原管段号 ${props.pipeNo}`
  }
  return null
}

async function doSplit() {
  const why = requireReason()
  if (!why) return
  const invalid = splitError()
  if (invalid) {
    errorMsg.value = invalid
    return
  }
  saving.value = true
  errorMsg.value = ''
  notice.value = ''
  try {
    const data = await splitPipe(props.pipeNo, {
      distanceM: distanceValue.value,
      fromEnd: fromEnd.value,
      swapNames: swapNames.value,
      newPipeNo: newPipeNo.value.trim(),
      reason: why,
    })
    const msg = data.message || '已打断'
    reason.value = ''
    await load()
    // 打断完成：清空距离，地图上的黄色打断点随之隐藏
    distanceInput.value = ''
    notice.value = msg
    emit('applied', { action: 'split', data })
  } catch (e: any) {
    errorMsg.value = e?.message || '打断失败'
  } finally {
    saving.value = false
  }
}

async function doMerge() {
  const why = requireReason()
  if (!why) return
  if (!absorbPipeNo.value.trim()) {
    errorMsg.value = '请从相连管段列表中选择一条'
    return
  }
  saving.value = true
  errorMsg.value = ''
  notice.value = ''
  try {
    const data = await mergePipes(props.pipeNo, absorbPipeNo.value.trim(), why)
    const msg = data.message || '已合并'
    reason.value = ''
    absorbPipeNo.value = ''
    await load()
    notice.value = msg
    emit('applied', { action: 'merge', data })
  } catch (e: any) {
    errorMsg.value = e?.message || '合并失败'
  } finally {
    saving.value = false
  }
}

const ACTION_LABEL: Record<string, string> = {
  edit: '拖动改线',
  split: '打断',
  merge: '合并',
  create: '新增管道',
  rollback: '回退',
}

function actionLabel(action: string) {
  return ACTION_LABEL[action] ?? action
}

/** 回退到某条修订记录“修改前”的几何（后端会再写一条 rollback 修订，历史可继续追溯） */
async function doRollback(rev: PipeGeomRevision) {
  const why = requireReason()
  if (!why) return
  const when = rev.revisedAt || `#${rev.id}`
  if (!window.confirm(`确认把管段 ${props.pipeNo} 回退到「${actionLabel(rev.action)} · ${when}」之前吗？`)) {
    return
  }
  saving.value = true
  errorMsg.value = ''
  notice.value = ''
  try {
    const data = await rollbackPipeGeometry(props.pipeNo, rev.id, why)
    const msg = data.message || '已回退'
    reason.value = ''
    await load()
    notice.value = msg
    emit('applied', { action: 'rollback', data })
  } catch (e: any) {
    errorMsg.value = e?.message || '回退失败'
  } finally {
    saving.value = false
  }
}

function switchMode(next: Mode) {
  if (mode.value === next) return
  if (mode.value === 'create') resetCreateState()
  mode.value = next
  if (next === 'create') resetCreateState()
  absorbPipeNo.value = ''
  errorMsg.value = ''
  notice.value = ''
}

function close() {
  emit('drawing', false)
  emit('close')
}

watch(
  () => props.pipeNo,
  () => {
    void load()
  },
)

// 绘制态开关：通知父组件屏蔽地图点选管段；「地图点选」挂 maplibre 点击/移动事件，右键结束绘制始终生效
watch(
  [isDrawing, pointMode],
  () => {
    emit('drawing', isDrawing.value)
    if (isDrawing.value) attachContextMenu()
    else detachContextMenu()
    if (isDrawing.value && pointMode.value === 'map') attachDrawListeners()
    else detachDrawListeners()
  },
  { immediate: true },
)

onMounted(() => {
  void load()
  startFollow()
})

onBeforeUnmount(() => {
  cancelAnimationFrame(rafId)
  if (drawTipTimer !== null) window.clearTimeout(drawTipTimer)
  stopDrag()
  detachDrawListeners()
  detachContextMenu()
  emit('drawing', false)
})
</script>

<template>
  <div class="geom-overlay">
    <!-- 绘制被拦截时的顶部瞬时提示（自动消失） -->
    <div v-if="drawTip" class="geom-toast">{{ drawTip }}</div>
    <svg class="geom-canvas" width="100%" height="100%">
      <!-- 合并模式：半透明外框圈出本次合并的范围（自身 + 被并入管段） -->
      <template v-if="mode === 'merge' && mergeBox">
        <rect
          :x="mergeBox.x"
          :y="mergeBox.y"
          :width="mergeBox.w"
          :height="mergeBox.h"
          rx="10"
          class="geom-merge-box"
        />
        <text :x="mergeBox.x + 10" :y="mergeBox.y + 18" class="geom-merge-label">
          合并范围 · {{ pipeNo }} + {{ mergeTargetNo }}
        </text>
      </template>
      <!-- 新增管道：已生成段实线、anchor→待确认点虚线，已落点用实心点 -->
      <template v-if="mode === 'create'">
        <polyline
          v-if="createSolidPoints"
          :points="createSolidPoints"
          class="geom-create-line"
        />
        <polyline
          v-if="createDraftPoints"
          :points="createDraftPoints"
          class="geom-create-draft"
        />
        <template v-for="(m, i) in createMarkers" :key="'cm' + i">
          <circle :cx="m.x" :cy="m.y" r="5" :class="['geom-create-dot', m.kind]" />
          <text :x="m.x + 9" :y="m.y - 8" class="geom-create-label">{{ m.label }}</text>
        </template>
        <circle
          v-if="draftPixel"
          :cx="draftPixel.x"
          :cy="draftPixel.y"
          r="5"
          class="geom-create-draft-dot"
        />
      </template>
      <!-- 打断模式：前段（起点侧）绿色、后段（终点侧）橙色，直观标出断在哪 -->
      <template v-if="mode === 'split' && splitPreview">
        <polyline :points="splitPreview.start" class="geom-preview split-start" />
        <polyline :points="splitPreview.end" class="geom-preview split-end" />
      </template>
    </svg>

    <div
      v-if="mode === 'split' && splitPixel"
      class="geom-split-marker"
      :style="{ left: splitPixel.x + 'px', top: splitPixel.y + 'px' }"
    >
      <span class="geom-split-dot" />
      <span class="geom-split-label">
        打断点 · 距{{ fromEnd ? '终点' : '起点' }} {{ distanceValue.toFixed(1) }} m
        （前段 {{ startSideLengthM?.toFixed(1) }} m / 后段 {{ endSideLengthM?.toFixed(1) }} m）
      </span>
    </div>
  </div>

  <div ref="panelRef" class="geom-panel" :style="panelStyle">
    <div class="geom-head" title="按住拖动面板" @pointerdown.stop="startDrag">
      <span>✏️ 几何编辑 · {{ pipeNo }}</span>
      <button type="button" class="geom-close" @pointerdown.stop @click="close">✕</button>
    </div>

    <div v-if="loading" class="geom-tip">加载管段几何…</div>

    <div class="geom-modes">
      <button type="button" :class="{ active: mode === 'create' }" @click="switchMode('create')">新增管道</button>
      <button type="button" :class="{ active: mode === 'split' }" @click="switchMode('split')">打断</button>
      <button type="button" :class="{ active: mode === 'merge' }" @click="switchMode('merge')">合并</button>
    </div>

    <div v-if="detail" class="geom-meta">
      长 <b>{{ detail.lengthM }} m</b> · 顶点 <b>{{ detail.points }}</b>
      <span v-if="topology" :class="['topo-badge', topology.valid ? 'ok' : 'bad']">
        {{ topology.valid ? `端点连通 ${topology.startLinks}/${topology.endLinks}` : '拓扑异常' }}
      </span>
    </div>

    <ul v-if="topology?.issues.length" class="geom-issues">
      <li v-for="(issue, i) in topology.issues" :key="i">{{ issue.message }}</li>
    </ul>

    <!-- 新增管道：从锚点管段的起点/终点延伸或补录 -->
    <div v-if="mode === 'create'" class="geom-form">
      <template v-if="!createAnchorEnd">
        <div class="geom-tip strong">选择锚点端（必须显式点击，不默认）：从 {{ pipeNo }} 的起点或终点延伸。</div>
        <div class="geom-seg geom-anchor-pick">
          <button type="button" @click="createAnchorEnd = 'start'">起点</button>
          <button type="button" @click="createAnchorEnd = 'end'">终点</button>
        </div>
      </template>
      <template v-else>
        <div class="geom-tip ok-tip">
          已连接：{{ pipeNo }} {{ createAnchorEnd === 'start' ? '起点' : '终点' }}
        </div>
        <div class="geom-actions geom-draw-actions">
          <button v-if="!createDone" type="button" class="primary" @click="finishCreate">完成</button>
          <button v-if="!createDone" type="button" :disabled="!createPoints.length" @click="undoCreatePoint">
            撤销上一点
          </button>
          <button type="button" class="ghost" @click="cancelCreate">取消</button>
          <button v-if="createDone" type="button" @click="createDone = false">继续绘制</button>
        </div>

        <div v-if="!createDone" class="geom-seg geom-tabs">
          <button type="button" :class="{ active: pointMode === 'map' }" @click="pointMode = 'map'">
            地图点选
          </button>
          <button type="button" :class="{ active: pointMode === 'lnglat' }" @click="pointMode = 'lnglat'">
            经纬度
          </button>
          <button type="button" :class="{ active: pointMode === 'bearing' }" @click="pointMode = 'bearing'">
            方位角+距离
          </button>
        </div>
        <div v-if="!createDone && pointMode === 'map'" class="geom-tip">
          移动鼠标生成虚线预览，单击地图确认落点；落在现有管段端点 1 m 内会自动吸附；右键结束绘制（等同「完成」）。
        </div>
        <div v-if="!createDone && pointMode === 'lnglat'" class="geom-row">
          <input
            v-model="lngInput"
            class="geom-input"
            type="text"
            inputmode="decimal"
            placeholder="经度 lng（如 116.397）"
          />
          <input
            v-model="latInput"
            class="geom-input"
            type="text"
            inputmode="decimal"
            placeholder="纬度 lat（如 39.908）"
          />
        </div>
        <template v-if="!createDone && pointMode === 'bearing'">
          <div class="geom-row">
            <input
              v-model="bearingInput"
              class="geom-input"
              type="number"
              step="0.1"
              placeholder="方位角（°，真北顺时针 0–360）"
            />
            <input
              v-model="bearingDistInput"
              class="geom-input"
              type="number"
              min="0"
              step="0.01"
              placeholder="距离（m，两位小数）"
            />
          </div>
          <div class="geom-tip mute">
            基准：真北 = 0°，顺时针增加（90° = 正东）；允许负值或 &gt;360，自动归一化。
          </div>
        </template>
        <div v-if="!createDone" class="geom-draft-row">
          <span v-if="draftPoint" class="geom-draft-text">
            待确认 <b>{{ draftPoint[0].toFixed(6) }}, {{ draftPoint[1].toFixed(6) }}</b>
          </span>
          <span v-else class="geom-tip mute">尚无待确认点</span>
          <button type="button" :disabled="!draftPoint" @click="confirmCreatePoint">确认落点</button>
        </div>
        <div v-if="draftHint" class="geom-tip link-tip">{{ draftHint }}</div>

        <div class="geom-stats">
          <span>累计长度 <b>{{ createTotalLengthM.toFixed(2) }} m</b></span>
          <span>已生成段数 <b>{{ createPoints.length }}</b></span>
          <span>当前段 <b>{{ currentSegLengthM != null ? currentSegLengthM.toFixed(2) : '—' }} m</b></span>
        </div>
        <div class="geom-tip">
          预计新管段号
          <b>{{
            pipeNoPreview.length
              ? pipeNoPreview.length > 1
                ? `${pipeNoPreview[0]} … ${pipeNoPreview[pipeNoPreview.length - 1]}`
                : pipeNoPreview[0]
              : 'SGD########'
          }}</b>
          （最终由后端分配，落库前查重）
        </div>

        <div v-if="createChecked">
          <div v-if="createFreeEnd" class="geom-tip bad-tip">
            存在自由端点（延伸/补录），默认阻断保存。
          </div>
          <div v-else class="geom-ok">拓扑校验通过，无孤立端点 / 重复顶点</div>
          <label v-if="createFreeEnd" class="geom-check">
            <input v-model="allowFreeEnd" type="checkbox" /> 允许保留自由端点
          </label>
        </div>

        <div class="geom-subtitle">新管段属性（默认继承 {{ pipeNo }}，可修改）</div>
        <div class="geom-grid2">
          <input
            v-model="createMaterial"
            class="geom-input"
            type="text"
            maxlength="40"
            placeholder="材质（如 球墨铸铁）"
          />
          <input v-model="createDiameter" class="geom-input" type="number" min="0" step="1" placeholder="管径 mm" />
          <input v-model="createPressure" class="geom-input" type="number" min="0" step="0.01" placeholder="压力 MPa" />
          <input v-model="createDepth" class="geom-input" type="number" min="0" step="0.01" placeholder="埋深 m" />
        </div>
      </template>
    </div>

    <!-- 打断：按米数 -->
    <div v-else-if="mode === 'split'" class="geom-form">
      <div class="geom-row">
        <input
          v-model="distanceInput"
          class="geom-input"
          type="number"
          min="0"
          step="0.1"
          placeholder="打断距离（米）"
        />
        <div class="geom-seg">
          <button type="button" :class="{ active: !fromEnd }" @click="fromEnd = false">从起点算</button>
          <button type="button" :class="{ active: fromEnd }" @click="fromEnd = true">从终点算</button>
        </div>
      </div>
      <div v-if="startSideLengthM != null" class="geom-tip">
        前段（起点侧）<b>{{ startSideLengthM.toFixed(1) }} m</b> ·
        后段（终点侧）<b>{{ endSideLengthM?.toFixed(1) }} m</b>（全长 {{ totalLengthM.toFixed(1) }} m）
      </div>
      <div v-else class="geom-tip mute">
        管段全长 {{ totalLengthM.toFixed(1) }} m，可填写 0.2 ~ {{ Math.max(0, totalLengthM - 0.2).toFixed(1) }} m。
      </div>

      <div class="geom-names">
        <label class="geom-name-row">
          <span>前段（起点侧）</span>
          <input
            v-model="startName"
            class="geom-input name-input"
            :class="{ original: startIsOriginal }"
            type="text"
            maxlength="40"
            placeholder="前段管段号"
          />
        </label>
        <label class="geom-name-row">
          <span>后段（终点侧）</span>
          <input
            v-model="endName"
            class="geom-input name-input"
            :class="{ original: endIsOriginal }"
            type="text"
            maxlength="40"
            placeholder="后段管段号（新号）"
          />
        </label>
        <button type="button" class="geom-swap" @click="swapNameInputs">
          ⇄ 交换两段管段号
        </button>
        <div class="geom-tip mute">绿色 = 保留原管段号</div>
      </div>
    </div>

    <!-- 合并 -->
    <div v-else class="geom-form">
      <div class="geom-tip strong">选一条 1 米内相连的管段并入</div>
      <div v-if="!neighbors.length" class="geom-tip mute">1 米内没有相连管段，无法合并。</div>
      <div v-else class="geom-options">
        <button
          v-for="n in neighbors"
          :key="n.pipeNo"
          type="button"
          class="geom-option"
          :class="{ picked: absorbPipeNo === n.pipeNo }"
          @click="absorbPipeNo = n.pipeNo"
          @mouseenter="hoverNeighborNo = n.pipeNo"
          @mouseleave="hoverNeighborNo = ''"
        >
          <span class="geom-option-main">{{ n.pipeNo }}</span>
          <span class="geom-option-gap">间隙 {{ n.gapM }} m</span>
          <span class="geom-option-check">{{ absorbPipeNo === n.pipeNo ? '✓' : '' }}</span>
        </button>
      </div>
      <div class="geom-tip">被并入管段将删除；有工单/爆管记录的会被拒绝</div>
    </div>

    <input v-model="reason" class="geom-input" type="text" maxlength="200" placeholder="编辑原因（必填，≥2 字）" />

    <div class="geom-actions">
      <button
        v-if="mode === 'create'"
        type="button"
        class="primary"
        :disabled="!canSubmit || !createPoints.length || (createFreeEnd && !allowFreeEnd)"
        @click="saveCreated"
      >
        {{ saving ? '保存中…' : '保存几何' }}
      </button>
      <button v-else-if="mode === 'split'" type="button" class="primary" :disabled="!canSubmit" @click="doSplit">
        {{ saving ? '处理中…' : '确认打断' }}
      </button>
      <button v-else type="button" class="primary" :disabled="!canSubmit || !neighbors.length" @click="doMerge">
        {{ saving ? '处理中…' : '合并所选管段' }}
      </button>
      <button type="button" class="ghost" :disabled="loading" @click="load">重新校验</button>
    </div>

    <div v-if="errorMsg" class="geom-error">{{ errorMsg }}</div>
    <div v-if="notice" class="geom-notice">{{ notice }}</div>

    <div v-if="revisions.length" class="geom-history">
      <div class="geom-subtitle">修改历史（可回退）</div>
      <div v-for="r in revisions" :key="r.id" class="geom-history-row">
        <div class="geom-history-head">
          <b>{{ actionLabel(r.action) }}</b>
          <span class="geom-history-time">{{ r.revisedAt || '-' }}</span>
          <button
            v-if="r.rollbackable"
            type="button"
            class="geom-rollback"
            :disabled="saving || loading"
            title="恢复到这次修改之前的几何"
            @click="doRollback(r)"
          >
            回退
          </button>
        </div>
        <div class="geom-history-meta">
          {{ r.operator }}
          <template v-if="r.lengthBefore != null && r.lengthAfter != null">
            · {{ r.lengthBefore }}m → {{ r.lengthAfter }}m
          </template>
          <template v-if="r.reason"> · {{ r.reason }}</template>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.geom-overlay {
  position: absolute;
  inset: 0;
  pointer-events: none;
  z-index: 900;
}
.geom-canvas {
  position: absolute;
  inset: 0;
  pointer-events: none;
}
.geom-preview {
  fill: none;
  stroke: #22d3ee;
  stroke-width: 2;
  stroke-dasharray: 6 4;
  opacity: 0.9;
}
.geom-preview.split-start {
  stroke: #22c55e;
  stroke-width: 4;
  stroke-dasharray: none;
  opacity: 1;
}
.geom-preview.split-end {
  stroke: #f97316;
  stroke-width: 4;
  stroke-dasharray: none;
  opacity: 1;
}
/* 合并范围外框：半透明填充 + 虚线描边 */
.geom-merge-box {
  fill: rgba(56, 189, 248, 0.12);
  stroke: #38bdf8;
  stroke-width: 1.5;
  stroke-dasharray: 8 6;
  pointer-events: none;
}
.geom-merge-label {
  fill: #38bdf8;
  font-size: 12px;
  font-weight: 600;
  paint-order: stroke;
  stroke: rgba(15, 23, 42, 0.75);
  stroke-width: 3;
  pointer-events: none;
}
.geom-split-marker {
  position: absolute;
  pointer-events: none;
  white-space: nowrap;
  z-index: 2;
}
.geom-split-dot {
  position: absolute;
  left: -8px;
  top: -8px;
  display: block;
  width: 16px;
  height: 16px;
  border-radius: 50%;
  background: #facc15;
  border: 2px solid #111827;
  box-shadow: 0 0 0 3px rgba(250, 204, 21, 0.45);
}
.geom-split-dot::before {
  content: '';
  position: absolute;
  inset: -7px;
  border-radius: 50%;
  border: 2px solid rgba(250, 204, 21, 0.8);
  animation: geom-pulse 1.4s ease-out infinite;
}
@keyframes geom-pulse {
  0% { transform: scale(0.55); opacity: 0.95; }
  100% { transform: scale(1.7); opacity: 0; }
}
.geom-split-label {
  position: absolute;
  left: 14px;
  top: 12px;
  background: rgba(0, 0, 0, 0.85);
  color: #facc15;
  font-size: 11px;
  padding: 1px 6px;
  border-radius: 3px;
  border: 1px solid rgba(250, 204, 21, 0.5);
}

.geom-panel {
  position: fixed;
  left: 16px;
  bottom: 16px;
  width: 360px;
  max-height: calc(100vh - 80px);
  overflow-y: auto;
  background: rgba(0, 0, 0, 0.94);
  color: #fff;
  border: 1px solid #22d3ee;
  border-radius: 6px;
  padding: 10px 12px;
  font-size: 12px;
  line-height: 1.5;
  z-index: 1002;
}
.geom-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  color: #22d3ee;
  font-weight: 700;
  font-size: 13px;
  margin-bottom: 8px;
  cursor: move;
  user-select: none;
}
.geom-close {
  background: transparent;
  border: 0;
  color: #9ca3af;
  cursor: pointer;
  font-size: 14px;
}
.geom-modes { display: flex; gap: 4px; margin-bottom: 8px; }
.geom-modes button {
  flex: 1;
  background: rgba(255, 255, 255, 0.06);
  color: #bdc3c7;
  border: 1px solid rgba(255, 255, 255, 0.12);
  border-radius: 3px;
  font-size: 11px;
  padding: 5px 0;
  cursor: pointer;
}
.geom-modes button.active {
  background: rgba(34, 211, 238, 0.25);
  color: #fff;
  border-color: rgba(34, 211, 238, 0.8);
}
.geom-meta { color: #d1d5db; margin-bottom: 6px; }
.geom-meta b { color: #fff; }
.topo-badge {
  margin-left: 6px;
  padding: 1px 6px;
  border-radius: 8px;
  font-size: 11px;
}
.topo-badge.ok { background: rgba(34, 197, 94, 0.2); color: #4ade80; }
.topo-badge.bad { background: rgba(239, 68, 68, 0.2); color: #f87171; }
.geom-issues { margin: 0 0 8px; padding-left: 16px; color: #fbbf24; }
.geom-tip { color: #9ca3af; font-size: 11px; margin-bottom: 6px; }
.geom-tip.strong { color: #e5e7eb; }
.geom-tip.mute { color: #6b7280; }
.geom-tip.ok-tip { color: #4ade80; }
.geom-tip b { color: #fff; }
.geom-form { margin-bottom: 8px; }
.geom-input {
  width: 100%;
  box-sizing: border-box;
  border: 1px solid #4b5563;
  border-radius: 4px;
  padding: 5px 8px;
  background: #111827;
  color: #fff;
  font: inherit;
  margin-bottom: 6px;
}
.geom-input:focus { outline: 2px solid #22d3ee; border-color: transparent; }
.geom-row { display: flex; gap: 6px; align-items: flex-start; }
.geom-row .geom-input { flex: 1; margin-bottom: 6px; }
.geom-seg { display: flex; flex: none; }
.geom-seg button {
  background: #111827;
  color: #9ca3af;
  border: 1px solid #4b5563;
  padding: 5px 6px;
  font: inherit;
  font-size: 11px;
  cursor: pointer;
  white-space: nowrap;
}
.geom-seg button:first-child { border-radius: 4px 0 0 4px; }
.geom-seg button:last-child { border-radius: 0 4px 4px 0; border-left: 0; }
.geom-seg button.active { background: rgba(34, 211, 238, 0.25); color: #fff; border-color: #22d3ee; }
.geom-names {
  background: rgba(255, 255, 255, 0.06);
  border-radius: 4px;
  padding: 6px 8px;
  margin-bottom: 6px;
}
.geom-names .name-old { color: #4ade80; }
.geom-names .name-new { color: #facc15; }
.geom-name-row {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 4px;
}
.geom-name-row > span {
  flex: none;
  width: 88px;
  color: #d1d5db;
  font-size: 11px;
}
.geom-name-row .name-input {
  flex: 1;
  margin-bottom: 0;
}
.name-input.original {
  border-color: #22c55e;
  color: #86efac;
}
.geom-swap {
  margin-top: 4px;
  width: 100%;
  background: transparent;
  color: #22d3ee;
  border: 1px dashed #22d3ee;
  border-radius: 4px;
  padding: 4px 0;
  font: inherit;
  font-size: 11px;
  cursor: pointer;
}
.geom-swap:hover { background: rgba(34, 211, 238, 0.12); }
.geom-options {
  display: flex;
  flex-direction: column;
  gap: 4px;
  margin-bottom: 6px;
  max-height: 150px;
  overflow-y: auto;
}
.geom-option {
  display: flex;
  align-items: center;
  gap: 8px;
  background: rgba(255, 255, 255, 0.05);
  border: 1px solid rgba(255, 255, 255, 0.15);
  border-radius: 4px;
  color: #d1d5db;
  padding: 5px 8px;
  font: inherit;
  cursor: pointer;
  text-align: left;
}
.geom-option.picked { border-color: #facc15; color: #facc15; background: rgba(250, 204, 21, 0.1); }
.geom-option-main { flex: 1; font-weight: 600; }
.geom-option-gap { color: #9ca3af; font-size: 11px; }
.geom-option.picked .geom-option-gap { color: #facc15; }
.geom-option-check { width: 12px; text-align: center; }
.geom-actions { display: flex; gap: 6px; margin-bottom: 6px; }
.geom-actions button {
  flex: 1;
  border-radius: 4px;
  padding: 6px 0;
  font: inherit;
  font-weight: 600;
  cursor: pointer;
  border: 1px solid transparent;
}
.geom-actions button.primary { background: #0891b2; color: #fff; }
.geom-actions button.primary:disabled { background: #374151; color: #9ca3af; cursor: not-allowed; }
.geom-actions button.ghost { background: transparent; color: #22d3ee; border-color: #22d3ee; }
.geom-actions button.ghost:disabled { color: #4b5563; border-color: #374151; cursor: not-allowed; }
/* 顶部瞬时提示：不挡操作（pointer-events: none），2.6s 后自动消失 */
.geom-toast {
  position: absolute;
  top: 12px;
  left: 50%;
  transform: translateX(-50%);
  max-width: min(620px, 80%);
  padding: 7px 12px;
  border-radius: 6px;
  background: rgba(17, 24, 39, 0.94);
  border: 1px solid rgba(239, 68, 68, 0.6);
  color: #fecaca;
  font-size: 12px;
  line-height: 1.5;
  text-align: center;
  box-shadow: 0 8px 20px rgba(0, 0, 0, 0.35);
  pointer-events: none;
  z-index: 960;
}
.geom-error {
  background: rgba(239, 68, 68, 0.15);
  border: 1px solid rgba(239, 68, 68, 0.5);
  color: #fca5a5;
  border-radius: 4px;
  padding: 5px 8px;
  margin-bottom: 6px;
}
.geom-notice {
  background: rgba(34, 197, 94, 0.15);
  border: 1px solid rgba(34, 197, 94, 0.5);
  color: #86efac;
  border-radius: 4px;
  padding: 5px 8px;
  margin-bottom: 6px;
}
.geom-subtitle { color: #f39c12; border-bottom: 1px solid rgba(255, 255, 255, 0.1); padding-bottom: 3px; margin-bottom: 4px; }
.geom-history { max-height: 190px; overflow-y: auto; }
.geom-history-row {
  color: #d1d5db;
  margin-bottom: 6px;
  padding: 4px 6px;
  background: rgba(255, 255, 255, 0.04);
  border-radius: 4px;
}
.geom-history-head { display: flex; align-items: center; gap: 6px; }
.geom-history-time { color: #9ca3af; font-size: 11px; flex: 1; }
.geom-rollback {
  flex: none;
  background: transparent;
  color: #22d3ee;
  border: 1px solid #22d3ee;
  border-radius: 3px;
  padding: 1px 8px;
  font: inherit;
  font-size: 11px;
  cursor: pointer;
}
.geom-rollback:hover { background: rgba(34, 211, 238, 0.15); }
.geom-rollback:disabled { color: #4b5563; border-color: #374151; cursor: not-allowed; }
.geom-history-meta { color: #9ca3af; font-size: 11px; }

/* ── 新增管道 ───────────────────────────────────────────── */
.geom-create-line { fill: none; stroke: #22d3ee; stroke-width: 3; }
.geom-create-draft { fill: none; stroke: #f97316; stroke-width: 2; stroke-dasharray: 6 4; }
.geom-create-dot { stroke: #0b1220; stroke-width: 1.5; }
.geom-create-dot.anchor { fill: #22c55e; }
.geom-create-dot.turn { fill: #f97316; }
.geom-create-draft-dot { fill: none; stroke: #facc15; stroke-width: 2; stroke-dasharray: 2 2; }
.geom-create-label {
  fill: #e5e7eb;
  font-size: 10px;
  paint-order: stroke;
  stroke: rgba(11, 18, 32, 0.85);
  stroke-width: 3;
}
.geom-draw-actions { margin-bottom: 6px; }
.geom-draw-actions button { flex: 0 0 auto; padding: 5px 8px; font-size: 11px; }
.geom-anchor-pick { margin-bottom: 6px; }
.geom-anchor-pick button { flex: 1; padding: 6px 8px; }
.geom-tabs { margin-bottom: 6px; }
.geom-tabs button { flex: 1; }
.geom-draft-row {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 6px;
  font-size: 11px;
}
.geom-draft-row button {
  flex: none;
  background: #111827;
  color: #22d3ee;
  border: 1px solid #22d3ee;
  border-radius: 4px;
  padding: 4px 8px;
  font: inherit;
  font-size: 11px;
  cursor: pointer;
}
.geom-draft-row button:disabled { color: #4b5563; border-color: #374151; cursor: not-allowed; }
.geom-draft-text { flex: 1; color: #d1d5db; }
.geom-draft-text b { color: #facc15; }
.geom-stats { display: flex; flex-wrap: wrap; gap: 10px; font-size: 11px; color: #9ca3af; margin-bottom: 6px; }
.geom-stats b { color: #fff; }
.geom-tip.bad-tip { color: #f87171; }
.geom-tip.link-tip { color: #22d3ee; }
.geom-check { display: flex; align-items: center; gap: 6px; font-size: 11px; color: #fbbf24; margin-bottom: 6px; }
.geom-grid2 { display: grid; grid-template-columns: 1fr 1fr; gap: 6px; }
.geom-grid2 .geom-input { margin-bottom: 0; }
</style>