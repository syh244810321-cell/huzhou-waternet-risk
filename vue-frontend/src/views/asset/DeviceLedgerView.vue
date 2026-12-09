<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { Monitor, Refresh, Search } from '@element-plus/icons-vue'
import {
  getColumns,
  getPage,
  type ColumnGroup,
  type PipePropertyRow,
} from '@/api/pipes'

/**
 * 设备台账 —— 管段视角的主从视图（Master-Detail）。
 *
 * 数据源改为管道属性数据（DemoPipes）：
 *   1. 每条管段即一条台账记录，名称 = 「管段编号 · 所在道路」
 *   2. 左侧列表每行内直接展示该管段的运行压力（PRESS）与流量（FLOW）
 *   3. 右侧详情面板按基础属性 / 水力运行 / 运维管理 / 周边环境分组展示
 */
const loading = ref(false)
const rows = ref<PipePropertyRow[]>([])
const total = ref(0)
const page = ref(1)
const size = ref(50)
const keyword = ref('')

/** 列定义（分组 + 字段标签/类型），来自后端管道属性表 */
const columnGroups = ref<ColumnGroup[]>([])
/** 当前选中的管段 */
const activeRow = ref<PipePropertyRow | null>(null)

/* ---------- 取值与格式化 ---------- */

function fieldOf(row: PipePropertyRow | null, key: string): unknown {
  if (!row) return null
  const v = row.fields?.[key]
  return v == null || v === '' ? null : v
}

function toNumber(v: unknown): number | null {
  if (v == null || v === '') return null
  const n = Number(v)
  return Number.isFinite(n) ? n : null
}

/** 行内读数：压力 / 流量，保留两位小数，缺失显示占位符 */
function fmtReading(v: unknown, digits = 2): string {
  const n = toNumber(v)
  return n == null ? '—' : n.toFixed(digits)
}

/** 详情字段：数值型去掉多余小数，其余原样展示 */
function fmtField(v: unknown, type: string): string {
  if (v == null || v === '') return '—'
  if (type === 'number') {
    const n = toNumber(v)
    return n == null ? String(v) : String(n)
  }
  return String(v)
}

const activePress = computed(() => fmtReading(fieldOf(activeRow.value, 'PRESS')))
const activeFlow = computed(() => fmtReading(fieldOf(activeRow.value, 'FLOW')))
const activeOpStatus = computed(() => {
  const v = fieldOf(activeRow.value, 'OPSST')
  return v == null ? null : String(v)
})

/* ---------- 加载 ---------- */

async function loadData() {
  loading.value = true
  try {
    const res = await getPage({
      keyword: keyword.value.trim() || undefined,
      page: page.value,
      size: size.value,
    })
    rows.value = res.records
    total.value = res.total
    // 主从视图：默认选中第一条，右侧面板不空
    const stillVisible = rows.value.find((r) => r.bh === activeRow.value?.bh)
    activeRow.value = stillVisible ?? rows.value[0] ?? null
  } finally {
    loading.value = false
  }
}

function search() {
  page.value = 1
  loadData()
}

function resetFilter() {
  keyword.value = ''
  search()
}

function changePage(p: number) {
  page.value = p
  loadData()
}

onMounted(async () => {
  try {
    const cols = await getColumns()
    columnGroups.value = cols.groups
  } catch {
    /* 列定义失败不影响列表主体 */
  }
  await loadData()
})
</script>

<template>
  <div class="page-container">
    <div class="page-header">
      <div>
        <h2>设备台账</h2>
        <p class="page-desc">
          以「管段编号 + 所在道路」标识设备，行内直接展示该管段的运行压力与流量，点击查看完整属性
        </p>
      </div>
      <div class="header-actions">
        <el-button :icon="Refresh" :loading="loading" @click="loadData">刷新</el-button>
      </div>
    </div>

    <!-- 主从视图：左列表 + 右详情 -->
    <div class="master-detail">
      <!-- 左：管段列表（名称 = 管段编号 · 道路，行内带压力/流量） -->
      <div class="page-card list-card">
        <div class="list-toolbar">
          <el-input
            v-model="keyword"
            :prefix-icon="Search"
            placeholder="管段编号 / 道路 / 任意字段"
            clearable
            size="default"
            @clear="search"
            @keyup.enter="search"
          />
          <el-button size="default" :icon="Refresh" :disabled="!keyword" @click="resetFilter">
            重置
          </el-button>
        </div>

        <div class="list-count">共 {{ total }} 条管段</div>

        <div v-loading="loading" class="device-list">
          <button
            v-for="row in rows"
            :key="row.bh"
            class="device-row"
            :class="{ 'device-row--active': activeRow?.bh === row.bh }"
            @click="activeRow = row"
          >
            <span class="device-row__body">
              <span class="device-row__name">
                {{ row.bh }}
                <em v-if="row.szdls" class="device-row__road">· {{ row.szdls }}</em>
              </span>
              <span class="device-row__meta">
                <template v-if="fieldOf(row, 'GJ')">DN{{ fmtField(fieldOf(row, 'GJ'), 'number') }}</template>
                <template v-else>管径未知</template>
                <template v-if="fieldOf(row, 'CZ')"> · {{ fieldOf(row, 'CZ') }}</template>
              </span>
            </span>
            <span class="device-row__readings">
              <span class="reading">
                <span class="reading__k">压力</span>
                <b class="reading__v">{{ fmtReading(fieldOf(row, 'PRESS')) }}</b>
              </span>
              <span class="reading">
                <span class="reading__k">流量</span>
                <b class="reading__v">{{ fmtReading(fieldOf(row, 'FLOW')) }}</b>
              </span>
            </span>
          </button>
          <el-empty v-if="!loading && !rows.length" description="没有符合条件的管段" />
        </div>

        <el-pagination
          :current-page="page"
          :page-size="size"
          layout="prev, pager, next"
          small
          :total="total"
          @current-change="changePage"
        />
      </div>

      <!-- 右：管段详情 -->
      <div class="detail-pane">
        <template v-if="activeRow">
          <div class="page-card detail-card">
            <div class="detail-head">
              <div class="detail-head__title">
                <h3>{{ activeRow.bh }}</h3>
                <el-tag v-if="activeRow.szdls" size="small" effect="plain">{{ activeRow.szdls }}</el-tag>
                <el-tag v-if="activeOpStatus" size="small" type="success" effect="light">
                  {{ activeOpStatus }}
                </el-tag>
              </div>
              <div class="detail-head__readings">
                <div class="reading-block">
                  <span class="reading-block__label">运行压力 (MPa)</span>
                  <strong class="reading-block__value">{{ activePress }}</strong>
                </div>
                <div class="reading-block">
                  <span class="reading-block__label">管道流量</span>
                  <strong class="reading-block__value">{{ activeFlow }}</strong>
                </div>
              </div>
            </div>

            <div v-for="g in columnGroups" :key="g.group" class="group-block">
              <div class="group-block__head">{{ g.groupLabel }}</div>
              <div class="detail-grid">
                <div v-for="c in g.columns" :key="c.key" class="detail-item">
                  <label>{{ c.label }}</label>
                  <span>{{ fmtField(fieldOf(activeRow, c.key), c.type) }}</span>
                </div>
              </div>
            </div>
          </div>
        </template>

        <div v-else class="page-card detail-card detail-card--empty">
          <el-icon :size="36" color="#94a3b8"><Monitor /></el-icon>
          <p>在左侧选择一条管段查看完整属性</p>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped lang="scss">
@use '@/styles/variables.scss' as *;

.page-desc {
  margin: 6px 0 0;
  font-size: 13px;
  color: $text-secondary;
}

.header-actions {
  display: flex;
  align-items: center;
  gap: 10px;
}

/* ---------- 主从布局 ---------- */
.master-detail {
  display: grid;
  grid-template-columns: minmax(340px, 440px) minmax(0, 1fr);
  gap: 16px;
  align-items: start;
}

@media (max-width: 1100px) {
  .master-detail {
    grid-template-columns: minmax(0, 1fr);
  }
}

.list-card {
  padding: 12px 12px 14px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.list-toolbar {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  gap: 8px;

  .el-input,
  .el-select {
    width: 100%;
  }
}

.list-count {
  font-size: 12px;
  color: $text-tertiary;
}

.device-list {
  min-height: 300px;
  max-height: calc(100vh - 340px);
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.device-row {
  display: flex;
  align-items: center;
  gap: 10px;
  width: 100%;
  padding: 8px 10px;
  border: 1px solid transparent;
  border-radius: 8px;
  background: transparent;
  cursor: pointer;
  text-align: left;
  font: inherit;
  transition: background 0.15s, border-color 0.15s;

  &:hover {
    background: $bg-panel-2;
  }

  &--active {
    background: $primary-bg;
    border-color: $primary-border;
  }

  &__body {
    flex: 1;
    min-width: 0;
    display: flex;
    flex-direction: column;
    gap: 2px;
  }

  &__name {
    font-size: 13px;
    font-weight: 600;
    color: $text-primary;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  &__road {
    font-style: normal;
    font-weight: 500;
    color: $primary-color;
  }

  &__meta {
    font-size: 11px;
    color: $text-tertiary;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }

  /* 行内读数：压力 / 流量 */
  &__readings {
    flex: 0 0 auto;
    display: flex;
    gap: 12px;
  }
}

.reading {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  min-width: 46px;

  &__k {
    font-size: 10px;
    color: $text-tertiary;
  }

  &__v {
    font-size: 13px;
    font-weight: 600;
    color: $teal;
    font-variant-numeric: tabular-nums;
  }
}

.list-card :deep(.el-pagination) {
  justify-content: center;
  margin-top: 6px;
}

/* ---------- 详情面板 ---------- */
.detail-pane {
  display: flex;
  flex-direction: column;
  gap: 14px;
  min-width: 0;
}

.detail-card {
  padding: 16px 20px;

  &--empty {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 10px;
    padding: 60px 20px;
    color: $text-tertiary;

    p {
      margin: 0;
      font-size: 13px;
    }
  }
}

.detail-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 12px;
  padding-bottom: 14px;
  margin-bottom: 14px;
  border-bottom: 1px solid $border-color;

  &__title {
    display: flex;
    align-items: center;
    gap: 8px;

    h3 {
      margin: 0;
      font-size: 16px;
      color: $text-primary;
    }
  }

  &__readings {
    display: flex;
    gap: 24px;
  }
}

.reading-block {
  display: flex;
  flex-direction: column;
  gap: 2px;

  &__label {
    font-size: 11px;
    color: $text-tertiary;
  }

  &__value {
    font-size: 20px;
    font-weight: 600;
    color: $text-primary;
    font-variant-numeric: tabular-nums;
  }
}

.group-block {
  margin-bottom: 16px;

  &:last-child {
    margin-bottom: 0;
  }

  &__head {
    font-size: 13px;
    font-weight: 600;
    color: $text-secondary;
    margin-bottom: 8px;
  }
}

.detail-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(160px, 1fr));
  gap: 10px 16px;
}

.detail-item {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 8px 12px;
  border-radius: 8px;
  background: var(--wn-bg-inset);

  label {
    font-size: 11px;
    color: $text-tertiary;
  }

  span {
    font-size: 13px;
    color: $text-primary;
  }
}
</style>
