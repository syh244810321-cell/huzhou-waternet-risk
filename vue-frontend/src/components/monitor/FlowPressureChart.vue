<script setup lang="ts">
import { ref, computed, watch, onMounted, onUnmounted } from 'vue'
import * as echarts from 'echarts'
import { getPage, type PipePropertyRow } from '@/api/pipes'
import { fetchGlobalPressure, fetchDevicePressureList } from '@/api/pressure'

/**
 * 管段台账流量压力看板。
 *
 * 按「管段编号 · 所在道路」查看台账快照：下拉选定一条管段，用左右两只仪表盘展示该管段当前的
 * 流量与压力，仪表盘下方文字给出该管段生效的预警区间（管段单独调控过就用管段自己的阈值，否则用全网统一阈值）。
 *
 * 数据来源：管段属性表（/api/pipes/properties）+ 预警系统阈值（/api/pressure/*）。
 */
const FLOW_MAX = 1000
const PRESSURE_MAX = 1.6

/** 轴带渐变的两端色：低值在左、高值在右 */
const FLOW_BAR_COLORS: [string, string] = ['#e0f2fe', '#1e3a8a']
const PRESS_BAR_COLORS: [string, string] = ['#22c55e', '#facc15']

/** 下拉候选管段（remote 搜索，默认给出前一批） */
const pipeOptions = ref<PipePropertyRow[]>([])
const selectedBh = ref('')
const selectedPipe = ref<PipePropertyRow | null>(null)
const searching = ref(false)
const loading = ref(false)

/**
 * 后端未返回阈值字段时的兜底区间（与 default-config.yml 同值）。
 * 老版本后端不带 globalFlowUpper/globalFlowLower，取到 undefined 会让色段比例算成 NaN，
 * 仪表盘外圈会整圈不渲染 —— 所以每个阈值都要落地成有限数。
 */
const FALLBACK_THRESHOLD = {
  pressLower: 0.2,
  pressUpper: 1.6,
  flowLower: 30,
  flowUpper: 500,
}

/** 全网统一阈值，接口失败或缺字段时用兜底值 */
const globalThreshold = ref({ ...FALLBACK_THRESHOLD })

/** 管段单独调控的阈值，key = 管段编号 */
const overrideMap = ref(new Map<string, { pressLower: number; pressUpper: number; flowLower: number; flowUpper: number }>())

const chartRef = ref<HTMLDivElement | null>(null)
let chart: echarts.ECharts | null = null
let refreshTimer: ReturnType<typeof setInterval> | null = null

/** 当前管段生效的预警区间：单独调控优先，否则沿用统一阈值 */
const thresholds = computed(() => {
  const override = overrideMap.value.get(selectedBh.value)
  return override ?? globalThreshold.value
})

const thresholdSource = computed(() =>
  overrideMap.value.has(selectedBh.value) ? '管段单独调控' : '全网统一',
)

const flowValue = computed(() => toNumber(selectedPipe.value?.fields?.FLOW))
const pressValue = computed(() => toNumber(selectedPipe.value?.fields?.PRESS))

const flowState = computed(() => stateOf(flowValue.value, thresholds.value.flowLower, thresholds.value.flowUpper))
const pressState = computed(() => stateOf(pressValue.value, thresholds.value.pressLower, thresholds.value.pressUpper))

function toNumber(v: unknown): number | null {
  if (v == null || v === '') return null
  const n = Number(v)
  return Number.isFinite(n) ? n : null
}

/** 阈值兜底：缺字段或非数字时退回 fallback，保证后续算术不出 NaN */
function safeNumber(v: unknown, fallback: number): number {
  return toNumber(v) ?? fallback
}

/** 读数相对预警区间的状态 */
function stateOf(value: number | null, lower: number, upper: number) {
  if (value == null) return { text: '暂无读数', type: 'info' as const }
  if (value > upper) return { text: '超出上限', type: 'danger' as const }
  if (value < lower) return { text: '低于下限', type: 'warning' as const }
  return { text: '正常', type: 'success' as const }
}

function labelOf(pipe: PipePropertyRow) {
  return pipe.szdls ? `${pipe.bh} · ${pipe.szdls}` : pipe.bh
}

/* ---------- 数据加载 ---------- */

async function loadThresholds() {
  try {
    const [global, overrides] = await Promise.all([fetchGlobalPressure(), fetchDevicePressureList()])
    const fallback = FALLBACK_THRESHOLD
    globalThreshold.value = {
      pressLower: safeNumber(global.globalLower, fallback.pressLower),
      pressUpper: safeNumber(global.globalUpper, fallback.pressUpper),
      flowLower: safeNumber(global.globalFlowLower, fallback.flowLower),
      flowUpper: safeNumber(global.globalFlowUpper, fallback.flowUpper),
    }
    overrideMap.value = new Map(
      overrides
        .filter((item) => item.deviceStatus)
        .map((item) => [
          item.bh,
          {
            pressLower: safeNumber(item.deviceLower, globalThreshold.value.pressLower),
            pressUpper: safeNumber(item.deviceUpper, globalThreshold.value.pressUpper),
            flowLower: safeNumber(item.deviceFlowLower, globalThreshold.value.flowLower),
            flowUpper: safeNumber(item.deviceFlowUpper, globalThreshold.value.flowUpper),
          },
        ]),
    )
  } catch {
    // 阈值接口不可用时按默认区间展示，不阻塞读数
  }
}

async function searchPipes(keyword: string) {
  searching.value = true
  try {
    const res = await getPage({ keyword: keyword?.trim() || undefined, size: 50 })
    pipeOptions.value = res.records
  } catch {
    pipeOptions.value = []
  } finally {
    searching.value = false
  }
}

function applySelection(bh: string) {
  const found = pipeOptions.value.find((pipe) => pipe.bh === bh)
  if (found) selectedPipe.value = found
}

/** 重新拉取当前管段的读数（管段属性值），仅刷新台账属性；不表示新增采样 */
async function refreshSelected() {
  if (!selectedBh.value) return
  loading.value = true
  try {
    const res = await getPage({ keyword: selectedBh.value, size: 20 })
    const exact = res.records.find((pipe) => pipe.bh === selectedBh.value)
    if (exact) selectedPipe.value = exact
  } finally {
    loading.value = false
    renderChart()
  }
}

/* ---------- 仪表盘绘制 ---------- */

/**
 * 生成一只仪表盘 series。
 * 轴带是单一色系的两端渐变条（流量白→深蓝、压力绿→黄），阈值区间见下方文字。
 */
function gaugeSeries(
  center: [string, string],
  value: number | null,
  max: number,
  name: string,
  digits: number,
  barColors: [string, string],
) {
  return {
    type: 'gauge',
    center,
    radius: '88%',
    startAngle: 205,
    endAngle: -25,
    min: 0,
    max,
    splitNumber: 4,
    axisLine: {
      lineStyle: {
        width: 16,
        // [1, 渐变] = 整条轴带只用一个渐变色
        color: [
          [
            1,
            new echarts.graphic.LinearGradient(0, 0, 1, 0, [
              { offset: 0, color: barColors[0] },
              { offset: 1, color: barColors[1] },
            ]),
          ],
        ],
      },
    },
    // 指针：根部粗、针尖细的锥形蓝色指针
    pointer: { width: 9, length: '60%', itemStyle: { color: '#2563eb' } },
    anchor: { show: false },
    axisTick: { distance: -16, length: 4, lineStyle: { color: '#ffffff' } },
    splitLine: { distance: -16, length: 16, lineStyle: { color: '#ffffff', width: 1 } },
    axisLabel: { distance: -4, fontSize: 10, color: '#94a3b8' },
    title: { offsetCenter: [0, '76%'], fontSize: 12, color: '#64748b' },
    detail: {
      offsetCenter: [0, '44%'],
      fontSize: 20,
      fontWeight: 600,
      color: '#0f172a',
      formatter: (v: number) => (value == null ? '—' : v.toFixed(digits)),
    },
    data: [{ value: value ?? 0, name }],
  }
}

function renderChart() {
  if (!chartRef.value) return
  if (!chart) chart = echarts.init(chartRef.value)

  chart.setOption(
    {
      series: [
        gaugeSeries(['27%', '56%'], flowValue.value, FLOW_MAX, '流量 (m³/h)', 1, FLOW_BAR_COLORS),
        gaugeSeries(['73%', '56%'], pressValue.value, PRESSURE_MAX, '压力 (MPa)', 2, PRESS_BAR_COLORS),
      ],
    },
    true,
  )
}

function handleResize() {
  chart?.resize()
}

watch(selectedBh, () => {
  applySelection(selectedBh.value)
  refreshSelected()
})

watch([thresholds, selectedPipe], () => renderChart(), { deep: true })

onMounted(async () => {
  await Promise.allSettled([loadThresholds(), searchPipes('')])
  if (!selectedBh.value && pipeOptions.value.length > 0) {
    selectedBh.value = pipeOptions.value[0].bh
  }
  applySelection(selectedBh.value)
  await refreshSelected()
  refreshTimer = setInterval(refreshSelected, 10_000)
  window.addEventListener('resize', handleResize)
})

onUnmounted(() => {
  if (refreshTimer) clearInterval(refreshTimer)
  window.removeEventListener('resize', handleResize)
  chart?.dispose()
  chart = null
})
</script>

<template>
  <div class="pipe-panel">
    <div class="pipe-toolbar">
      <el-select
        v-model="selectedBh"
        placeholder="搜索管段编号 / 所在道路"
        filterable
        remote
        reserve-keyword
        :remote-method="searchPipes"
        :loading="searching"
        style="width: 280px"
      >
        <el-option v-for="pipe in pipeOptions" :key="pipe.bh" :label="labelOf(pipe)" :value="pipe.bh" />
      </el-select>
      <span class="hint">按「管段编号 · 所在道路」查看台账快照 · 非实时遥测</span>
    </div>

    <template v-if="selectedPipe">
      <div v-loading="loading" ref="chartRef" class="pipe-gauge" />

      <div class="pipe-params">
        <span class="param">
          流量预警区间
          <b>{{ thresholds.flowLower }} ~ {{ thresholds.flowUpper }}</b> m³/h
        </span>
        <span class="param">
          压力预警区间
          <b>{{ thresholds.pressLower.toFixed(2) }} ~ {{ thresholds.pressUpper.toFixed(2) }}</b> MPa
        </span>
        <span class="param">
          阈值来源
          <b>{{ thresholdSource }}</b>
        </span>
      </div>

      <div class="pipe-states">
        <el-tag :type="flowState.type" size="small" effect="light">流量 {{ flowState.text }}</el-tag>
        <el-tag :type="pressState.type" size="small" effect="light">压力 {{ pressState.text }}</el-tag>
        <el-tag v-if="selectedPipe.fields?.OPSST" size="small" effect="plain">
          运行状态 {{ selectedPipe.fields.OPSST }}
        </el-tag>
      </div>
    </template>

    <el-empty v-else description="暂无可选管段" />
  </div>
</template>

<style scoped>
.pipe-panel {
  position: relative;
}

.pipe-toolbar {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 8px;
  flex-wrap: wrap;
}

.hint {
  font-size: 12px;
  color: var(--wn-text-2);
}

.pipe-gauge {
  width: 100%;
  height: 260px;
}

.pipe-params {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 24px;
  padding-top: 10px;
  border-top: 1px dashed var(--wn-border);
  font-size: 12px;
  color: var(--wn-text-2);
}

.pipe-params b {
  color: var(--wn-text-1);
  font-variant-numeric: tabular-nums;
}

.pipe-states {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 10px;
}
</style>
