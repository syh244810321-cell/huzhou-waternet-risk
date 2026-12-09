<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import {http,request} from '@/utils/request'
import { Refresh } from '@element-plus/icons-vue'

/**
 * 属性洞察：展示 tools/attribute_risk_mining.py 从 risk_pipe + risk_burst_event
 * 直接算出的属性贡献表、2024 爆管案例与属性白话说明。
 * 页面不参与计算，数字全部来自脚本生成的 data/kb-insight.json。
 */
interface SingleRow {
  attr: string
  value: string
  n: number
  hits: number
  rate: number
  event_share: number
  lift: number
  conclusion: string
  significant: boolean
}
interface ComboRow {
  dims: string
  value: string
  n: number
  hits: number
  rate: number
  lift: number
  conclusion: string
}
interface CaseRow {
  date: string
  time: string
  pipe_no: string
  road: string
  material: string
  diameter: number | null
  age: number | null
  joint: string
  geo: string
}
interface InsightData {
  source_revision: string
  generated_at: string
  dataset: {
    pipes: number
    events: number
    event_pipes: number
    overall_rate: number
    min_sample: number
    min_hits: number
  }
  single: SingleRow[]
  combos: ComboRow[]
  cases: CaseRow[]
  road_top: { road: string; count: number }[]
  insights: string[]
  attributes: { name: string; text: string }[]
}

const data = ref<InsightData | null>(null)
const minDiameter=ref(300)
const loading = ref(false)
const errorMsg = ref('')

const attrFilter = ref('')
const showAll = ref(false)

const attrOptions = computed(() => Array.from(new Set(data.value?.single.map((r) => r.attr) ?? [])))

const singleRows = computed(() => {
  const rows = data.value?.single ?? []
  return rows
    .filter((r) => (attrFilter.value ? r.attr === attrFilter.value : true))
    .filter((r) => (showAll.value ? true : r.significant))
    .slice()
    .sort((a, b) => b.rate - a.rate)
})

async function load() {
  loading.value = true
  errorMsg.value = ''
  try {
    data.value=await request<InsightData>(http.get('/api/risk/product/insights',{params:{minDiameter:minDiameter.value}}))
  } catch (e) {
    errorMsg.value = `${(e as Error).message}。请检查服务状态或重新读取`
  } finally {
    loading.value = false
  }
}

function rateType(rate: number): 'danger' | 'warning' | 'success' | 'info' {
  if (rate >= 10) return 'danger'
  if (rate >= 5) return 'warning'
  if (rate >= 3) return 'info'
  return 'success'
}

onMounted(load)
</script>

<template>
  <div v-loading="loading" class="page-container">
    <div class="page-header">
      <div>
        <h2>属性洞察</h2>
        <p class="page-desc">
          2024 年样例数据的属性关联与案例；从当前台账只读计算，刷新后纳入属性修订；不代表因果结论
        </p>
      </div>
      <div class="header-actions"><el-select v-model="minDiameter" style="width:180px" @change="load"><el-option label="DN300及以上" :value="300"/><el-option label="全部管径" :value="0"/></el-select>
        <el-button :icon="Refresh" :loading="loading" @click="load">重新读取</el-button>
      </div>
    </div>

    <el-alert v-if="errorMsg" type="error" :closable="false" show-icon :title="errorMsg" />

    <template v-if="data">
      <p class="note">计算时间 {{ data.generated_at }} · 属性版本 {{ data.source_revision }}</p><div class="metric-row">
        <div class="metric-card">
          <span class="metric-label">管段总数</span>
          <strong class="metric-value">{{ data.dataset.pipes.toLocaleString() }}</strong>
          <span class="metric-hint">risk_pipe 台账</span>
        </div>
        <div class="metric-card">
          <span class="metric-label">2024 爆管事件</span>
          <strong class="metric-value">{{ data.dataset.events }}</strong>
          <span class="metric-hint">risk_burst_event</span>
        </div>
        <div class="metric-card">
          <span class="metric-label">涉及管段</span>
          <strong class="metric-value">{{ data.dataset.event_pipes }}</strong>
          <span class="metric-hint">至少爆过 1 次</span>
        </div>
        <div class="metric-card">
          <span class="metric-label">样例故障率</span>
          <strong class="metric-value">{{ data.dataset.overall_rate }}%</strong>
          <span class="metric-hint">每百根曾爆管根数</span>
        </div>
      </div>

      <div class="page-card">
        <p class="note">
          样例故障率 = 该组内 2024 年至少爆过 1 次的管段数 ÷ 该组管段数；事件占比 = 该组事件数 ÷ 全部
          {{ data.dataset.events }} 条；相对总体 = 该组故障率 ÷ 总体故障率。单组管段数 &lt;
          {{ data.dataset.min_sample }} 或爆管管段 &lt; {{ data.dataset.min_hits }} 时标「样本偏少」，不下结论；达到展示阈值也不等于通过统计显著性检验。
          数据只反映 2024 年一年，未做控制变量。
        </p>
      </div>

      <div class="page-card section-card">
        <div class="section-head">
          <div class="section-title-wrap">
            <span class="section-title">一、挖掘：属性与样例故障的关联</span>
            <span class="section-sum">{{ singleRows.length }} 个取值</span>
          </div>
          <div class="section-tools">
            <el-select v-model="attrFilter" size="small" clearable placeholder="全部属性" class="attr-select">
              <el-option v-for="attr in attrOptions" :key="attr" :label="attr" :value="attr" />
            </el-select>
            <el-checkbox v-model="showAll" size="small">含样本不足</el-checkbox>
          </div>
        </div>
        <el-table :data="singleRows" size="small" empty-text="没有符合条件的分组">
          <el-table-column prop="attr" label="属性" width="100" />
          <el-table-column prop="value" label="取值" min-width="140" show-overflow-tooltip />
          <el-table-column prop="n" label="管段数" width="90" align="right" />
          <el-table-column prop="hits" label="爆管管段" width="95" align="right" />
          <el-table-column label="故障率" width="90" align="right">
            <template #default="{ row }">
              <el-tag size="small" :type="rateType(row.rate)" effect="plain">{{ row.rate.toFixed(2) }}%</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="事件占比" width="90" align="right">
            <template #default="{ row }">{{ row.event_share.toFixed(1) }}%</template>
          </el-table-column>
          <el-table-column label="相对总体" width="90" align="right">
            <template #default="{ row }">{{ row.lift.toFixed(2) }}</template>
          </el-table-column>
          <el-table-column prop="conclusion" label="结论" min-width="150" show-overflow-tooltip />
        </el-table>
      </div>

      <div class="page-card section-card">
        <div class="section-head">
          <span class="section-title">特征组合（管段数 ≥ {{ data.dataset.min_sample }}，前 10）</span>
        </div>
        <el-table :data="data.combos" size="small">
          <el-table-column prop="dims" label="组合维度" width="170" show-overflow-tooltip />
          <el-table-column prop="value" label="取值" min-width="180" show-overflow-tooltip />
          <el-table-column prop="n" label="管段数" width="90" align="right" />
          <el-table-column prop="hits" label="爆管管段" width="95" align="right" />
          <el-table-column label="故障率" width="90" align="right">
            <template #default="{ row }">
              <el-tag size="small" :type="rateType(row.rate)" effect="plain">{{ row.rate.toFixed(2) }}%</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="相对总体" width="90" align="right">
            <template #default="{ row }">{{ row.lift.toFixed(2) }}</template>
          </el-table-column>
          <el-table-column prop="conclusion" label="结论" min-width="150" show-overflow-tooltip />
        </el-table>

        <ul class="insight-list">
          <li v-for="(text, index) in data.insights" :key="index">{{ text }}</li>
        </ul>
      </div>

      <div class="page-card section-card">
        <div class="section-head">
          <div class="section-title-wrap">
            <span class="section-title">二、2024 年爆管（抢修）案例</span>
            <span class="section-sum">{{ data.cases.length }} 条样例记录</span>
          </div>
          <span class="section-note">当前筛选下按日期展示前20条</span>
        </div>
        <el-table :data="data.cases" size="small">
          <el-table-column prop="date" label="日期" width="110" />
          <el-table-column prop="time" label="时间" width="80" />
          <el-table-column prop="pipe_no" label="管段编号" width="130" />
          <el-table-column prop="road" label="道路" width="100" />
          <el-table-column prop="material" label="管材" width="100" />
          <el-table-column label="管径(mm)" width="90" align="right">
            <template #default="{ row }">{{ row.diameter ?? '—' }}</template>
          </el-table-column>
          <el-table-column label="管龄(年)" width="90" align="right">
            <template #default="{ row }">{{ row.age ?? '—' }}</template>
          </el-table-column>
          <el-table-column prop="joint" label="接口" width="100" />
          <el-table-column prop="geo" label="地质" min-width="80" />
        </el-table>
        <div class="road-tags">
          <span class="road-tags__label">2024 爆管次数最多的道路</span>
          <el-tag v-for="item in data.road_top" :key="item.road" size="small" type="info" effect="plain">
            {{ item.road }} {{ item.count }} 次
          </el-tag>
        </div>
        <p class="note">
          现有 2024 数据只有爆管记录，没有日常维护工单明细（处理人、措施、费用等台账中不存在）。
        </p>
      </div>

      <div class="page-card section-card">
        <div class="section-head">
          <div class="section-title-wrap">
            <span class="section-title">三、属性白话介绍</span>
            <span class="section-sum">{{ data.attributes.length }} 个固定属性</span>
          </div>
          <span class="section-note">科普级说明，不涉及规范数值，业务可直接定稿</span>
        </div>
        <el-table :data="data.attributes" size="small">
          <el-table-column prop="name" label="属性" width="140" />
          <el-table-column prop="text" label="一句话介绍" min-width="420" />
        </el-table>
      </div>

      <p class="footnote">
        数据生成时间：{{ data.generated_at }}；来源：risk_pipe + risk_burst_event（2024）。
        更新方式：在项目根目录运行 <code>python tools/attribute_risk_mining.py</code>，页面刷新即可。
      </p>
    </template>
  </div>
</template>

<style scoped>
.header-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.metric-row {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 14px;
}

.metric-card {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: 14px 18px;
  background: #fff;
  border: 1px solid #e5eaf2;
  border-radius: 10px;
  box-shadow: 0 1px 3px rgba(15, 23, 42, 0.04);
}

.metric-label {
  color: #64748b;
  font-size: 12.5px;
}

.metric-value {
  color: #0f172a;
  font-size: 24px;
  font-weight: 600;
  line-height: 1.25;
}

.metric-hint {
  color: #94a3b8;
  font-size: 11.5px;
}

.section-card {
  margin-top: 14px;
  padding-bottom: 10px;
}

.section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px 12px;
  margin-bottom: 8px;
}

.section-title-wrap {
  display: flex;
  align-items: center;
  gap: 10px;
}

.section-title {
  color: #0f172a;
  font-size: 15px;
  font-weight: 600;
}

.section-sum,
.section-note {
  color: #64748b;
  font-size: 12.5px;
}

.section-tools {
  display: flex;
  align-items: center;
  gap: 12px;
}

.attr-select {
  width: 140px;
}

.note {
  margin: 6px 0 0;
  color: #64748b;
  font-size: 12.5px;
  line-height: 1.7;
}

.insight-list {
  margin: 10px 0 0;
  padding-left: 18px;
  color: #475569;
  font-size: 13px;
  line-height: 1.85;
}

.road-tags {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 10px;
}

.road-tags__label {
  color: #64748b;
  font-size: 12.5px;
}

.footnote {
  margin: 14px 0 0;
  color: #94a3b8;
  font-size: 12px;
}

.footnote code {
  padding: 1px 5px;
  background: #f1f5f9;
  border-radius: 4px;
  color: #475569;
}

@media (max-width: 900px) {
  .metric-row {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
</style>