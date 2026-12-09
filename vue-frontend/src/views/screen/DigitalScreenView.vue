<script setup lang="ts">
/**
 * 数字孪生大屏（独立全屏页，路由 /screen）。
 *
 * 设计原则：**只读消费现有 API，业务逻辑零改动。**
 *   设备/工单 → /api/device/statistics、/api/order/statistics
 *   管网一张图 → /api/gis/overview（管段、漏点、遥测、DMA 平衡）
 *   应急态势  → /api/emergency/active
 *   管段风险  → /api/risk/overview/*（风险分档 + 排查优先级 Top5）
 *
 * 「实时预警」面板的数据**不走后端**：它来自 PipeScene 加载 7288 段真实管网时
 * 顺手筛出的静态预警清单（见 utils/realPipeNet.ts 的三条规则），随 `monitors`
 * 事件一次性上报。所以本页不再需要 WebSocket —— 原先的 useDashboardWs()
 * 只为这个面板服务，现已整条移除（该 composable 本身仍被 DashboardView 使用，
 * 文件保留）。遥测改由 /api/gis/overview 的 deviceReadings 承载（15s 轮询）。
 *
 * 三维场景（真实管网 + 天地图 + 地面透明度）交给 PipeScene 组件，
 * 本页只负责把业务数据排进大屏版式。
 */
import { ref, shallowRef, computed, onMounted, onUnmounted, watch, nextTick } from 'vue'
import { useRouter } from 'vue-router'
import * as echarts from 'echarts'
import PipeScene from '@/components/screen/PipeScene.vue'
import { fetchDeviceList } from '@/api/device'
import { fetchOrderStatistics } from '@/api/order'
import { fetchGisOverview, fetchEmergencyActive } from '@/api/gis'
import { fetchRiskSummary, fetchRiskPriority } from '@/api/risk'
import { REAL_ALERT_TOP_N, type RealPipeAlert } from '@/utils/realPipeNet'
import { RISK_LEVEL_COLORS, isRiskLevel } from '@/utils/riskLevel'
import type { DeviceResponse } from '@/types/device'
import type { GisOverviewResponse } from '@/types/gis'
import type { EmergencyActiveState } from '@/types/emergency'
import type { BaseMapKind } from '@/types/pipe'

const router = useRouter()

const orderStats = ref({ total: 0, pending: 0, inProgress: 0, completed: 0 })
const devices = ref<DeviceResponse[]>([])
const overview = ref<GisOverviewResponse | null>(null)
/**
 * 管段接口是否请求失败（后端未启动 / 网络异常）。
 * loadAll 用的是 Promise.allSettled，失败的请求会被静默忽略 —— 若不单独记录，
 * "后端挂了" 和 "接口通了但库里没数据" 在界面上完全一样，排查时会被误导。
 */
const gisLoadFailed = ref(false)
const emergency = ref<EmergencyActiveState | null>(null)
const sceneStatus = ref('正在初始化三维场景…')
const sceneLevel = ref<'info' | 'ok' | 'error'>('info')

/**
 * 地面透明度 0~1：**数值越大地面越透明**，1 = 地面完全消失、只剩地下管网。
 *
 * 注意别和 PipeScene 的 `groundAlpha` 搞混：那个是「不透明度」，两者互为 1−x。
 * 界面上给用户的就是"透明度"，拖到 100% 应当看不到地面、露出管道 —— 这才是直觉。
 */
const qs = new URLSearchParams(window.location.search)
const clamp01 = (v: number, d: number) => (Number.isFinite(v) ? Math.min(1, Math.max(0, v)) : d)
/**
 * 链接可带 ?trans=1（透明度）打开；也兼容旧参数 ?ground=0.35（那是不透明度）。
 *
 * 默认 0.45 是实测出来的"黄金位"：这个档位下底图街巷（胡同、路网）和彩色地下管网
 * 能同时看清，也就是"地图与地下管道一起半透明显示"的效果。
 *   调小（→0）  地面变实，偏向"纯净底图"
 *   调大（→1）  地面消失，偏向"纯净管网"（做管网专题时用）
 */
const groundTransparency = ref(
  qs.has('trans')
    ? clamp01(parseFloat(qs.get('trans') as string), 0.45)
    : qs.has('ground')
      ? clamp01(1 - parseFloat(qs.get('ground') as string), 0.45)
      : 0.45,
)
/** 传给三维场景的不透明度 = 1 − 透明度 */
const groundOpacity = computed(() => 1 - groundTransparency.value)
const showPipes = ref(true)
const showDevices = ref(true)
const showLeaks = ref(true)
/**
 * 声学落点演示（**默认关闭**）。
 *
 * 只在同一分区两台噪声记录仪的连线上按 38% 插值画一个点，用于讲清"两点之间可以
 * 估个位置"。没有时延、没有互相关、不代表定位精度 —— 所以默认不演示。
 */
const acousticDemoEnabled = ref(false)
/** 相关仪上下游：优先取设备列表里的 N1/N2，接口未就绪时退回演示区默认设备号 */
const acousticPair = computed(() => {
  const noiseMeters = devices.value.filter((d) => d.deviceType === 2)
  const upstream = noiseMeters.find((d) => d.deviceId.endsWith('-N1'))
  const downstream = noiseMeters.find((d) => d.deviceId.endsWith('-N2'))
  return {
    zoneId: upstream?.zoneId ?? downstream?.zoneId ?? 1,
    sensorA: upstream?.deviceId ?? 'HZ01-N1',
    sensorB: downstream?.deviceId ?? 'HZ01-N2',
  }
})
const acousticDemo = computed(() =>
  acousticDemoEnabled.value ? { ...acousticPair.value, ratio: 0.38 } : null,
)

/**
 * 真实管网是否用立体管渲染。
 *
 * 默认开（立体管）；`?pipe=line` 可切到像素宽线条 —— 低配机器上如果帧率撑不住
 * 就降级，或者演示时做 A/B 对比（"同一视角，线条 vs 立体管"）。
 * 两者着色口径完全一致，切换只影响几何形态。
 */
const pipe3d = ref(qs.get('pipe') !== 'line')

/**
 * 底图类型。img=天地图影像（看真实楼顶）、vec=天地图矢量（看城市建筑轮廓+路网）、
 * grid=程序化网格。前两种都需要 VITE_TIANDITU_KEY，没有 key 时会自动退到网格。
 */
const TD_KEY = (import.meta.env.VITE_TIANDITU_KEY ?? '').trim()
const hasTdKey = !!TD_KEY
const baseMap = ref<BaseMapKind>((qs.get('basemap') as BaseMapKind) || 'img')
/** 自动巡航也可由 URL 打开，便于演示/嵌入：/screen?ground=0&rotate=1 */
const autoRotate = ref(qs.get('rotate') === '1')

const sceneRef = ref<InstanceType<typeof PipeScene> | null>(null)
const chartRef = ref<HTMLDivElement | null>(null)
let chart: echarts.ECharts | null = null

const clock = ref('')
let clockTimer: ReturnType<typeof setInterval> | null = null
let refreshTimer: ReturnType<typeof setInterval> | null = null

/**
 * 遥测读数：直接取管网一张图接口的 deviceReadings（15s 轮询）。
 * 不再叠加 WebSocket 快照 —— 那条链路已从本页拆除。
 */
const telemetry = computed(() => overview.value?.deviceReadings ?? [])

const leakPoints = computed(() => overview.value?.leakPoints ?? [])

/** 业务管段：交给 PipeScene 沿真实管网走线绘制 */
const pipeSegments = computed(() => overview.value?.pipeSegments ?? [])

/**
 * 推演结果：交给 PipeScene 叠加应急管段图层。
 * 此前这份数据只用来显示 KPI 数字，大屏场景里看不到爆管/停水管段。
 */
const emergencyResult = computed(() =>
  emergency.value?.active ? emergency.value.simulation ?? null : null,
)

/** 真实管网规模，由 PipeScene 加载完 /gis/DemoPipes.geojson 后通过 network 事件上报 */
const netStats = ref({ segments: 0, nodes: 0 })

/**
 * 管段监测点，由 PipeScene 从真实管网采样后通过 monitors 事件上报。
 * 监测点与设备台账「管段即设备」同一套数据：台账共 ledgerTotal 段，
 * 大屏按网格采样其中 total 段，场景标记与流量/压力图都取各管段
 * 自身的运行压力（PRESS）与流量（FLOW）属性值。
 */
const monitorStats = ref<{ total: number; ledgerTotal: number }>({ total: 0, ledgerTotal: 0 })
const monitorPipes = ref<{ bh: string; road: string; pressure: number; flow: number }[]>([])

/**
 * 管段风险预警清单，由 PipeScene 加载真实管网时筛出、经 monitors 事件上报。
 *
 * 用 shallowRef 而不是 ref：这份清单是全量命中（本数据集 2552 条），
 * 深响应式会把每条都包成 Proxy（两万多个）却没任何用处 —— 清单是管段静态属性，
 * 一次赋值后就再也不变，只需在赋值时触发一次刷新。展示时再 slice 前 N 条。
 */
const pipeAlerts = shallowRef<RealPipeAlert[]>([])

/**
 * 管段风险统计 + 排查优先级 Top5（与「管网风险评估」页同一数据源：
 * /api/risk/overview/*，四档等级与综合评分口径完全一致）。
 */
const riskSummary = ref({ total: 0, high: 0, mid: 0 })
const topRisk = ref<{ bh: string; road: string; total: number; level: string }[]>([])

// 四档等级配色与「管网风险评估」列表、2D 地图、3D 场景共用一份定义
// （utils/riskLevel.ts，阈值 ≥75/≥60/≥45 与后端 LevelRules 一致）
function levelColor(level: string): string {
  return isRiskLevel(level) ? RISK_LEVEL_COLORS[level] : '#8c8c8c'
}

async function loadRiskStats() {
  try {
    const s = await fetchRiskSummary()
    riskSummary.value = {
      total: s.total ?? 0,
      high: s.by_level?.['高风险'] ?? 0,
      mid: s.by_level?.['较高风险'] ?? 0,
    }
  } catch {
    /* 风险服务离线时保持上次值/0，不阻塞大屏 */
  }
  try {
    const p = await fetchRiskPriority({ year: new Date().getFullYear(), page: 1, size: 5 })
    topRisk.value = (p.items ?? []).map((it) => ({
      bh: it.BH ?? '—',
      road: it.road ?? '',
      total: it.total ?? 0,
      level: it.level ?? '中风险',
    }))
  } catch {
    /* 同上 */
  }
}

function fmtTime(d = new Date()) {
  const p = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`
}

function renderChart() {
  if (!chartRef.value) return
  if (!monitorPipes.value.length) {
    chart?.clear()
    return
  }
  if (!chart) chart = echarts.init(chartRef.value, undefined, { renderer: 'canvas' })

  // 56 个采样管段在小图里放不下，等距抽 12 段，保证空间上铺满整个管网
  const pipes = monitorPipes.value
  const step = Math.max(1, Math.ceil(pipes.length / 12))
  const rows = pipes.filter((_, i) => i % step === 0).slice(0, 12)
  const names = rows.map((r) => r.bh)

  chart.setOption(
    {
      backgroundColor: 'transparent',
      grid: { left: 8, right: 8, top: 26, bottom: 4, containLabel: true },
      tooltip: {
        trigger: 'axis',
        backgroundColor: 'rgba(8,24,42,0.94)',
        borderColor: '#1B3554',
        textStyle: { color: '#CFE6FF', fontSize: 11 },
        formatter: (params: unknown) => {
          const list = params as { name: string; seriesName: string; value: number }[]
          const first = list[0]
          const pipe = rows.find((r) => r.bh === first?.name)
          const road = pipe?.road ? `（${pipe.road}）` : ''
          const lines = list.map(
            (p) => `${p.seriesName}：<b>${p.value ?? '-'}</b>`,
          )
          return `${first?.name ?? ''}${road}<br/>${lines.join('<br/>')}`
        },
      },
      legend: {
        data: ['流量 m³/h', '压力 MPa'],
        textStyle: { color: '#7FA6CC', fontSize: 11 },
        itemWidth: 10,
        itemHeight: 8,
        top: 0,
      },
      xAxis: {
        type: 'category',
        data: names,
        axisLabel: { color: '#5F7A99', fontSize: 10, rotate: 30, interval: 0 },
        axisLine: { lineStyle: { color: '#1B3554' } },
        axisTick: { show: false },
      },
      yAxis: [
        {
          type: 'value',
          axisLabel: { color: '#5F7A99', fontSize: 10 },
          splitLine: { lineStyle: { color: 'rgba(27,53,84,0.6)' } },
        },
        {
          type: 'value',
          axisLabel: { color: '#5F7A99', fontSize: 10 },
          splitLine: { show: false },
        },
      ],
      series: [
        {
          name: '流量 m³/h',
          type: 'bar',
          barWidth: 10,
          itemStyle: { color: '#2E9EFF', borderRadius: [2, 2, 0, 0] },
          data: rows.map((r) => (r.flow == null ? null : Math.round(r.flow * 10) / 10)),
        },
        {
          name: '压力 MPa',
          type: 'line',
          yAxisIndex: 1,
          smooth: true,
          symbol: 'circle',
          symbolSize: 5,
          lineStyle: { color: '#FFC700', width: 2 },
          itemStyle: { color: '#FFC700' },
          data: rows.map((r) => (r.pressure == null ? null : Math.round(r.pressure * 1000) / 1000)),
        },
      ],
    },
    true,
  )
}

async function loadAll() {
  const [order, gis, emg] = await Promise.allSettled([
    fetchOrderStatistics(),
    fetchGisOverview(),
    fetchEmergencyActive(),
  ])
  if (order.status === 'fulfilled') orderStats.value = order.value
  if (gis.status === 'fulfilled') {
    overview.value = gis.value
    gisLoadFailed.value = false
  } else {
    gisLoadFailed.value = true
  }
  if (emg.status === 'fulfilled') emergency.value = emg.value
  loadRiskStats()

  if (!devices.value.length) {
    try {
      devices.value = await fetchDeviceList()
    } catch {
      // 权限不足时忽略，三维场景仅展示管网
    }
  }
  await nextTick()
  renderChart()
}

function onResize() {
  chart?.resize()
}

onMounted(async () => {
  clock.value = fmtTime()
  clockTimer = setInterval(() => {
    clock.value = fmtTime()
  }, 1000)

  await loadAll()
  refreshTimer = setInterval(loadAll, 15_000)
  window.addEventListener('resize', onResize)
})

onUnmounted(() => {
  if (clockTimer) clearInterval(clockTimer)
  if (refreshTimer) clearInterval(refreshTimer)
  window.removeEventListener('resize', onResize)
  chart?.dispose()
  chart = null
})

// 监测点是管段静态属性，管网加载完成上报时画一次即可
watch(monitorPipes, () => renderChart())
</script>

<template>
  <div class="screen-root">
    <!-- 三维场景铺满整个大屏，其余面板浮在上面 -->
    <div class="scene-layer">
      <PipeScene
        ref="sceneRef"
        :ground-alpha="groundOpacity"
        :devices="devices"
        :telemetry="telemetry"
        :leak-points="leakPoints"
        :pipe-segments="pipeSegments"
        :emergency="emergencyResult"
        :pipe-load-failed="gisLoadFailed"
        :base-map="baseMap"
        :show-pipes="showPipes"
        :show-devices="showDevices"
        :show-leaks="showLeaks"
        :acoustic-demo="acousticDemo"
        :auto-rotate="autoRotate"
        :pipe-3d="pipe3d"
        @status="(p) => { sceneStatus = p.text; sceneLevel = p.level }"
        @network="(p) => (netStats = p)"
        @monitors="(p) => {
          monitorStats = { total: p.total, ledgerTotal: p.ledgerTotal }
          monitorPipes = p.pipes
          pipeAlerts = p.alerts
        }"
      />
    </div>

    <header class="topbar">
      <div class="topbar__left">
        <span class="clock">{{ clock }}</span>
      </div>

      <h1 class="topbar__title">智慧水务数字孪生大屏</h1>

      <div class="topbar__right">
        <button class="ghost-btn" @click="sceneRef?.resetView()">复位视角</button>
        <button class="ghost-btn" @click="router.push('/dashboard')">返回系统</button>
      </div>
    </header>

    <main class="body">
      <!-- 左列 -->
      <aside class="col">
        <section class="panel">
          <h2 class="panel__title">关键指标</h2>
          <div class="kpi-grid">
            <div class="kpi">
              <span class="kpi__label">管段总数（台账）</span>
              <span class="kpi__value">{{ riskSummary.total || netStats.segments }}</span>
            </div>
            <div class="kpi">
              <span class="kpi__label">高风险管段</span>
              <span class="kpi__value" :style="{ color: levelColor('高风险') }">
                {{ riskSummary.high }}
              </span>
            </div>
            <div class="kpi">
              <span class="kpi__label">较高风险管段</span>
              <span class="kpi__value" :style="{ color: levelColor('较高风险') }">
                {{ riskSummary.mid }}
              </span>
            </div>
            <div class="kpi">
              <span class="kpi__label">待处理工单</span>
              <span class="kpi__value kpi__value--warn">{{ orderStats.pending }}</span>
            </div>
          </div>
        </section>

        <section class="panel panel--grow panel--rel">
          <h2 class="panel__title">管段流量 / 压力（台账）</h2>
          <div ref="chartRef" class="chart" />
          <p v-if="!monitorPipes.length" class="panel__empty">
            暂无管段数据
            <span>管段来自真实管网采样，管网加载完成后显示各管段的属性压力与流量</span>
          </p>
        </section>

        <section class="panel">
          <h2 class="panel__title">管段风险 Top5</h2>
          <ul class="rank">
            <li v-for="p in topRisk" :key="p.bh">
              <span class="rank__name">{{ p.bh }} · {{ p.road }}</span>
              <span class="rank__bar">
                <i :style="{ width: `${p.total}%`, background: levelColor(p.level) }" />
              </span>
              <span class="rank__val" :style="{ color: levelColor(p.level) }">
                {{ p.total.toFixed(1) }}
              </span>
            </li>
            <li v-if="!topRisk.length" class="empty">暂无排查优先级数据</li>
          </ul>
        </section>
      </aside>

      <!-- 中间场景的状态浮层 -->
      <div class="scene-overlay">
        <div class="scene-chip" :class="`scene-chip--${sceneLevel}`">{{ sceneStatus }}</div>
        <div v-if="netStats.segments" class="scene-chip scene-chip--dim">
          真实管网 · {{ netStats.segments }} 段 / {{ netStats.nodes }} 个管点 ·
          真实坐标渲染 · 埋深取台账 BURDEP
        </div>
        <div v-if="monitorStats.total" class="scene-chip scene-chip--dim">
          管段监测点 {{ monitorStats.total }} · 台账共 {{ monitorStats.ledgerTotal }} 段 ·
          标签为各管段运行压力
        </div>
      </div>

      <!-- 右列 -->
      <aside class="col">
        <section class="panel panel--grow">
          <h2 class="panel__title">
            管段风险预警
            <span class="panel__badge">{{ pipeAlerts.length }}</span>
          </h2>
          <ul class="alarms">
            <li
              v-for="a in pipeAlerts.slice(0, REAL_ALERT_TOP_N)"
              :key="a.bh"
              class="alert-row"
              :style="{ borderLeftColor: levelColor(a.level) }"
              title="点击在 3D 场景中定位该管段"
              @click="sceneRef?.focusPipe(a.bh)"
            >
              <div class="alert-row__head">
                <span class="alert-row__name">{{ a.bh }}</span>
                <span class="alert-row__level" :style="{ color: levelColor(a.level) }">{{ a.level }}</span>
                <span class="alert-row__risk">风险 {{ a.risk }}</span>
              </div>
              <div class="alert-row__meta">
                {{ a.road || '未知道路' }} · {{ a.reasons.join(' · ') }}
              </div>
            </li>
            <li v-if="!pipeAlerts.length" class="empty">真实管网加载中…</li>
          </ul>
          <p v-if="pipeAlerts.length" class="alert-row__hint">
            共 {{ pipeAlerts.length }} 段命中预警，按风险倒序取前 {{ REAL_ALERT_TOP_N }} 条 ·
            点击条目在 3D 场景中定位该管段（黄色高亮）
          </p>
        </section>
      </aside>
    </main>

    <footer class="bottombar">
      <div class="ctrl">
        <span class="ctrl__label">地面透明度</span>
        <input
          v-model.number="groundTransparency"
          type="range"
          min="0"
          max="1"
          step="0.01"
          class="slider"
          title="0% = 地面实体（看不到管道）；100% = 地面消失，露出地下管网"
        />
        <span class="ctrl__val">{{ Math.round(groundTransparency * 100) }}%</span>
        <span class="ctrl__hint">{{ groundTransparency >= 0.98 ? '地面已隐藏' : '100% 可露出地下管网' }}</span>
      </div>

      <span class="divider" />

      <div class="ctrl">
        <span class="ctrl__label">底图</span>
        <button class="toggle" :class="{ 'toggle--on': baseMap === 'img' }" @click="baseMap = 'img'">影像</button>
        <button class="toggle" :class="{ 'toggle--on': baseMap === 'vec' }" @click="baseMap = 'vec'">矢量建筑</button>
        <button class="toggle" :class="{ 'toggle--on': baseMap === 'grid' }" @click="baseMap = 'grid'">网格</button>
        <span v-if="!hasTdKey" class="ctrl__warn">
          未配置 VITE_TIANDITU_KEY，暂时只能显示网格 · 申请地址 cloudcenter.tianditu.gov.cn
        </span>
      </div>

      <span class="divider" />

      <div class="ctrl">
        <span class="ctrl__label">图层</span>
        <button class="toggle" :class="{ 'toggle--on': showPipes }" @click="showPipes = !showPipes">地下管网</button>
        <button
          class="toggle"
          :class="{ 'toggle--on': pipe3d }"
          title="立体管=有体积的圆柱（放大能看出圆管）；线条=像素宽扁线（远景更轻、低配机更稳）"
          @click="pipe3d = !pipe3d"
        >
          {{ pipe3d ? '管道立体' : '管道线条' }}
        </button>
        <button class="toggle" :class="{ 'toggle--on': showDevices }" @click="showDevices = !showDevices">设备点位</button>
        <button class="toggle" :class="{ 'toggle--on': showLeaks }" @click="showLeaks = !showLeaks">噪声异常标注</button>
        <button
          class="toggle"
          :class="{ 'toggle--on': acousticDemoEnabled }"
          title="仅演示：两台噪声仪连线上按固定比例插值，非实测定位"
          @click="acousticDemoEnabled = !acousticDemoEnabled"
        >
          声学落点演示
        </button>
        <button class="toggle" :class="{ 'toggle--on': autoRotate }" @click="autoRotate = !autoRotate">自动巡航</button>
      </div>

      <span class="divider" />

      <div v-if="netStats.segments" class="legend">
        <span class="ctrl__label">管网</span>
        <span
          class="legend__sw"
          :style="{ background: '#13c2c2' }"
          title="真实管道数据（DemoPipes.geojson，与管网风险评估页同源）"
        />
        <span class="legend__joint" />
        <span class="ctrl__label">
          真实管网 {{ netStats.segments }} 段 / {{ netStats.nodes }} 管点 ·
          真实坐标渲染 · 监测点长在真实管道上 · 管段沿管网走线
        </span>
      </div>

      <!-- 推演进行中才出现：与 2D 一张图的「爆管推演」图例同一套配色 -->
      <div v-if="emergencyResult" class="legend">
        <span class="ctrl__label">爆管推演</span>
        <span class="legend__sw" :style="{ background: '#dc2626' }" title="爆管损坏管段" />
        <span class="ctrl__label">爆管</span>
        <span class="legend__sw" :style="{ background: '#d97706' }" title="停水管段（两端断水）" />
        <span class="ctrl__label">停水</span>
        <span class="legend__sw" :style="{ background: '#64748b' }" title="关阀隔离管段" />
        <span class="ctrl__label">关阀隔离</span>
      </div>

      <span class="spacer" />
      <span class="ctrl__label">底图 © 天地图</span>
    </footer>
  </div>
</template>

<style scoped lang="scss">
// 0.82 在亮卫星底图上会透出底图纹理、文字发灰；0.92 能保住对比度又不失"浮在场景上"的观感
$panel-bg: rgba(8, 20, 36, 0.92);
$line: rgba(120, 190, 255, 0.22);
$txt: #b9cfe6;
$dim: #5f7a99;

.screen-root {
  position: relative;
  width: 100vw;
  height: 100vh;
  display: grid;
  grid-template-rows: 56px 1fr 52px;
  overflow: hidden;
  background: #04101e;
  color: $txt;
  font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', 'Microsoft YaHei', sans-serif;
}

.scene-layer {
  position: absolute;
  inset: 0;
  z-index: 0;
}

.topbar {
  position: relative;
  z-index: 2;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 0 18px;
  background: linear-gradient(180deg, rgba(10, 30, 54, 0.96), rgba(6, 18, 34, 0.72));
  border-bottom: 1px solid $line;

  &__title {
    margin: 0;
    font-size: 19px;
    font-weight: 500;
    letter-spacing: 4px;
    color: #dcecff;
    text-shadow: 0 0 14px rgba(80, 160, 255, 0.55);
  }

  &__left,
  &__right {
    display: flex;
    align-items: center;
    gap: 10px;
    flex: 0 0 auto;
  }
}

.clock {
  font-size: 13px;
  color: #9fc2e0;
  font-variant-numeric: tabular-nums;
}

.chip {
  padding: 3px 9px;
  border-radius: 3px;
  font-size: 11px;
  border: 1px solid $line;
  color: $txt;
  white-space: nowrap;

  &--ok {
    color: #5dcaa5;
    border-color: rgba(93, 202, 165, 0.5);
    background: rgba(15, 110, 86, 0.24);
  }

  &--warn {
    color: #ef9f27;
    border-color: rgba(239, 159, 39, 0.5);
  }

  &--off {
    color: #e24b4a;
    border-color: rgba(226, 75, 74, 0.5);
  }

  &--dim {
    color: $dim;
  }
}

.ghost-btn {
  padding: 4px 10px;
  border-radius: 3px;
  border: 1px solid $line;
  background: rgba(20, 48, 82, 0.6);
  color: #9fc2e0;
  font-size: 12px;
  cursor: pointer;
  transition: 0.15s;

  &:hover {
    color: #fff;
    border-color: rgba(120, 190, 255, 0.6);
  }
}

.body {
  position: relative;
  z-index: 1;
  display: grid;
  grid-template-columns: 330px minmax(0, 1fr) 330px;
  gap: 12px;
  padding: 12px;
  min-height: 0;
  pointer-events: none;
}

.col {
  display: flex;
  flex-direction: column;
  gap: 12px;
  min-height: 0;
  pointer-events: auto;
}

.panel {
  display: flex;
  flex-direction: column;
  min-height: 0;
  padding: 10px 12px 12px;
  background: $panel-bg;
  border: 1px solid $line;
  border-radius: 4px;
  backdrop-filter: blur(3px);

  &--grow {
    flex: 1 1 auto;
  }

  &__title {
    display: flex;
    align-items: center;
    gap: 6px;
    margin: 0 0 8px;
    padding-left: 8px;
    font-size: 13px;
    font-weight: 500;
    color: #cfe6ff;
    border-left: 2px solid #2e9eff;
  }

  &__badge {
    padding: 0 6px;
    border-radius: 8px;
    font-size: 11px;
    color: #9fc2e0;
    background: rgba(46, 158, 255, 0.2);
  }
}

.kpi-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 8px;

  &--2 {
    margin-bottom: 8px;
  }
}

.kpi {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 8px 10px;
  background: rgba(18, 38, 63, 0.9);
  border-radius: 3px;

  &__label {
    font-size: 11px;
    color: $dim;
  }

  &__value {
    font-size: 22px;
    font-weight: 500;
    color: #e6f1fb;
    font-variant-numeric: tabular-nums;
    line-height: 1.15;

    &--ok { color: #5dcaa5; }
    &--warn { color: #ef9f27; }
    &--danger { color: #e24b4a; }
    &--dim { color: #888780; }
  }

  &__sub {
    font-size: 11px;
    color: $dim;
  }
}

.chart {
  flex: 1 1 auto;
  min-height: 130px;
}

.panel--rel {
  position: relative;
}

.panel__empty {
  position: absolute;
  inset: 40px 12px 12px;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 6px;
  margin: 0;
  font-size: 12px;
  color: $dim;
  text-align: center;

  span {
    font-size: 11px;
    color: #43596f;
    line-height: 1.6;
    max-width: 240px;
  }
}

.rank {
  margin: 0;
  padding: 0;
  list-style: none;

  li {
    display: flex;
    align-items: center;
    gap: 8px;
    padding: 4px 0;
    font-size: 12px;
  }

  &__name {
    flex: 0 0 92px;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  &__bar {
    flex: 1 1 auto;
    height: 6px;
    border-radius: 3px;
    background: rgba(27, 53, 84, 0.8);
    overflow: hidden;

    i {
      display: block;
      height: 100%;
      border-radius: 3px;
    }
  }

  &__val {
    flex: 0 0 46px;
    text-align: right;
    font-variant-numeric: tabular-nums;
  }
}

.scene-overlay {
  position: relative;
  pointer-events: none;
  display: flex;
  flex-direction: column;
  gap: 6px;
  align-items: flex-start;
  padding: 4px 0;
}

.scene-chip {
  padding: 4px 9px;
  border-radius: 3px;
  font-size: 11px;
  border: 1px solid $line;
  background: rgba(6, 18, 34, 0.78);
  color: $txt;

  &--ok { color: #5dcaa5; border-color: rgba(93, 202, 165, 0.45); }
  &--error { color: #f09595; border-color: rgba(226, 75, 74, 0.5); }
  &--dim { color: #9fc2e0; }
}

.alarms,
.leaks {
  margin: 0;
  padding: 0;
  list-style: none;
  overflow-y: auto;
  min-height: 0;
}

.alarms {
  &__item--danger { border-left-color: #e24b4a !important; }
  &__item--warn { border-left-color: #ef9f27 !important; }

  li {
    margin-bottom: 8px;
    padding: 6px 8px;
    border-left: 2px solid #2e9eff;
    background: rgba(18, 38, 63, 0.72);
    border-radius: 0 3px 3px 0;
  }

  &__head {
    display: flex;
    justify-content: space-between;
    gap: 8px;
    font-size: 12px;
    color: #e6f1fb;
  }

  &__time {
    color: $dim;
    font-variant-numeric: tabular-nums;
  }

  &__desc {
    margin: 3px 0;
    font-size: 11px;
    color: $txt;
    line-height: 1.5;
  }

  &__algo {
    display: flex;
    flex-wrap: wrap;
    gap: 4px;
    margin: 4px 0;
  }

  &__candidate {
    margin: 4px 0;
    font-size: 11px;
    color: #b9d6eb;
    line-height: 1.5;
    overflow-wrap: anywhere;
  }

  &__foot {
    display: flex;
    flex-wrap: wrap;
    gap: 6px;
    font-size: 11px;
    color: $dim;
  }
}

/**
 * 管段风险预警行 —— 编号 · 道路 · 预警原因 · 风险值。
 * 左侧竖条颜色 = 等级色（由模板 inline style 注入），与 3D 场景里该管段的
 * 风险着色同口径；整行可点，点了就飞到那条管段。
 */
.alert-row {
  cursor: pointer;
  transition: background 0.15s;

  &:hover {
    background: rgba(30, 62, 100, 0.92);
  }

  &__head {
    display: flex;
    align-items: center;
    gap: 8px;
    font-size: 12px;
    color: #e6f1fb;
  }

  &__name {
    flex: 1 1 auto;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
    font-variant-numeric: tabular-nums;
    letter-spacing: 0.3px;
  }

  &__level {
    flex: 0 0 auto;
    font-size: 11px;
    white-space: nowrap;
  }

  &__risk {
    flex: 0 0 auto;
    font-size: 11px;
    color: #9fc2e0;
    font-variant-numeric: tabular-nums;
    white-space: nowrap;
  }

  &__meta {
    margin-top: 3px;
    font-size: 11px;
    color: $txt;
    line-height: 1.5;
    overflow-wrap: anywhere;
  }

  &__hint {
    margin: 8px 0 0;
    font-size: 11px;
    color: #43596f;
    line-height: 1.5;
  }
}

.leaks {
  li {
    margin-bottom: 8px;
    padding: 6px 8px;
    background: rgba(18, 38, 63, 0.72);
    border-radius: 3px;
  }

  &__head {
    display: flex;
    justify-content: space-between;
    font-size: 12px;
    color: #e6f1fb;
  }

  &__r {
    color: #9fe1cb;
  }

  &__meta {
    margin-top: 3px;
    font-size: 11px;
    color: $dim;
    line-height: 1.5;
  }
}

.tag {
  padding: 1px 6px;
  border-radius: 3px;
  font-size: 10px;
  border: 1px solid $line;
  color: $dim;

  &--ok {
    color: #5dcaa5;
    border-color: rgba(93, 202, 165, 0.45);
  }

  &--warn {
    color: #ef9f27;
    border-color: rgba(239, 159, 39, 0.45);
    margin: 0 4px 4px 0;
    display: inline-block;
  }
}

.valves {
  margin-top: 6px;
}

.note {
  margin: 0;
  font-size: 11px;
  color: $dim;
  line-height: 1.6;

  &--ok {
    color: #5dcaa5;
  }
}

.empty {
  padding: 12px 0;
  font-size: 12px;
  color: $dim;
  text-align: center;
}

.bottombar {
  position: relative;
  z-index: 2;
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 0 18px;
  background: linear-gradient(0deg, rgba(10, 30, 54, 0.96), rgba(6, 18, 34, 0.72));
  border-top: 1px solid $line;
  overflow: hidden;
}

.ctrl {
  display: flex;
  align-items: center;
  gap: 8px;
  flex: 0 0 auto;

  &__label {
    font-size: 11px;
    color: $dim;
    white-space: nowrap;
  }

  &__val {
    font-size: 12px;
    color: #cfe6ff;
    font-variant-numeric: tabular-nums;
    width: 38px;
  }

  &__hint {
    font-size: 11px;
    color: #43596f;
    white-space: nowrap;
  }

  &__warn {
    font-size: 11px;
    color: #ef9f27;
    white-space: nowrap;
  }
}

.slider {
  width: 150px;
  accent-color: #2e9eff;
}

.divider {
  width: 1px;
  height: 18px;
  background: $line;
  flex: 0 0 auto;
}

.toggle {
  padding: 3px 9px;
  border-radius: 3px;
  border: 1px solid rgba(120, 190, 255, 0.28);
  background: transparent;
  color: $dim;
  font-size: 11px;
  cursor: pointer;
  transition: 0.15s;

  &--on {
    color: #85b7eb;
    border-color: rgba(55, 138, 221, 0.85);
    background: rgba(46, 158, 255, 0.16);
  }
}

.legend {
  display: flex;
  align-items: center;
  gap: 4px;
  flex: 0 0 auto;

  &__sw {
    width: 11px;
    height: 11px;
    border-radius: 2px;
    box-shadow: 0 0 0 1px rgba(255, 255, 255, 0.28);
  }

  &__joint {
    width: 10px;
    height: 10px;
    border-radius: 50%;
    background: #fff;
    margin-right: 4px;
  }
}

.spacer {
  flex: 1 1 auto;
}
</style>
