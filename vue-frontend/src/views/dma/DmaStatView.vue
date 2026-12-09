<script setup lang="ts">
import { ref, computed, onMounted } from 'vue'
import MapViewEmbed from '@/views/risk/MapViewEmbed.vue'
import StatPills from '@/components/common/StatPills.vue'
import { loadPipesFromGeoJson, type PipeFeature } from '@/api/gis'

/**
 * 漏损统计分析 —— 左侧事故/维护热力图 + 右侧事故排行榜。
 *
 * 口径统一：严重度 = 历史事故次数 × 3 + 大修/改造(CO₂ 修复)次数
 *   左侧热力图的色深、右侧排行榜的名次，都用这一个口径，两边对得上。
 */
const loading = ref(false)
const loadError = ref('')

/** 管网全量管段（DemoPipes，与左侧 MapViewEmbed 同一份数据） */
const pipes = ref<PipeFeature[]>([])

/** 左侧地图实例：点击排行榜时调用其 focusByKeyword 定位 */
type MapEmbedExpose = { focusByKeyword: (keyword: string, opts?: { popup?: boolean }) => boolean }
const mapRef = ref<MapEmbedExpose | null>(null)
/** 当前已定位的管段（用于排行榜行高亮） */
const focusedKey = ref<string | null>(null)

/** 排行榜分页：每页 10 条，正好和左侧地图高度对齐 */
const pageNo = ref(1)
const pageSize = 10

/** 严重度口径：事故权重 3，大修/维护权重 1 */
function severityOf(p: PipeFeature): { accidents: number; repairs: number; severity: number } {
  const accidents = p.properties.accidentCount ?? 0
  const repairs = p.properties.repairCount ?? 0
  return { accidents, repairs, severity: accidents * 3 + repairs }
}

/* ---------- KPI 胶囊 ---------- */
const kpiPills = computed(() => {
  const problems = pipes.value.filter((p) => severityOf(p).severity > 0).length
  const accidents = pipes.value.reduce((sum, p) => sum + (p.properties.accidentCount ?? 0), 0)
  return [
    { label: '管段总数', value: pipes.value.length, color: '#185fa5' },
    { label: '出过问题管段', value: problems, color: problems > 0 ? '#dc2626' : '#16a34a' },
    { label: '历史事故合计', value: accidents, color: '#0284c7', suffix: '次' },
  ]
})

/* ---------- 事故排行榜 ---------- */
type RankRow = { pipe: PipeFeature; accidents: number; repairs: number; severity: number }

/** 只保留出过问题的管段；严重度相同再看事故次数、风险评分 */
const rankList = computed<RankRow[]>(() =>
  pipes.value
    .map((pipe) => ({ pipe, ...severityOf(pipe) }))
    .filter((row) => row.severity > 0)
    .sort(
      (a, b) =>
        b.severity - a.severity ||
        b.accidents - a.accidents ||
        (b.pipe.properties.risk ?? 0) - (a.pipe.properties.risk ?? 0),
    ),
)

/** 当前页的 10 条；名次用全局下标，翻页后仍接着数 */
const pagedRank = computed<RankRow[]>(() =>
  rankList.value.slice((pageNo.value - 1) * pageSize, pageNo.value * pageSize),
)

/** 榜单内最高严重度，用于把每行的进度条按比例画满 */
const maxSeverity = computed(() => rankList.value[0]?.severity ?? 1)

function severityWidth(severity: number): string {
  return `${Math.max((severity / maxSeverity.value) * 100, 6)}%`
}

/** 管段唯一标识：优先用编号 BH，缺失时退回 ID */
function pipeKey(p: PipeFeature): string {
  return String(p.properties.bh || p.properties.id)
}

/** 点击排行榜行：高亮该行，并让左侧地图自动聚焦到对应管段 */
function focusOnMap(row: RankRow) {
  const key = pipeKey(row.pipe)
  focusedKey.value = key
  mapRef.value?.focusByKeyword(key)
}

async function loadPipes() {
  loading.value = true
  loadError.value = ''
  try {
    const result = await loadPipesFromGeoJson('/gis/DemoPipes.geojson')
    pipes.value = result.features
    pageNo.value = 1
  } catch (e) {
    loadError.value = (e as Error).message
  } finally {
    loading.value = false
  }
}

onMounted(loadPipes)
</script>

<template>
  <div class="page-container">
    <div class="page-header">
      <div>
        <h2>漏损统计分析</h2>
        <p class="page-desc">左侧管网图按历史事故与大修维护次数绘制「问题热力图」，右侧为同一口径的事故排行榜</p>
      </div>
    </div>

    <StatPills :pills="kpiPills" />

    <div class="dma-duo">
      <!-- 左：历史问题热力图（复用风险评估页的 DemoPipes 管网图） -->
      <div class="page-card heatmap-card">
        <div class="section-header">
          <h3>管网历史问题热力图</h3>
          <span class="hint">热度 = 历史事故次数 ×3 + 大修/改造次数</span>
        </div>
        <div class="heatmap-legend">
          <span>问题少</span>
          <span class="gradient-bar" />
          <span>问题多</span>
        </div>
        <div class="map-container">
          <MapViewEmbed ref="mapRef" :hazard-heat="true" minimal />
        </div>
      </div>

      <!-- 右：事故排行榜 -->
      <div v-loading="loading" class="page-card rank-card">
        <div class="section-header">
          <h3>事故排行榜</h3>
          <span class="hint">严重度 = 事故 ×3 + 大修次数 · 点击条目在地图中定位</span>
        </div>

        <ol v-if="rankList.length" class="rank-list">
          <li
            v-for="(row, i) in pagedRank"
            :key="row.pipe.properties.id"
            class="rank-item"
            :class="{ 'is-active': focusedKey === pipeKey(row.pipe) }"
            role="button"
            tabindex="0"
            :title="`在地图中定位管段 ${row.pipe.properties.bh}`"
            @click="focusOnMap(row)"
            @keydown.enter.prevent="focusOnMap(row)"
            @keydown.space.prevent="focusOnMap(row)"
          >
            <span class="rank-no" :class="{ 'rank-no--top': (pageNo - 1) * pageSize + i < 3 }">
              {{ (pageNo - 1) * pageSize + i + 1 }}
            </span>

            <div class="rank-main">
              <div class="rank-title">
                <b>{{ row.pipe.properties.bh }}</b>
                <span class="rank-road">{{ row.pipe.properties.roadName || '-' }}</span>
              </div>
              <span class="rank-bar">
                <span class="rank-bar__fill" :style="{ width: severityWidth(row.severity) }" />
              </span>
            </div>

            <div class="rank-nums">
              <span class="rank-tag rank-tag--acc">事故 {{ row.accidents }}</span>
              <span class="rank-tag rank-tag--rep">大修 {{ row.repairs }}</span>
              <span class="rank-sev">{{ row.severity }}</span>
            </div>
          </li>
        </ol>

        <el-empty v-else :description="loadError ? `数据加载失败：${loadError}` : '暂无事故记录'" />

        <div v-if="rankList.length" class="rank-pager">
          <el-pagination
            v-model:current-page="pageNo"
            :page-size="pageSize"
            :total="rankList.length"
            layout="prev, pager, next"
            size="small"
            background
          />
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped lang="scss">
@use '@/styles/variables.scss' as *;

.dma-duo {
  display: grid;
  grid-template-columns: minmax(0, 1.7fr) minmax(0, 1fr);
  gap: 16px;
  margin-bottom: 16px;
  align-items: stretch;
}

@media (max-width: 1180px) {
  .dma-duo {
    grid-template-columns: minmax(0, 1fr);
  }
}

.heatmap-card {
  margin-bottom: 0;
}

.section-header {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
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
}

.hint {
  font-size: 12px;
  color: $text-tertiary;
}

.heatmap-legend {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 12px;
  font-size: 12px;
  color: $text-secondary;
}

.gradient-bar {
  flex: 1;
  max-width: 200px;
  height: 10px;
  border-radius: 4px;
  background: linear-gradient(to right, #0000ff, #00bfff, #00ff80, #ffff00, #ff4500, #ff0000);
}

.map-container {
  height: 460px;
}

/* MapViewEmbed 内部高度写死 calc(100vh - 60px)，限制到本卡片内 */
.map-container :deep(.map-wrapper) {
  height: 100%;
}

/* ---------- 事故排行榜 ---------- */
.rank-card {
  display: flex;
  flex-direction: column;
  margin-bottom: 0;
  min-height: 0;
}

.rank-list {
  flex: 1;
  min-height: 0;
  margin: 0;
  padding: 0;
  list-style: none;
}

.rank-pager {
  display: flex;
  justify-content: center;
  margin-top: 10px;
}

.rank-item {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 7px 8px;
  margin: 0 -8px;
  border-radius: 6px;
  border-bottom: 1px solid var(--wn-bg-inset);
  cursor: pointer;
  transition: background 0.15s, box-shadow 0.15s;

  &:hover {
    background: rgba(24, 95, 165, 0.05);
  }

  &:focus-visible {
    outline: 2px solid rgba(24, 95, 165, 0.35);
    outline-offset: -2px;
  }

  &.is-active {
    background: rgba(24, 95, 165, 0.09);
    box-shadow: inset 2px 0 0 $primary-color;
  }

  &:last-child {
    border-bottom: 0;
  }
}

.rank-no {
  flex: 0 0 22px;
  height: 22px;
  line-height: 22px;
  text-align: center;
  border-radius: 50%;
  font-size: 11px;
  font-variant-numeric: tabular-nums;
  color: $text-secondary;
  background: var(--wn-bg-inset);

  &--top {
    color: #fff;
    font-weight: 600;
    background: linear-gradient(135deg, #f59e0b, #dc2626);
  }
}

.rank-main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.rank-title {
  display: flex;
  align-items: baseline;
  gap: 8px;
  min-width: 0;

  b {
    font-size: 13px;
    color: $text-primary;
    font-variant-numeric: tabular-nums;
  }
}

.rank-road {
  font-size: 12px;
  color: $text-secondary;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.rank-bar {
  display: block;
  height: 5px;
  border-radius: 3px;
  background: var(--wn-bg-inset);
  overflow: hidden;
}

.rank-bar__fill {
  display: block;
  height: 100%;
  border-radius: 3px;
  background: linear-gradient(90deg, #f59e0b, #dc2626);
}

.rank-nums {
  flex: 0 0 auto;
  display: flex;
  align-items: center;
  gap: 6px;
}

.rank-tag {
  font-size: 11px;
  padding: 2px 6px;
  border-radius: 4px;
  white-space: nowrap;

  &--acc {
    color: #b91c1c;
    background: rgba(220, 38, 38, 0.1);
  }

  &--rep {
    color: #b45309;
    background: rgba(217, 119, 6, 0.12);
  }
}

.rank-sev {
  flex: 0 0 26px;
  text-align: right;
  font-size: 13px;
  font-weight: 600;
  color: $danger;
  font-variant-numeric: tabular-nums;
}
</style>
