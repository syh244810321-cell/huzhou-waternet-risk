<script setup lang="ts">
/**
 * Sparkline —— 极简迷你趋势图（纯 SVG，无依赖）。
 *
 * 用在 KPI 胶囊 / 表格行 / 详情面板里，一眼看出"最近是升是降"。
 * 传一组数值，渲染面积折线；可选末点圆点与涨跌色。
 */
import { computed } from 'vue'

const props = withDefaults(
  defineProps<{
    data: number[]
    width?: number
    height?: number
    /** 线与面积主色 */
    color?: string
  }>(),
  { width: 96, height: 28, color: '#185fa5' },
)

const uid = `spark-${Math.random().toString(36).slice(2, 9)}`

const pts = computed(() => {
  const data = props.data
  if (data.length < 2) return ''
  const min = Math.min(...data)
  const max = Math.max(...data)
  const span = max - min || 1
  const padY = 3
  const innerW = props.width - 4
  return data
    .map((v, i) => {
      const x = 2 + (i / (data.length - 1)) * innerW
      const y = padY + (1 - (v - min) / span) * (props.height - padY * 2)
      return `${x.toFixed(1)},${y.toFixed(1)}`
    })
    .join(' ')
})

const lastPoint = computed(() => {
  const arr = pts.value.split(' ')
  return arr[arr.length - 1] ?? null
})

const areaPath = computed(() => {
  if (!pts.value) return ''
  const [lx] = (lastPoint.value ?? '0,0').split(',')
  return `M2,${props.height - 1} L${pts.value.split(' ').join(' L')} L${lx},${props.height - 1} Z`
})
</script>

<template>
  <svg
    v-if="data.length >= 2"
    :width="width"
    :height="height"
    :viewBox="`0 0 ${width} ${height}`"
    class="sparkline"
    aria-hidden="true"
  >
    <defs>
      <linearGradient :id="uid" x1="0" y1="0" x2="0" y2="1">
        <stop offset="0%" :stop-color="color" stop-opacity="0.22" />
        <stop offset="100%" :stop-color="color" stop-opacity="0" />
      </linearGradient>
    </defs>
    <path :d="areaPath" :fill="`url(#${uid})`" />
    <polyline
      :points="pts"
      fill="none"
      :stroke="color"
      stroke-width="1.5"
      stroke-linejoin="round"
      stroke-linecap="round"
    />
    <circle
      v-if="lastPoint"
      :cx="lastPoint.split(',')[0]"
      :cy="lastPoint.split(',')[1]"
      r="2.2"
      :fill="color"
    />
  </svg>
</template>

<style scoped>
.sparkline {
  display: block;
}
</style>
