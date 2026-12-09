<script setup lang="ts">
/**
 * 管道基本信息表（管理员视角）。
 * - 顶部 tab：基础属性 / 水力运行 / 运维管理 / 周边环境
 * - 左侧多维筛选（枚举型字段）
 * - 右侧分页表格，每行可展开看完整属性
 * - 字段可勾选显示/隐藏（顶部"列设置"按钮 → 弹窗）
 */
import { computed, onMounted, reactive, ref, toRefs, watch } from 'vue'
import {
  getColumns,
  getFilters,
  getPage,
  type ColumnDef,
  type ColumnGroup,
  type FilterValue,
  type PipePropertyColumns,
  type PipePropertyFilters,
  type PipePropertyRow,
} from '@/api/pipes'

// ==================== Props ====================
/** 外部指定管段 ID 时只展示该管段（嵌入用）。null/0 = 全部。 */
const props = defineProps<{
  pipeId?: number | string | null
  /** 管段编号（与 pipeId 二选一，优先级更高；自动填入搜索框触发查询） */
  pipeBh?: string | null
}>()
const { pipeId, pipeBh } = toRefs(props)

// ==================== 状态 ====================
const columnsData = ref<PipePropertyColumns | null>(null)
const filtersData = ref<PipePropertyFilters | null>(null)
// 不同 tab 的搜索框 placeholder（按当前 tab 的代表性字段提示用户）
const searchPlaceholder = computed(() => {
  switch (activeGroup.value) {
    case 'hydraulic':
      return '压力 / 流量 / 流速 / 状态'
    case 'operation':
      return '事故次数 / CO₂ 修复 / 权属 / 状态'
    case 'environment':
      return '管材 / 管径 / 接口 / 周边'
    default:
      return '管段编号 / 道路 / 任意字段'
  }
})
// 搜索 input 引用：用于切 tab / 外部 pipeId 变化时自动聚焦
const searchInputRef = ref<HTMLInputElement | null>(null)
function focusSearchInput() {
  // nextTick 等 DOM 更新完再聚焦
  setTimeout(() => {
    searchInputRef.value?.focus()
  }, 0)
}

const activeGroup = ref<'basic' | 'hydraulic' | 'operation' | 'environment'>('basic')
const keyword = ref('')
const page = ref(1)
const size = ref(20)
const total = ref(0)
const loading = ref(false)
const rows = ref<PipePropertyRow[]>([])
const expanded = ref<Set<string>>(new Set())

// 多维筛选（字段 key -> 选中值集合）
const selectedFilters = reactive<Record<string, Set<string>>>({})
// 自定义列（字段 key -> 是否显示）
const visibleCols = reactive<Record<string, boolean>>({})
const colDialogVisible = ref(false)

// ==================== 计算 ====================
const activeGroupDef = computed<ColumnGroup | undefined>(() =>
  columnsData.value?.groups.find((g) => g.group === activeGroup.value),
)

/** 当前 tab 显示的列（默认全开；用户可关掉）。 */
const displayColumns = computed<ColumnDef[]>(() => {
  const cols = activeGroupDef.value?.columns ?? []
  return cols.filter((c) => visibleCols[c.key] !== false)
})



/** 当前 tab 内可作为筛选项的字段（左侧栏按 tab 切换显示）。 */
const filterColumns = computed<ColumnDef[]>(() => {
  return (activeGroupDef.value?.columns ?? []).filter((c) => c.filterable)
})

const totalPages = computed(() => Math.max(1, Math.ceil(total.value / size.value)))

// ==================== 加载 ====================
async function fetchAll() {
  loading.value = true
  try {
    const [c, f, p] = await Promise.all([
      columnsData.value ? Promise.resolve(columnsData.value) : getColumns(),
      filtersData.value ? Promise.resolve(filtersData.value) : getFilters(),
      getPage({
        keyword: keyword.value || undefined,
        filters: flattenFilters(),
        page: page.value,
        size: size.value,
      }),
    ])
    columnsData.value = c
    filtersData.value = f
    rows.value = p.records
    total.value = p.total
  } finally {
    loading.value = false
  }
}

function flattenFilters(): Record<string, string[]> {
  const out: Record<string, string[]> = {}
  for (const [k, set] of Object.entries(selectedFilters)) {
    if (set.size === 0) continue
    out[k] = Array.from(set)
  }
  return out
}

function doSearch() {
  page.value = 1
  fetchAll()
}

function resetFilters() {
  for (const k of Object.keys(selectedFilters)) selectedFilters[k]?.clear()
  keyword.value = ''
  page.value = 1
  fetchAll()
}

function changePage(delta: number) {
  const next = page.value + delta
  if (next < 1 || next > totalPages.value) return
  page.value = next
  fetchAll()
}

function toggleRow(bh: string) {
  if (expanded.value.has(bh)) expanded.value.delete(bh)
  else expanded.value.add(bh)
  // 触发响应式
  expanded.value = new Set(expanded.value)
}

function isExpanded(bh: string): boolean {
  return expanded.value.has(bh)
}

/** 切换左侧筛选 chip。 */
function toggleFilterValue(key: string, v: string) {
  if (!selectedFilters[key]) selectedFilters[key] = new Set()
  const s = selectedFilters[key]
  if (s.has(v)) s.delete(v)
  else s.add(v)
  doSearch()
}

function isFilterSelected(key: string, v: string): boolean {
  return selectedFilters[key]?.has(v) ?? false
}

/** 清除某个字段的全部筛选值。 */
function clearFilter(key: string) {
  selectedFilters[key]?.clear()
  doSearch()
}

/** 某个字段的选中数量。 */
function selectedCount(key: string): number {
  return selectedFilters[key]?.size ?? 0
}

/** 一组筛选项是否可折叠展示（>5 个折叠到前 5 + "更多"）。 */
function collapseValues(values: FilterValue[]): { show: FilterValue[]; hidden: FilterValue[]; collapsed: boolean } {
  if (values.length <= 5) return { show: values, hidden: [], collapsed: false }
  return { show: values.slice(0, 5), hidden: values.slice(5), collapsed: true }
}

const filterExpanded = reactive<Record<string, boolean>>({})

function toggleFilterExpanded(key: string) {
  filterExpanded[key] = !filterExpanded[key]
}

function fieldValues(key: string): FilterValue[] {
  return filtersData.value?.values[key] ?? []
}

// ==================== 工具 ====================
function formatCell(v: unknown, type: ColumnDef['type']): string {
  if (v === null || v === undefined || v === '') return '—'
  if (type === 'number' && typeof v === 'number') {
    // 整数不带小数点
    if (Number.isInteger(v)) return String(v)
    return Number(v).toFixed(2)
  }
  return String(v)
}

/** "2024-01-15" 这种 Excel 日期转成数字存了，转回可读字符串。 */
function formatDate(v: unknown): string {
  if (v === null || v === undefined || v === '') return '—'
  if (typeof v === 'number') {
    // Excel 日期序列号 → JS Date
    const d = new Date(Math.round((v - 25569) * 86400 * 1000))
    if (!isNaN(d.getTime())) return d.toISOString().slice(0, 10)
  }
  return String(v)
}

const isDateCol = (c: ColumnDef) => c.type === 'date'

onMounted(() => {
  fetchAll()
})

// 切换 tab：清空搜索、刷新数据、聚焦搜索框，方便用户立刻输入当前 tab 的字段
watch(activeGroup, async () => {
  keyword.value = ''
  page.value = 1
  await fetchAll()
  focusSearchInput()
})

// 外部管段变化时：把管段编号填入搜索框并触发查询，列表只剩该管段；同时聚焦搜索框
// 用 immediate: true，因为组件是 v-if 控制（dialog destroy-on-close），每次打开都是新 mount，
// 普通 watch 不会触发「初始值」的回调。
watch(
  [pipeId, pipeBh],
  async ([id, bh]) => {
    // 优先用 BH（更精确），其次 ID
    const queryValue = (bh && String(bh).trim()) || (id != null && id !== '' && id !== 0 ? String(id) : '')
    if (!queryValue) return
    keyword.value = queryValue
    page.value = 1
    expanded.value = new Set()
    try {
      await fetchAll()
      // 拉完后只保留精确匹配的那一行（避免后端 keyword 模糊命中多条）
      const exact = rows.value.filter(
        (row) =>
          (bh && row.bh === bh) ||
          (id != null && id !== '' && id !== 0 && String(row.id) === String(id)),
      )
      if (exact.length > 0) {
        rows.value = exact
        total.value = exact.length
        expanded.value = new Set([String(exact[0]!.bh)])
      } else if (rows.value.length > 0) {
        expanded.value = new Set([String(rows.value[0]!.bh)])
      }
      focusSearchInput()
    } catch {
      /* ignore */
    }
  },
  { immediate: true },
)
</script>

<template>
  <div class="page">
    <header class="hero">
      <h1>管道基本信息表</h1>
      <p>来源：DemoPipes属性数据.xlsx（管网基础属性 + 水力运行 + 运维管理 + 周边环境，按管段编号 BH 合并）。</p>
    </header>

    <!-- 顶部 tab + 列设置 -->
    <div class="card tab-bar">
      <div class="tabs">
        <button
          v-for="g in columnsData?.groups ?? []"
          :key="g.group"
          class="tab"
          :class="{ active: activeGroup === g.group }"
          @click="activeGroup = g.group"
        >
          {{ g.groupLabel }} <span class="tab-count">{{ g.columns.length }}</span>
        </button>
      </div>
      <div class="tab-actions">
        <button class="btn btn-outline" @click="colDialogVisible = true">⚙ 列设置</button>
      </div>
    </div>

    <div class="layout">
      <!-- 左侧筛选 -->
      <aside class="card sidebar">
        <h3>多维筛选 · {{ activeGroupDef?.groupLabel ?? '' }}</h3>
        <div v-if="!filtersData" class="empty">加载中…</div>
        <div v-else-if="filterColumns.length === 0" class="empty-mini">
          当前分组暂无可筛字段
        </div>
        <div v-else>
          <div v-for="col in filterColumns" :key="col.key" class="filter-row">
            <div class="filter-row-head">
              <span class="lbl">{{ col.label }}</span>
              <button
                v-if="selectedCount(col.key) > 0"
                class="link-btn small"
                @click="clearFilter(col.key)"
              >
                清除 ({{ selectedCount(col.key) }})
              </button>
            </div>
            <div class="chips">
              <template v-for="fv in collapseValues(fieldValues(col.key)).show" :key="fv.value">
                <button
                  class="chip"
                  :class="{ active: isFilterSelected(col.key, fv.value) }"
                  @click="toggleFilterValue(col.key, fv.value)"
                >
                  {{ fv.value }} <small>({{ fv.count }})</small>
                </button>
              </template>
              <template v-if="collapseValues(fieldValues(col.key)).collapsed">
                <button
                  v-if="!filterExpanded[col.key]"
                  class="chip more"
                  @click="toggleFilterExpanded(col.key)"
                >
                  +{{ collapseValues(fieldValues(col.key)).hidden.length }} 更多
                </button>
                <template v-else>
                  <button
                    v-for="fv in collapseValues(fieldValues(col.key)).hidden"
                    :key="fv.value"
                    class="chip"
                    :class="{ active: isFilterSelected(col.key, fv.value) }"
                    @click="toggleFilterValue(col.key, fv.value)"
                  >
                    {{ fv.value }} <small>({{ fv.count }})</small>
                  </button>
                  <button class="chip more" @click="toggleFilterExpanded(col.key)">收起</button>
                </template>
              </template>
              <span v-if="fieldValues(col.key).length === 0" class="empty-mini">无数据</span>
            </div>
          </div>
        </div>
      </aside>

      <!-- 右侧列表 -->
      <main class="card main">
        <div class="filter-bar">
          <input
            ref="searchInputRef"
            v-model="keyword"
            :placeholder="searchPlaceholder"
            class="ipt"
            @keyup.enter="doSearch"
          />
          <button class="btn" @click="doSearch">查询</button>
          <button class="btn btn-outline" @click="resetFilters">重置</button>
          <span class="summary">共 {{ total }} 条 · 第 {{ page }} / {{ totalPages }} 页</span>
        </div>

        <div class="table-wrap">
          <table>
            <thead>
              <tr>
                <th class="th-expand"></th>
                <th>管段编号</th>
                <th>道路</th>
                <th v-for="c in displayColumns" :key="c.key">{{ c.label }}</th>
              </tr>
            </thead>
            <tbody>
              <template v-for="r in rows" :key="r.bh">
                <tr :class="{ expanded: isExpanded(r.bh) }">
                  <td class="td-expand">
                    <button class="expand-btn" @click="toggleRow(r.bh)">
                      {{ isExpanded(r.bh) ? '−' : '+' }}
                    </button>
                  </td>
                  <td><code>{{ r.bh }}</code></td>
                  <td class="ellipsis" :title="r.szdls ?? ''">{{ r.szdls || '—' }}</td>
                  <td v-for="c in displayColumns" :key="c.key">
                    {{ isDateCol(c) ? formatDate(r.fields[c.key]) : formatCell(r.fields[c.key], c.type) }}
                  </td>
                </tr>
                <tr v-if="isExpanded(r.bh)" class="detail-row">
                  <td :colspan="displayColumns.length + 3">
                    <div class="detail-grid">
                      <div v-for="g in columnsData?.groups ?? []" :key="g.group" class="detail-group">
                        <h4>{{ g.groupLabel }}</h4>
                        <dl>
                          <template v-for="c in g.columns" :key="c.key">
                            <dt>{{ c.label }}</dt>
                            <dd>
                              <code>{{ isDateCol(c) ? formatDate(r.fields[c.key]) : formatCell(r.fields[c.key], c.type) }}</code>
                            </dd>
                          </template>
                        </dl>
                      </div>
                    </div>
                  </td>
                </tr>
              </template>
              <tr v-if="!loading && rows.length === 0">
                <td :colspan="displayColumns.length + 3" class="empty">暂无数据</td>
              </tr>
            </tbody>
          </table>
        </div>

        <div class="pager">
          <button class="link-btn" :disabled="page <= 1" @click="changePage(-1)">上一页</button>
          <span>第 {{ page }} 页 / 共 {{ totalPages }} 页</span>
          <button class="link-btn" :disabled="page >= totalPages" @click="changePage(1)">下一页</button>
          <select v-model.number="size" class="ipt small" @change="doSearch">
            <option :value="10">10 / 页</option>
            <option :value="20">20 / 页</option>
            <option :value="50">50 / 页</option>
            <option :value="100">100 / 页</option>
          </select>
        </div>
      </main>
    </div>

    <!-- 列设置弹窗 -->
    <div v-if="colDialogVisible" class="dialog-mask" @click.self="colDialogVisible = false">
      <div class="dialog">
        <h3>列设置（自定义显示）</h3>
        <p class="dialog-tip">勾选要显示的字段（按分组）。分组对应顶部 tab 的列。</p>
        <div v-for="g in columnsData?.groups ?? []" :key="g.group" class="col-group">
          <h4>{{ g.groupLabel }}</h4>
          <div class="col-checks">
            <label v-for="c in g.columns" :key="c.key" class="col-check">
              <input type="checkbox" :checked="visibleCols[c.key] !== false" @change="visibleCols[c.key] = ($event.target as HTMLInputElement).checked" />
              <span>{{ c.label }}</span>
              <small>{{ c.key }}</small>
            </label>
          </div>
        </div>
        <div class="dialog-actions">
          <button class="btn btn-outline" @click="colDialogVisible = false">关闭</button>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.page { max-width: 1600px; margin: 0 auto; padding: 24px; color: #1f2937; }
.hero h1 { margin: 0 0 6px; font-size: 26px; }
.hero p { color: #6b7280; margin: 0 0 18px; }

.card { background: #fff; border-radius: 10px; padding: 16px 20px;
        box-shadow: 0 1px 3px rgba(0,0,0,.06); margin-bottom: 16px; }

/* ============= 顶部 tab ============= */
.tab-bar { display: flex; align-items: center; justify-content: space-between; padding: 12px 20px; }
.tabs { display: flex; gap: 6px; flex-wrap: wrap; }
.tab { background: #f3f4f6; color: #374151; border: 0; border-radius: 6px;
       padding: 8px 14px; cursor: pointer; font: inherit; font-weight: 600; }
.tab.active { background: #2563eb; color: #fff; }
.tab-count { background: rgba(0,0,0,.08); padding: 1px 6px; border-radius: 999px; font-size: 11px; margin-left: 4px; }
.tab.active .tab-count { background: rgba(255,255,255,.25); }

.btn { background: #2563eb; color: #fff; border: 0; border-radius: 6px;
       padding: 8px 14px; cursor: pointer; font-weight: 600; font: inherit; }
.btn-outline { background: #fff; color: #2563eb; border: 1px solid #2563eb; }

/* ============= 双栏布局 ============= */
.layout { display: grid; grid-template-columns: 320px 1fr; gap: 16px; align-items: start; }
.sidebar h3 { margin: 0 0 12px; font-size: 15px; color: #374151; }
.filter-block + .filter-block { margin-top: 12px; }
.filter-row { padding: 8px 0; border-top: 1px dashed #e5e7eb; }
.filter-row-head { display: flex; align-items: center; justify-content: space-between; margin-bottom: 6px; }
.lbl { font-size: 12px; color: #4b5563; font-weight: 600; }
.chips { display: flex; flex-wrap: wrap; gap: 4px; }
.chip { background: #f3f4f6; color: #374151; border: 1px solid transparent;
        border-radius: 999px; padding: 3px 10px; font-size: 12px; cursor: pointer; font: inherit; }
.chip small { color: #9ca3af; margin-left: 2px; }
.chip:hover { background: #e5e7eb; }
.chip.active { background: #dbeafe; color: #1d4ed8; border-color: #93c5fd; }
.chip.more { background: #fff; color: #2563eb; border: 1px dashed #93c5fd; }
.empty-mini { font-size: 12px; color: #9ca3af; }

/* ============= 表格 ============= */
.filter-bar { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 12px; }
.ipt { border: 1px solid #d1d5db; border-radius: 6px; padding: 8px 10px; font: inherit; min-width: 220px; }
.ipt.small { min-width: 110px; }
.summary { color: #6b7280; font-size: 13px; margin-left: auto; }

.table-wrap { overflow-x: auto; }
table { width: 100%; border-collapse: collapse; font-size: 13px; }
th, td { border-bottom: 1px solid #e5e7eb; padding: 8px; text-align: left; white-space: nowrap; }
th { background: #f9fafb; color: #6b7280; font-weight: 600; position: sticky; top: 0; }
tr.expanded > td { background: #eff6ff; }
tr.detail-row > td { background: #f8fafc; padding: 14px 20px; }
.th-expand, .td-expand { width: 36px; text-align: center; }
.expand-btn { background: none; border: 1px solid #d1d5db; border-radius: 4px;
              width: 24px; height: 24px; cursor: pointer; font-weight: 600; color: #4b5563; }
.ellipsis { max-width: 220px; overflow: hidden; text-overflow: ellipsis; }
.empty { text-align: center; color: #9ca3af; padding: 30px; }

.link-btn { background: none; border: 0; color: #2563eb; cursor: pointer; padding: 0 4px; font: inherit; }
.link-btn:disabled { color: #d1d5db; cursor: not-allowed; }
.link-btn.small { font-size: 12px; }

.pager { display: flex; align-items: center; gap: 12px; margin-top: 12px; color: #6b7280; }

/* ============= 详情展开 ============= */
.detail-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(280px, 1fr)); gap: 16px; }
.detail-group h4 { margin: 0 0 8px; color: #1d4ed8; font-size: 13px; }
.detail-group dl { display: grid; grid-template-columns: 1fr 1fr; gap: 4px 12px; margin: 0; }
.detail-group dt { color: #6b7280; font-size: 12px; }
.detail-group dd { margin: 0; font-size: 12px; color: #1f2937; }
.detail-group code { font-family: ui-monospace, Consolas, monospace; }

/* ============= 弹窗 ============= */
.dialog-mask { position: fixed; inset: 0; background: rgba(15,23,42,.45);
                display: flex; align-items: center; justify-content: center; z-index: 1000; }
.dialog { background: #fff; border-radius: 10px; padding: 20px 24px;
          max-width: 720px; width: 90%; max-height: 80vh; overflow-y: auto; }
.dialog h3 { margin: 0 0 12px; color: #111827; }
.dialog-tip { color: #6b7280; font-size: 13px; margin: 0 0 16px; }
.col-group + .col-group { margin-top: 14px; padding-top: 12px; border-top: 1px dashed #e5e7eb; }
.col-group h4 { margin: 0 0 8px; color: #374151; font-size: 13px; }
.col-checks { display: grid; grid-template-columns: repeat(auto-fill, minmax(220px, 1fr)); gap: 6px 14px; }
.col-check { display: flex; align-items: center; gap: 6px; font-size: 13px; color: #1f2937; cursor: pointer; }
.col-check small { color: #9ca3af; font-family: ui-monospace, Consolas, monospace; }
.dialog-actions { display: flex; justify-content: flex-end; gap: 8px; margin-top: 16px; }
</style>