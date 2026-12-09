<script setup lang="ts">
import { computed, ref, onMounted, onUnmounted, nextTick } from 'vue'
import { useRouter } from 'vue-router'
import * as echarts from 'echarts'
import StatPills from '@/components/common/StatPills.vue'
import FlowPressureChart from '@/components/monitor/FlowPressureChart.vue'
import { useDashboardWs } from '@/composables/useDashboardWs'
import { fetchOrderStatistics } from '@/api/order'
import { fetchZmqStatus } from '@/api/zmq'
import { getFilters, getPage } from '@/api/pipes'
import { http, request } from '@/utils/request'
import type { AlarmEvent, ZeroMqStatusResponse } from '@/types/zmq'

/**
 * 系统首页 —— 指挥舱布局。
 *
 * 与传统 admin 模板的差异：
 *   1. KPI 压成一条可点击的指标胶囊带（而不是五张孤岛卡）
 *   2. bento 网格：逐管段流量压力看板 + 管段运行状态环 + 工单漏斗 + 管段风险概况
 *   3. 预警改为卡片流（等级色条 + 一键定位），不再是普通时间线
 */
const router = useRouter()

const orderStats = ref({ total: 0, pending: 0, inProgress: 0, completed: 0 })
const zmqConnected = ref(false)
const riskStats = ref<{ pipes: number; levels: { level: string; count: number }[] } | null>(null)

const highRiskCount = computed(() => riskStats.value?.levels.find((item) => item.level === '高风险')?.count ?? 0)
const elevatedRiskCount = computed(() => riskStats.value?.levels.find((item) => item.level === '较高风险')?.count ?? 0)

const { snapshot, connected, usePolling } = useDashboardWs()

let zmqPollTimer: ReturnType<typeof setInterval> | null = null
let chartResizeObserver: ResizeObserver | null = null

/** 顶栏连接状态文案 */
const linkText = computed(() =>
  connected.value ? '消息通道已连接' : usePolling.value ? '轮询模式' : '连接中…',
)

function algorithmEventLabel(eventType?: string | null): string {
  if (eventType === 'GRADUAL') return '渐进式漏损'
  if (eventType === 'BURST') return '突发式漏损'
  if (eventType === 'UNKNOWN') return '待确认异常'
  return eventType || '规则告警'
}

function evidenceLabel(evidenceType?: string | null): string {
  if (evidenceType === 'FLOW_BALANCE') return '流量平衡'
  if (evidenceType === 'PRESSURE_RESIDUAL') return '压力残差'
  if (evidenceType === 'COMBINED') return '流量平衡 + 压力残差'
  return evidenceType || '多源监测'
}

function confidenceLabel(confidence?: number | null): string {
  return confidence == null ? '—' : `${Math.round(confidence * 100)}%`
}

/** 带着告警上下文去问管网哨兵，避免用户在问答页重复翻找设备与时间窗 */
function askWhy(alarm: AlarmEvent) {
  const device = alarm.deviceName || alarm.deviceId
  const question = alarm.algorithmEventType
    ? `${device} 这条${algorithmEventLabel(alarm.algorithmEventType)}告警是怎么判断出来的？`
    : `${device} 这条告警是怎么判断出来的？`
  router.push({
    path: '/ai/chat',
    query: {
      deviceId: alarm.deviceId,
      zoneId: String(alarm.zoneId),
      question,
    },
  })
}

/** 当前时间，页头欢迎语用 */
const now = ref(new Date())
const clock = computed(() =>
  now.value.toLocaleString('zh-CN', {
    month: 'long',
    day: 'numeric',
    weekday: 'long',
    hour: '2-digit',
    minute: '2-digit',
  }),
)
let clockTimer: ReturnType<typeof setInterval> | null = null

function resolveZmqConnected(status: ZeroMqStatusResponse | null): boolean {
  if (!status?.enabled) return false
  if (status.connected) return true
  return status.listenerThreadAlive
}

async function refreshZmqStatus() {
  try {
    const status = await fetchZmqStatus()
    zmqConnected.value = resolveZmqConnected(status)
  } catch {
    zmqConnected.value = false
  }
}

async function loadRiskStats() {
  try {
    riskStats.value = await request<{ pipes: number; levels: { level: string; count: number }[] }>(
      http.get('/api/risk/summary', {params:{year:2024}}),
    )
  } catch {
    // 风险模块暂不可用时，首页原有监测数据照常展示。
  }
}

/* ---------- KPI 胶囊 ---------- */
/** 管段总数与各运行状态档位数量（来自管段属性筛选项汇总） */
const pipeTotal = ref(0)
const pipeStatusItems = ref<{ name: string; value: number }[]>([])

function pipeStatusCount(name: string) {
  return pipeStatusItems.value.find((item) => item.name === name)?.value ?? 0
}

const kpiPills = computed(() => [
  { label: '管段总数', value: pipeTotal.value, color: '#185fa5', to: '/asset/device' },
  {
    label: '运行正常',
    value: pipeStatusCount('正常'),
    color: '#16a34a',
    to: '/asset/device',
  },
  {
    label: '状态异常',
    value: pipeStatusCount('偏高') + pipeStatusCount('异常'),
    color: pipeStatusCount('偏高') + pipeStatusCount('异常') ? '#dc2626' : '#64748b',
    to: '/asset/device',
  },
  {
    label: '待处理工单',
    value: orderStats.value.pending,
    color: '#d97706',
    to: '/order/list',
  },
  {
    label: '数据通道',
    value: zmqConnected.value ? '已连接' : '未连接',
    color: zmqConnected.value ? '#16a34a' : '#dc2626',
  },
])

/* ---------- 管段运行状态分布环形图 ---------- */
/** OPSST 三档配色（正常/偏高/异常） */
const OPS_COLORS: Record<string, string> = {
  正常: '#16a34a',
  偏高: '#d97706',
  异常: '#dc2626',
}

const pipeChartRef = ref<HTMLDivElement | null>(null)
let pipeChart: echarts.ECharts | null = null

function renderPipeChart() {
  if (!pipeChartRef.value) return
  if (!pipeChart) {
    pipeChart = echarts.init(pipeChartRef.value)
  }
  pipeChart.setOption({
    tooltip: { trigger: 'item', formatter: '{b} {c} 段（{d}%）' },
    series: [
      {
        type: 'pie',
        radius: ['58%', '82%'],
        label: {
          show: true,
          position: 'center',
          formatter: () => `{v|${pipeTotal.value}}\n{t|总管段数}`,
          rich: {
            v: { fontSize: 22, fontWeight: 600, color: '#0f172a' },
            t: { fontSize: 11, color: '#94a3b8', padding: [4, 0, 0, 0] },
          },
        },
        data: pipeStatusItems.value.map((item) => ({
          value: item.value,
          name: item.name,
          itemStyle: { color: OPS_COLORS[item.name] ?? '#94a3b8' },
        })),
      },
    ],
  })
}

/** 管段运行状态分布：筛选项接口已按 OPSST 汇总了各档数量，总数另取一次分页的 total */
async function loadPipeStatus() {
  try {
    const [filters, page] = await Promise.all([getFilters(), getPage({ page: 1, size: 1 })])
    pipeStatusItems.value = (filters.values?.OPSST ?? []).map((item) => ({
      name: item.value,
      value: item.count,
    }))
    pipeTotal.value = page.total
    renderPipeChart()
  } catch {
    /* 管段数据不可用时不阻塞首页其它区域 */
  }
}

/* ---------- 工单漏斗 ---------- */
const orderChartRef = ref<HTMLDivElement | null>(null)
let orderChart: echarts.ECharts | null = null

function renderOrderChart() {
  if (!orderChartRef.value) return
  if (!orderChart) {
    orderChart = echarts.init(orderChartRef.value)
  }
  const s = orderStats.value
  orderChart.setOption({
    tooltip: { trigger: 'item' },
    series: [
      {
        type: 'funnel',
        left: '8%',
        width: '84%',
        top: 6,
        bottom: 6,
        sort: 'none',
        gap: 4,
        label: {
          show: true,
          position: 'inside',
          formatter: (p: { name: string; value: number }) => `${p.name} ${p.value}`,
          color: '#fff',
          fontSize: 11,
        },
        data: [
          { value: s.total || 1, name: '工单总数', itemStyle: { color: '#a8ccec' } },
          { value: s.pending || 0.01, name: '待处理', itemStyle: { color: '#d97706' } },
          { value: s.inProgress || 0.01, name: '处理中', itemStyle: { color: '#378add' } },
          { value: s.completed || 0.01, name: '已完成', itemStyle: { color: '#16a34a' } },
        ],
      },
    ],
  })
}

onMounted(async () => {
  clockTimer = setInterval(() => (now.value = new Date()), 30_000)
  const order = await fetchOrderStatistics().catch(() => null)
  if (order) orderStats.value = order
  await refreshZmqStatus()
  zmqPollTimer = setInterval(refreshZmqStatus, 10_000)
  loadRiskStats()
  loadPipeStatus()
  // 数据到位后再渲染右侧小图（模板 ref 需要 DOM 已挂载）
  await nextTick()
  renderPipeChart()
  renderOrderChart()
  chartResizeObserver = new ResizeObserver(() => {
    pipeChart?.resize()
    orderChart?.resize()
  })
  for (const element of [pipeChartRef.value, orderChartRef.value]) {
    if (element) chartResizeObserver.observe(element)
  }
})

onUnmounted(() => {
  if (zmqPollTimer) clearInterval(zmqPollTimer)
  if (clockTimer) clearInterval(clockTimer)
  chartResizeObserver?.disconnect()
  chartResizeObserver = null
  pipeChart?.dispose()
  orderChart?.dispose()
  pipeChart = null
  orderChart = null
})
</script>

<template>
  <div class="page-container">
    <div class="page-header">
      <div>
        <h2>指挥舱</h2>
        <p class="page-desc">这里是管网风险与台账概览 · {{ clock }}</p>
      </div>
      <el-tag :type="connected ? 'success' : 'info'" size="small" effect="light" round>
        <span class="live-dot" :class="{ 'live-dot--on': connected }" />
        {{ linkText }}
      </el-tag>
    </div>

    <!-- KPI 指标胶囊带：可点击跳转 -->
    <StatPills :pills="kpiPills" @click="(p) => p.to && router.push(p.to)" />

    <div class="bento dash-bento">
      <!-- 主看板：逐管段实时流量压力 -->
      <section class="page-card bento__col-8">
        <div class="panel-head">
          <h3>台账流量与压力</h3>
          <span class="panel-head__hint">2024 样例台账 · 非实时测点</span>
        </div>
        <FlowPressureChart />
      </section>

      <!-- 右列：管段运行状态 + 工单漏斗 -->
      <section class="page-card bento__col-4 right-col">
        <div class="panel-head">
          <h3>管段运行状态</h3>
          <span class="panel-head__hint">共 {{ pipeTotal }} 段</span>
        </div>
        <div ref="pipeChartRef" class="mini-chart mini-chart--donut" />
        <div class="pipe-status-legend">
          <span v-for="item in pipeStatusItems" :key="item.name" class="legend-item">
            <i class="legend-item__dot" :style="{ background: OPS_COLORS[item.name] ?? '#94a3b8' }" />
            {{ item.name }}
            <b>{{ item.value }}</b>
          </span>
        </div>
      </section>

      <section class="page-card bento__col-4 order-card">
        <div class="panel-head">
          <h3>工单流转</h3>
          <span class="panel-head__hint">共 {{ orderStats.total }} 单</span>
        </div>
        <div v-if="orderStats.total" ref="orderChartRef" class="mini-chart mini-chart--funnel" />
        <div v-else class="order-empty">
          <strong>当前没有工单</strong>
          <span>有告警生成工单后，会在这里显示处理进度。</span>
          <el-button link type="primary" @click="router.push('/order/list')">查看工单</el-button>
        </div>
      </section>

      <section class="page-card bento__col-4 risk-card">
        <div class="panel-head">
          <h3>管段风险概况</h3>
          <span class="panel-head__hint">{{ riskStats?.pipes ?? '—' }} 条已评估</span>
        </div>
        <div v-if="riskStats" class="risk-card__metrics">
          <div class="risk-card__metric risk-card__metric--high">
            <strong>{{ highRiskCount }}</strong><span>高风险</span>
          </div>
          <div class="risk-card__metric risk-card__metric--elevated">
            <strong>{{ elevatedRiskCount }}</strong><span>较高风险</span>
          </div>
        </div>
        <p v-else class="risk-card__unavailable">风险数据暂不可用</p>
        <div class="risk-card__foot">
          <span>2024 年参考评估 · 规则快照分级</span>
          <el-button link type="primary" @click="router.push('/risk/overview')">查看管段清单</el-button>
        </div>
      </section>
    </div>

    <!-- 预警卡片流 -->
    <section class="page-card">
      <div class="panel-head">
        <h3>最近预警</h3>
        <span v-if="snapshot?.recentAlarms?.length" class="panel-head__hint">
          {{ snapshot.recentAlarms.length }} 条
        </span>
      </div>

      <div v-if="snapshot?.recentAlarms?.length" class="alarm-flow">
        <div
          v-for="alarm in snapshot.recentAlarms"
          :key="alarm.msgId"
          class="alarm-card"
          :class="alarm.leakLevel && alarm.leakLevel >= 3 ? 'alarm-card--danger' : 'alarm-card--warn'"
        >
          <div class="alarm-card__head">
            <strong class="alarm-card__title">{{ alarm.deviceName || alarm.deviceId }}</strong>
            <el-tag
              :type="alarm.leakLevel && alarm.leakLevel >= 3 ? 'danger' : 'warning'"
              size="small"
              effect="light"
            >
              {{ alarm.leakLevel && alarm.leakLevel >= 3 ? '严重' : '预警' }}
            </el-tag>
          </div>
          <p class="alarm-card__row">
            <span class="alarm-label">位置</span>
            <span class="alarm-value">{{ alarm.leakLocation || '未知位置' }}</span>
          </p>
          <p class="alarm-card__row">
            <span class="alarm-label">理由</span>
            <span class="alarm-value">{{ alarm.alarmReason || alarm.description }}</span>
          </p>
          <div
            v-if="alarm.algorithmEventType || alarm.confidence != null || alarm.candidatePipes?.length"
            class="alarm-card__evidence"
            aria-label="算法研判证据"
          >
            <p class="alarm-card__row">
              <span class="alarm-label">算法</span>
              <span class="alarm-value">
                {{ algorithmEventLabel(alarm.algorithmEventType) }}
                <span v-if="alarm.confidence != null"> · 置信度 {{ confidenceLabel(alarm.confidence) }}</span>
              </span>
            </p>
            <p v-if="alarm.evidenceType" class="alarm-card__row">
              <span class="alarm-label">证据</span>
              <span class="alarm-value">{{ evidenceLabel(alarm.evidenceType) }}</span>
            </p>
            <p v-if="alarm.candidatePipes?.length" class="alarm-card__row alarm-card__row--pipes">
              <span class="alarm-label">候选</span>
              <span class="alarm-value alarm-card__pipes">
                <el-tag
                  v-for="pipe in alarm.candidatePipes"
                  :key="pipe.pipeId"
                  size="small"
                  effect="plain"
                >
                  {{ pipe.pipeId || '未命名管段' }}
                </el-tag>
              </span>
            </p>
            <p v-if="alarm.suggestAction" class="alarm-card__row">
              <span class="alarm-label">建议</span>
              <span class="alarm-value">{{ alarm.suggestAction }}</span>
            </p>
          </div>
          <div class="alarm-card__foot">
            <span class="alarm-card__time">{{ alarm.eventTime }}</span>
            <el-tag v-if="alarm.orderCreated" size="small" type="success" effect="light">
              已生成工单
            </el-tag>
            <el-button v-else size="small" type="warning" plain @click="router.push('/order/list')">
              去处理
            </el-button>
            <el-button size="small" type="primary" link @click="askWhy(alarm)">为什么</el-button>
          </div>
        </div>
      </div>
      <div v-else class="alarm-empty">
        <strong>当前无预警</strong>
        <span>新的异常检测结果会显示在这里。</span>
      </div>
    </section>
  </div>
</template>

<style scoped lang="scss">
@use '@/styles/variables.scss' as *;

/* 顶栏状态标签里的小圆点：连上时呼吸，断开时静态灰 */
.live-dot {
  display: inline-block;
  width: 6px;
  height: 6px;
  margin-right: 6px;
  border-radius: 50%;
  background: $text-tertiary;
  vertical-align: middle;

  &--on {
    background: $success;
    box-shadow: 0 0 0 3px rgba(22, 163, 74, 0.16);
    animation: pulse 2s ease-in-out infinite;
  }
}

@keyframes pulse {
  0%,
  100% {
    box-shadow: 0 0 0 3px rgba(22, 163, 74, 0.16);
  }
  50% {
    box-shadow: 0 0 0 6px rgba(22, 163, 74, 0.06);
  }
}

.dash-bento {
  margin-bottom: 16px;
}

.panel-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 14px;

  h3 {
    display: flex;
    align-items: center;
    gap: 9px;
    margin: 0;
    font-size: 15px;
    font-weight: 600;
    color: $text-primary;

    &::before {
      content: '';
      flex: 0 0 auto;
      width: 3px;
      height: 14px;
      border-radius: 2px;
      background: linear-gradient(180deg, $primary-hover, $primary-color);
    }
  }

  &__hint {
    font-size: 12px;
    color: $text-tertiary;
    white-space: nowrap;
  }
}

.right-col {
  display: flex;
  flex-direction: column;
}

/* 小图容器高度：环形 150px，漏斗 130px，随 bento 列宽自适应 */
.mini-chart {
  width: 100%;

  &--donut {
    flex: 1 1 auto;
    height: 0;
    min-height: 220px;
  }

  &--funnel {
    height: 130px;
  }
}

.order-empty {
  flex: 1;
  min-height: 130px;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 6px;
  text-align: center;

  strong { font-size: 14px; font-weight: 600; color: $text-primary; }
  span { font-size: 12px; color: $text-secondary; }
}

.order-card {
  display: flex;
  flex-direction: column;

  .mini-chart--funnel {
    flex: 1;
    min-height: 130px;
    height: 0;
  }
}

.alarm-empty {
  display: flex;
  align-items: center;
  gap: 12px;
  min-height: 68px;
  padding: 0 14px;
  border-radius: $card-radius-sm;
  background: $bg-panel-2;

  strong { font-size: 13px; color: $text-primary; }
  span { font-size: 12px; color: $text-secondary; }
}

.risk-card {
  display: flex;
  flex-direction: column;

  &__metrics {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 10px;
  }

  &__metric {
    min-height: 92px;
    display: flex;
    flex-direction: column;
    justify-content: center;
    gap: 5px;
    padding: 12px 16px;
    border-radius: $card-radius-sm;

    strong { font-size: 25px; line-height: 1; font-variant-numeric: tabular-nums; }
    span { font-size: 12px; color: $text-secondary; }

    &--high { background: #fef2f2; strong { color: $danger; } }
    &--elevated { background: #fffbeb; strong { color: $warning; } }
  }

  &__unavailable { margin: 18px 0; font-size: 13px; color: $text-secondary; }

  &__foot {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 10px;
    margin-top: auto;
    padding-top: 10px;
    font-size: 12px;
    color: $text-tertiary;
  }
}

/* 管段运行状态图例 */
.pipe-status-legend {
  display: flex;
  flex-wrap: wrap;
  gap: 8px 18px;
  margin-top: 12px;
  padding-top: 12px;
  border-top: 1px dashed $border-color;
}

.legend-item {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: $text-secondary;

  &__dot {
    width: 8px;
    height: 8px;
    border-radius: 50%;
  }

  b {
    color: $text-primary;
    font-variant-numeric: tabular-nums;
  }
}

/* 预警卡片流：两列网格，等级色条在左 */
.alarm-flow {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(340px, 1fr));
  gap: 12px;
}

.alarm-card {
  position: relative;
  padding: 12px 14px 12px 18px;
  border: 1px solid $border-color;
  border-radius: $card-radius-sm;
  background: $bg-panel-2;

  &::before {
    content: '';
    position: absolute;
    left: 0;
    top: 10px;
    bottom: 10px;
    width: 3px;
    border-radius: 0 3px 3px 0;
  }

  &--danger::before {
    background: $danger;
  }

  &--warn::before {
    background: $warning;
  }

  &__head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 8px;
    margin-bottom: 6px;
  }

  &__title {
    font-size: 14px;
    color: $text-primary;
  }

  &__row {
    margin: 0 0 4px;
    font-size: 13px;
    line-height: 1.5;

    &--pipes {
      display: flex;
      align-items: flex-start;
    }
  }

  &__evidence {
    margin-top: 8px;
    padding-top: 8px;
    border-top: 1px dashed $border-color;
  }

  &__pipes {
    display: flex;
    flex-wrap: wrap;
    gap: 4px;
    min-width: 0;
  }

  &__foot {
    display: flex;
    align-items: center;
    gap: 10px;
    margin-top: 8px;
  }

  &__time {
    font-size: 12px;
    color: $text-tertiary;
    font-variant-numeric: tabular-nums;
  }
}

.alarm-label {
  display: inline-block;
  width: 36px;
  color: $text-tertiary;
}

.alarm-value {
  color: $text-secondary;
}

@media (max-width: 1180px) {
  .dash-bento {
    & > .bento__col-8,
    & > .bento__col-4 {
      grid-column: span 12;
    }
  }
}
</style>
