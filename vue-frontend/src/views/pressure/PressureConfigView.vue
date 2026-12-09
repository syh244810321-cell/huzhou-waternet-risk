<script setup lang="ts">
import { ref, reactive, computed, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useAuthStore } from '@/stores/auth'
import {
  fetchGlobalPressure,
  updateGlobalPressure,
  resetGlobalPressure,
  fetchDevicePressureList,
  updateDevicePressure,
  updateDevicePressureStatus,
  resetDevicePressure,
  resetAllDevicePressure,
} from '@/api/pressure'
import type { GlobalPressureResponse } from '@/api/pressure'
import { getPage } from '@/api/pipes'

/**
 * 预警系统 —— 压力 / 流量预警阈值配置。
 *
 * 信息层级按「操作频率」重排：
 *   1) 全局统一阈值：低频操作，默认收起为一行摘要条，点开才出现滑块与输入；
 *   2) 设备台账逐段调控：高频操作，页面主体，输入框就近承载「保存修改」。
 *
 * 表格里的「沿用全局」行保持灰显只读，点击来源标签才切换为该管段单独调控，
 * 避免统一阈值与独立阈值在界面上互相覆盖。
 */
const auth = useAuthStore()
const canEdit = computed(() => auth.hasPerm('btn:pressure:config-edit'))
const canReset = computed(() => auth.hasPerm('btn:pressure:reset'))
const canToggleStatus = computed(() => auth.hasPerm('api:pressure:status-update'))

const loading = ref(false)
/** 后端已生效的全局阈值（用于摘要 / 只读行 / 批量填充），与表单草稿分开 */
const globalSaved = ref<GlobalPressureResponse | null>(null)
/** 全局配置区默认收起 */
const globalExpanded = ref(false)

const globalForm = reactive<GlobalPressureResponse>({
  globalUpper: 0,
  globalLower: 0,
  fluctuateTol: 0,
  globalFlowUpper: 0,
  globalFlowLower: 0,
  flowFluctuateTol: 0,
})

type GlobalField = keyof GlobalPressureResponse
const GLOBAL_FIELDS: GlobalField[] = [
  'globalLower',
  'globalUpper',
  'fluctuateTol',
  'globalFlowLower',
  'globalFlowUpper',
  'flowFluctuateTol',
]

/** 全局阈值是否有未保存的修改 */
const globalDirty = computed(() => {
  const saved = globalSaved.value
  if (!saved) return false
  return GLOBAL_FIELDS.some((key) => Math.abs(Number(globalForm[key]) - Number(saved[key])) > 0.0001)
})

/** 后端已生效的全局值（沿用全局的行、批量填充都以它为准） */
function savedGlobal(field: GlobalField): number {
  return Number(globalSaved.value ? globalSaved.value[field] : globalForm[field])
}

/** 压力区间双滑块：值 = [下限, 上限] */
const pressureRange = computed({
  get: (): number[] => [globalForm.globalLower, globalForm.globalUpper],
  set: (values: number | number[]) => {
    if (!Array.isArray(values)) return
    globalForm.globalLower = Number(Number(values[0]).toFixed(2))
    globalForm.globalUpper = Number(Number(values[1]).toFixed(2))
  },
})

/** 流量区间双滑块：值 = [下限, 上限] */
const flowRange = computed({
  get: (): number[] => [globalForm.globalFlowLower, globalForm.globalFlowUpper],
  set: (values: number | number[]) => {
    if (!Array.isArray(values)) return
    globalForm.globalFlowLower = Number(Number(values[0]).toFixed(2))
    globalForm.globalFlowUpper = Number(Number(values[1]).toFixed(2))
  },
})

/** 压力刻度：0~1.6 MPa，与后端校验范围一致 */
const PRESSURE_MARKS: Record<number, string> = {
  0: '0',
  0.4: '0.4',
  0.8: '0.8',
  1.2: '1.2',
  1.6: '1.6 MPa',
}

/** 流量刻度：0~1000 m³/h，与后端校验范围一致 */
const FLOW_MARKS: Record<number, string> = {
  0: '0',
  250: '250',
  500: '500',
  750: '750',
  1000: '1000 m³/h',
}

/** 手柄上方数值气泡的位置：按数值在 0~max 的比例定位到轨道上 */
function bubblePos(value: number, max: number): Record<string, string> {
  const pct = Math.min(1, Math.max(0, Number(value) / max))
  return { left: `calc(8px + (100% - 16px) * ${pct.toFixed(4)})` }
}

/** 波动容忍步进：-/+ 按钮与输入框组合，单位内嵌 */
function nudgeTol(field: 'fluctuateTol' | 'flowFluctuateTol', delta: number, min: number, max: number) {
  const next = Number((Number(globalForm[field]) + delta).toFixed(2))
  globalForm[field] = Math.min(max, Math.max(min, next))
}

/** 数字展示：压力保留两位小数，流量去掉无意义的尾零 */
function fmtPressure(value: number): string {
  return Number(value).toFixed(2)
}
function fmtFlow(value: number): string {
  return String(Number(value))
}

/** 设备台账表格行 */
interface LedgerRow {
  bh: string
  road: string
  /** 单独调控的压力上下限；沿用全局时该值不参与渲染 */
  upper: number
  lower: number
  /** 单独调控的流量上下限；沿用全局时该值不参与渲染 */
  flowUpper: number
  flowLower: number
  status: boolean
  /** 是否已单独调控：false = 沿用全局，四个阈值灰显只读 */
  overridden: boolean
  /** 已保存基线，用于判断该行是否有未保存修改 */
  baseUpper: number
  baseLower: number
  baseFlowUpper: number
  baseFlowLower: number
  /** 保存成功后的短暂绿色标识 */
  savedFlash: boolean
}

const rows = ref<LedgerRow[]>([])
const ledgerQuery = reactive({ keyword: '', page: 1, size: 10 })
const ledgerTotal = ref(0)
/** 已单独调控阈值的管段数量 */
const overrideCount = ref(0)

async function loadAll() {
  loading.value = true
  try {
    const [global, page, deviceList] = await Promise.all([
      fetchGlobalPressure(),
      getPage({
        keyword: ledgerQuery.keyword || undefined,
        page: ledgerQuery.page,
        size: ledgerQuery.size,
      }),
      fetchDevicePressureList(),
    ])

    globalSaved.value = { ...global }
    Object.assign(globalForm, global)

    const overrideMap = new Map(deviceList.map((item) => [item.bh, item]))
    overrideCount.value = deviceList.length
    ledgerTotal.value = page.total
    rows.value = page.records.map((record) => {
      const override = overrideMap.get(record.bh)
      const lower = override?.deviceLower ?? global.globalLower
      const upper = override?.deviceUpper ?? global.globalUpper
      const flowLower = override?.deviceFlowLower ?? global.globalFlowLower
      const flowUpper = override?.deviceFlowUpper ?? global.globalFlowUpper
      return {
        bh: record.bh,
        road: record.szdls ?? '',
        upper,
        lower,
        flowUpper,
        flowLower,
        status: override?.deviceStatus ?? true,
        overridden: Boolean(override),
        baseUpper: upper,
        baseLower: lower,
        baseFlowUpper: flowUpper,
        baseFlowLower: flowLower,
        savedFlash: false,
      }
    })
  } catch (e) {
    ElMessage.error((e as Error).message)
  } finally {
    loading.value = false
  }
}

function search() {
  ledgerQuery.page = 1
  loadAll()
}

/* ---------- 模块一：全局统一阈值 ---------- */

function toggleGlobalPanel() {
  globalExpanded.value = !globalExpanded.value
}

/** 保存全局阈值：数值未变化时不重复提交 */
async function saveGlobal() {
  if (!canEdit.value) return
  if (globalForm.globalLower >= globalForm.globalUpper) {
    ElMessage.warning('压力下限必须小于上限')
    return
  }
  if (globalForm.globalFlowLower >= globalForm.globalFlowUpper) {
    ElMessage.warning('流量下限必须小于上限')
    return
  }
  if (!globalDirty.value) {
    ElMessage.info('阈值未修改，无需保存')
    return
  }
  try {
    await updateGlobalPressure({ ...globalForm })
    ElMessage.success('全局阈值已更新，未单独调控的管段已生效')
    await loadAll()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function resetGlobal() {
  try {
    await ElMessageBox.confirm('确定把全局预警阈值重置为出厂默认值（压力 + 流量）？', '提示', {
      type: 'warning',
    })
  } catch {
    return
  }
  try {
    const reset = await resetGlobalPressure()
    globalSaved.value = { ...reset }
    Object.assign(globalForm, reset)
    ElMessage.success('已恢复全局默认阈值')
    await loadAll()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

/* ---------- 模块二：设备台账逐段调控 ---------- */

/** 是否为「单独调控」行且存在未保存修改 */
function isRowDirty(row: LedgerRow): boolean {
  if (!row.overridden) return false
  return (
    Math.abs(row.lower - row.baseLower) > 0.0001 ||
    Math.abs(row.upper - row.baseUpper) > 0.0001 ||
    Math.abs(row.flowLower - row.baseFlowLower) > 0.0001 ||
    Math.abs(row.flowUpper - row.baseFlowUpper) > 0.0001
  )
}

function pressureInvalid(row: LedgerRow): boolean {
  return row.lower >= row.upper
}

function flowInvalid(row: LedgerRow): boolean {
  return row.flowLower >= row.flowUpper
}

/** 提交该管段单独调控的阈值：成功后不刷新整表，只给该行绿色成功标识 */
async function applyDevice(row: LedgerRow) {
  if (!canEdit.value) return
  if (pressureInvalid(row)) {
    ElMessage.warning('压力下限必须小于上限')
    return
  }
  if (flowInvalid(row)) {
    ElMessage.warning('流量下限必须小于上限')
    return
  }
  try {
    await updateDevicePressure(row.bh, {
      deviceUpper: row.upper,
      deviceLower: row.lower,
      deviceFlowUpper: row.flowUpper,
      deviceFlowLower: row.flowLower,
    })
    row.baseLower = row.lower
    row.baseUpper = row.upper
    row.baseFlowLower = row.flowLower
    row.baseFlowUpper = row.flowUpper
    row.savedFlash = true
    window.setTimeout(() => {
      row.savedFlash = false
    }, 1800)
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

async function toggleDeviceStatus(row: LedgerRow) {
  try {
    await updateDevicePressureStatus(row.bh, !row.status)
    ElMessage.success('状态已切换')
    await loadAll()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

/**
 * 点击阈值来源标签切换调控方式：
 * 沿用全局 → 以已生效的全局阈值为起点，立即启动该管段的单独调控；
 * 单独调控 → 取消该管段独立阈值，恢复沿用全局。
 */
async function toggleSource(row: LedgerRow) {
  if (!canEdit.value) return
  if (row.overridden) {
    try {
      await ElMessageBox.confirm(`确定让管段 ${row.bh} 恢复沿用全局预警阈值？`, '提示', {
        type: 'warning',
      })
    } catch {
      return
    }
    try {
      await resetDevicePressure(row.bh)
      ElMessage.success(`管段 ${row.bh} 已恢复沿用全局阈值`)
      await loadAll()
    } catch (e) {
      ElMessage.error((e as Error).message)
    }
    return
  }

  try {
    await updateDevicePressure(row.bh, {
      deviceUpper: savedGlobal('globalUpper'),
      deviceLower: savedGlobal('globalLower'),
      deviceFlowUpper: savedGlobal('globalFlowUpper'),
      deviceFlowLower: savedGlobal('globalFlowLower'),
    })
    ElMessage.success(`管段 ${row.bh} 已切换为单独调控`)
    await loadAll()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

/** 批量填充：把全局对应值填入当前页所有「单独调控」行，二次确认后仍需逐行保存 */
type BatchField = 'lower' | 'upper' | 'flowLower' | 'flowUpper'
async function bulkFill(target: BatchField, label: string, source: GlobalField, unit: string) {
  if (!canEdit.value) return
  const editable = rows.value.filter((row) => row.overridden)
  if (!editable.length) {
    ElMessage.info('当前页没有单独调控的管段')
    return
  }
  const value = savedGlobal(source)
  try {
    await ElMessageBox.confirm(
      `将当前页 ${editable.length} 段「单独调控」管段的${label}统一填为全局值 ${fmtPressure(value)} ${unit}？填完后需逐行点击「保存修改」生效。`,
      '批量填充',
      { type: 'warning', confirmButtonText: '填入', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  editable.forEach((row) => {
    if (target === 'lower') row.lower = value
    else if (target === 'upper') row.upper = value
    else if (target === 'flowLower') row.flowLower = value
    else row.flowUpper = value
  })
  ElMessage.success(`已填入 ${editable.length} 行，请逐行保存修改`)
}

/** 列表上的统一恢复：一次性取消所有管段的独立阈值 */
async function resetAllDevices() {
  if (!canReset.value) return
  try {
    await ElMessageBox.confirm(
      `确定让全部 ${overrideCount.value} 段管段恢复沿用全局预警阈值？`,
      '提示',
      { type: 'warning' },
    )
  } catch {
    return
  }
  try {
    const cleared = await resetAllDevicePressure()
    ElMessage.success(`已恢复沿用全局阈值（${cleared} 段）`)
    await loadAll()
  } catch (e) {
    ElMessage.error((e as Error).message)
  }
}

onMounted(loadAll)
</script>

<template>
  <div class="page-container pressure-page">
    <div class="page-header">
      <div>
        <h2>管网预警系统</h2>
        <p class="page-desc">
          全局阈值统一兜底；设备台账可按管段单独调控，未单独调控的管段沿用全局阈值
        </p>
      </div>
    </div>

    <!-- ==================== 模块一：全局统一阈值（默认收起） ==================== -->
    <section class="page-card global-module">
      <div
        class="global-bar"
        :class="{ 'is-open': globalExpanded }"
        role="button"
        tabindex="0"
        :aria-expanded="globalExpanded"
        @click="toggleGlobalPanel"
        @keydown.enter.prevent="toggleGlobalPanel"
        @keydown.space.prevent="toggleGlobalPanel"
      >
        <span class="global-bar__gear">⚙</span>
        <span class="global-bar__label">全局默认阈值</span>
        <span class="global-bar__sep">：</span>
        <span class="global-bar__item">
          压力 <b>{{ fmtPressure(globalForm.globalLower) }}–{{ fmtPressure(globalForm.globalUpper) }}</b> MPa
        </span>
        <span class="global-bar__divider">｜</span>
        <span class="global-bar__item">
          流量 <b>{{ fmtFlow(globalForm.globalFlowLower) }}–{{ fmtFlow(globalForm.globalFlowUpper) }}</b> m³/h
        </span>
        <span class="global-bar__divider">｜</span>
        <span class="global-bar__item">
          波动容忍
          <b>±{{ fmtPressure(globalForm.fluctuateTol) }}</b> MPa / <b>±{{ fmtFlow(globalForm.flowFluctuateTol) }}</b> m³/h
        </span>
        <span v-if="globalDirty" class="global-bar__dirty"><i />未保存</span>
        <span class="global-bar__toggle">
          {{ globalExpanded ? '收起' : '展开配置' }}
          <span class="global-bar__chevron" :class="{ 'is-up': globalExpanded }">⌄</span>
        </span>
      </div>

      <el-collapse-transition>
        <div v-show="globalExpanded" class="global-body">
          <div class="warn-grid">
            <!-- 压力预警 -->
            <article class="warn-card">
              <header class="warn-card__head">
                <h4>压力预警</h4>
                <span>超出区间即触发预警</span>
              </header>

              <div class="slider-wrap">
                <div class="slider-bubbles">
                  <span class="slider-bubble" :style="bubblePos(globalForm.globalLower, 1.6)">
                    下限 {{ fmtPressure(globalForm.globalLower) }}
                  </span>
                  <span class="slider-bubble" :style="bubblePos(globalForm.globalUpper, 1.6)">
                    上限 {{ fmtPressure(globalForm.globalUpper) }}
                  </span>
                </div>
                <el-slider
                  v-model="pressureRange"
                  range
                  :min="0"
                  :max="1.6"
                  :step="0.01"
                  :marks="PRESSURE_MARKS"
                  :show-tooltip="false"
                  :disabled="!canEdit"
                />
              </div>

              <div class="range-inputs">
                <label>
                  下限
                  <el-input-number
                    v-model="globalForm.globalLower"
                    :min="0"
                    :max="1.6"
                    :step="0.01"
                    :precision="2"
                    :controls="false"
                    size="small"
                    :disabled="!canEdit"
                  />
                </label>
                <span class="range-inputs__dash">—</span>
                <label>
                  上限
                  <el-input-number
                    v-model="globalForm.globalUpper"
                    :min="0"
                    :max="1.6"
                    :step="0.01"
                    :precision="2"
                    :controls="false"
                    size="small"
                    :disabled="!canEdit"
                  />
                </label>
                <span class="range-inputs__unit">MPa</span>
              </div>

              <div class="tolerance-row">
                <label>波动容忍</label>
                <div class="stepper">
                  <button
                    type="button"
                    class="stepper__btn"
                    :disabled="!canEdit"
                    @click="nudgeTol('fluctuateTol', -0.01, 0, 0.5)"
                  >−</button>
                  <div class="stepper__field">
                    <el-input-number
                      v-model="globalForm.fluctuateTol"
                      :min="0"
                      :max="0.5"
                      :step="0.01"
                      :precision="2"
                      :controls="false"
                      size="small"
                      :disabled="!canEdit"
                    />
                    <span class="stepper__unit">MPa</span>
                  </div>
                  <button
                    type="button"
                    class="stepper__btn"
                    :disabled="!canEdit"
                    @click="nudgeTol('fluctuateTol', 0.01, 0, 0.5)"
                  >+</button>
                </div>
                <span class="tolerance-row__hint">容差内不预警</span>
              </div>
            </article>

            <!-- 流量预警 -->
            <article class="warn-card">
              <header class="warn-card__head">
                <h4>流量预警</h4>
                <span>超出区间即触发预警</span>
              </header>

              <div class="slider-wrap">
                <div class="slider-bubbles">
                  <span class="slider-bubble" :style="bubblePos(globalForm.globalFlowLower, 1000)">
                    下限 {{ fmtFlow(globalForm.globalFlowLower) }}
                  </span>
                  <span class="slider-bubble" :style="bubblePos(globalForm.globalFlowUpper, 1000)">
                    上限 {{ fmtFlow(globalForm.globalFlowUpper) }}
                  </span>
                </div>
                <el-slider
                  v-model="flowRange"
                  range
                  :min="0"
                  :max="1000"
                  :step="1"
                  :marks="FLOW_MARKS"
                  :show-tooltip="false"
                  :disabled="!canEdit"
                />
              </div>

              <div class="range-inputs">
                <label>
                  下限
                  <el-input-number
                    v-model="globalForm.globalFlowLower"
                    :min="0"
                    :max="1000"
                    :step="1"
                    :controls="false"
                    size="small"
                    :disabled="!canEdit"
                  />
                </label>
                <span class="range-inputs__dash">—</span>
                <label>
                  上限
                  <el-input-number
                    v-model="globalForm.globalFlowUpper"
                    :min="0"
                    :max="1000"
                    :step="1"
                    :controls="false"
                    size="small"
                    :disabled="!canEdit"
                  />
                </label>
                <span class="range-inputs__unit">m³/h</span>
              </div>

              <div class="tolerance-row">
                <label>波动容忍</label>
                <div class="stepper">
                  <button
                    type="button"
                    class="stepper__btn"
                    :disabled="!canEdit"
                    @click="nudgeTol('flowFluctuateTol', -1, 0, 200)"
                  >−</button>
                  <div class="stepper__field stepper__field--wide">
                    <el-input-number
                      v-model="globalForm.flowFluctuateTol"
                      :min="0"
                      :max="200"
                      :step="1"
                      :controls="false"
                      size="small"
                      :disabled="!canEdit"
                    />
                    <span class="stepper__unit">m³/h</span>
                  </div>
                  <button
                    type="button"
                    class="stepper__btn"
                    :disabled="!canEdit"
                    @click="nudgeTol('flowFluctuateTol', 1, 0, 200)"
                  >+</button>
                </div>
                <span class="tolerance-row__hint">容差内不预警</span>
              </div>
            </article>
          </div>

          <div class="global-footer">
            <span class="global-footer__hint">保存后立即对未单独调控的管段生效</span>
            <el-button
              v-if="canReset"
              class="global-footer__reset"
              :disabled="!canEdit"
              @click="resetGlobal"
            >重置默认</el-button>
            <el-button
              type="primary"
              class="global-footer__save"
              :class="{ 'is-dirty': globalDirty }"
              :disabled="!canEdit"
              @click="saveGlobal"
            >保存全局阈值</el-button>
          </div>
        </div>
      </el-collapse-transition>
    </section>

    <!-- ==================== 模块二：管段逐段调控（页面主体） ==================== -->
    <section v-loading="loading" class="page-card table-card">
      <div class="ledger-head">
        <div class="ledger-head__title">
          <h3>设备台账逐段调控</h3>
          <span class="ledger-count">共 {{ ledgerTotal }} 段 · 已单独调控 {{ overrideCount }} 段</span>
        </div>

        <div class="ledger-head__tools">
          <el-input
            v-model="ledgerQuery.keyword"
            placeholder="搜索管段编号 / 所在道路"
            clearable
            size="small"
            class="ledger-search"
            @keyup.enter="search"
            @clear="search"
          />
          <el-button size="small" @click="search">查询</el-button>
          <el-button
            class="btn-reset-all"
            size="small"
            :disabled="!overrideCount || !canReset"
            @click="resetAllDevices"
          >
            全部恢复统一
          </el-button>
        </div>
      </div>

      <el-table :data="rows" class="ledger-table">
        <el-table-column label="管段（设备台账）" width="200" align="left">
          <template #default="{ row }">
            <div class="cell-pipe">
              <span class="cell-pipe__bh">{{ row.bh }}</span>
              <span class="cell-pipe__road">{{ row.road || '-' }}</span>
            </div>
          </template>
        </el-table-column>

        <el-table-column min-width="132" align="center">
          <template #header>
            <span class="th-batch">
              <span>压力下限<em>(MPa)</em></span>
              <button
                type="button"
                class="batch-btn"
                :disabled="!canEdit"
                title="将全局压力下限填入当前页单独调控的行"
                @click="bulkFill('lower', '压力下限', 'globalLower', 'MPa')"
              >批量↓</button>
            </span>
          </template>
          <template #default="{ row }">
            <el-input-number
              v-if="row.overridden"
              v-model="row.lower"
              class="ghost-number"
              :class="{ 'is-error': pressureInvalid(row) }"
              :min="0"
              :max="1.6"
              :step="0.01"
              :precision="2"
              :controls="false"
              size="small"
              :disabled="!canEdit"
            />
            <span v-else class="cell-ghost">{{ fmtPressure(savedGlobal('globalLower')) }}</span>
          </template>
        </el-table-column>

        <el-table-column min-width="132" align="center">
          <template #header>
            <span class="th-batch">
              <span>压力上限<em>(MPa)</em></span>
              <button
                type="button"
                class="batch-btn"
                :disabled="!canEdit"
                title="将全局压力上限填入当前页单独调控的行"
                @click="bulkFill('upper', '压力上限', 'globalUpper', 'MPa')"
              >批量↓</button>
            </span>
          </template>
          <template #default="{ row }">
            <el-input-number
              v-if="row.overridden"
              v-model="row.upper"
              class="ghost-number"
              :class="{ 'is-error': pressureInvalid(row) }"
              :min="0"
              :max="1.6"
              :step="0.01"
              :precision="2"
              :controls="false"
              size="small"
              :disabled="!canEdit"
            />
            <span v-else class="cell-ghost">{{ fmtPressure(savedGlobal('globalUpper')) }}</span>
          </template>
        </el-table-column>

        <el-table-column min-width="132" align="center">
          <template #header>
            <span class="th-batch">
              <span>流量下限<em>(m³/h)</em></span>
              <button
                type="button"
                class="batch-btn"
                :disabled="!canEdit"
                title="将全局流量下限填入当前页单独调控的行"
                @click="bulkFill('flowLower', '流量下限', 'globalFlowLower', 'm³/h')"
              >批量↓</button>
            </span>
          </template>
          <template #default="{ row }">
            <el-input-number
              v-if="row.overridden"
              v-model="row.flowLower"
              class="ghost-number"
              :class="{ 'is-error': flowInvalid(row) }"
              :min="0"
              :max="1000"
              :step="1"
              :controls="false"
              size="small"
              :disabled="!canEdit"
            />
            <span v-else class="cell-ghost">{{ fmtFlow(savedGlobal('globalFlowLower')) }}</span>
          </template>
        </el-table-column>

        <el-table-column min-width="132" align="center">
          <template #header>
            <span class="th-batch">
              <span>流量上限<em>(m³/h)</em></span>
              <button
                type="button"
                class="batch-btn"
                :disabled="!canEdit"
                title="将全局流量上限填入当前页单独调控的行"
                @click="bulkFill('flowUpper', '流量上限', 'globalFlowUpper', 'm³/h')"
              >批量↓</button>
            </span>
          </template>
          <template #default="{ row }">
            <el-input-number
              v-if="row.overridden"
              v-model="row.flowUpper"
              class="ghost-number"
              :class="{ 'is-error': flowInvalid(row) }"
              :min="0"
              :max="1000"
              :step="1"
              :controls="false"
              size="small"
              :disabled="!canEdit"
            />
            <span v-else class="cell-ghost">{{ fmtFlow(savedGlobal('globalFlowUpper')) }}</span>
          </template>
        </el-table-column>

        <el-table-column label="阈值来源" width="100" align="center">
          <template #default="{ row }">
            <span
              class="source-tag"
              :class="row.overridden ? 'source-tag--own' : 'source-tag--global'"
              :title="row.overridden ? '点击恢复沿用全局阈值' : '点击单独调控该管段'"
              @click="toggleSource(row)"
            >
              {{ row.overridden ? '单独调控' : '沿用全局' }}
            </span>
          </template>
        </el-table-column>

        <el-table-column width="150" align="right" fixed="right">
          <template #header>
            <span class="th-action">状态与操作</span>
          </template>
          <template #default="{ row }">
            <div class="cell-actions">
              <el-switch
                :model-value="row.status"
                size="small"
                :disabled="!row.overridden || !canToggleStatus"
                :title="row.overridden ? '启用 / 停用该管段独立阈值' : '沿用全局，启用状态不可单独调整'"
                @change="toggleDeviceStatus(row)"
              />
              <span v-if="row.savedFlash" class="saved-mark">✓ 已保存</span>
              <el-button
                v-else-if="isRowDirty(row) && canEdit"
                link
                type="primary"
                class="save-link"
                :disabled="pressureInvalid(row) || flowInvalid(row)"
                :title="pressureInvalid(row) || flowInvalid(row) ? '下限必须小于上限' : ''"
                @click="applyDevice(row)"
              >保存修改</el-button>
            </div>
          </template>
        </el-table-column>

        <template #empty>
          <el-empty description="设备台账暂无数据" />
        </template>
      </el-table>

      <el-pagination
        v-model:current-page="ledgerQuery.page"
        v-model:page-size="ledgerQuery.size"
        class="ledger-pager"
        layout="total, sizes, prev, pager, next"
        :page-sizes="[10, 20, 50]"
        :total="ledgerTotal"
        @current-change="loadAll"
        @size-change="search"
      />
    </section>
  </div>
</template>

<style scoped lang="scss">
@use '@/styles/variables.scss' as *;

/* 本页按设计稿使用科技蓝，作用域限制在预警配置页，不影响全站主题 */
.pressure-page {
  --el-color-primary: #1677ff;
  --el-color-primary-light-3: #4096ff;
  --el-color-primary-light-5: #69b1ff;
  --el-color-primary-light-7: #91caff;
  --el-color-primary-light-8: #bae0ff;
  --el-color-primary-light-9: #e6f4ff;
  --el-color-primary-dark-2: #0958d9;
  --brand: #1677ff;
  --brand-weak: #e6f4ff;
  --brand-border: #bae0ff;
}

.page-desc {
  margin: 6px 0 0;
  font-size: 13px;
  color: $text-secondary;
}

/* ==================== 模块一：全局统一阈值 ==================== */
.global-module {
  padding: 0;
  margin-bottom: 16px;
  overflow: hidden;
}

.global-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  padding: 13px 18px;
  cursor: pointer;
  user-select: none;
  font-size: 13px;
  color: $text-secondary;
  transition: background 0.15s;

  &:hover {
    background: rgba(22, 119, 255, 0.03);
  }

  &:focus-visible {
    outline: 2px solid rgba(22, 119, 255, 0.35);
    outline-offset: -2px;
  }

  &__gear {
    font-size: 15px;
    line-height: 1;
    color: var(--brand);
  }

  &__label {
    font-weight: 600;
    color: $text-primary;
  }

  &__sep {
    margin-left: -4px;
    color: $text-tertiary;
  }

  &__item {
    white-space: nowrap;

    b {
      font-weight: 600;
      color: $text-primary;
      font-variant-numeric: tabular-nums;
    }
  }

  &__divider {
    color: $border-strong;
  }

  &__dirty {
    display: inline-flex;
    align-items: center;
    gap: 5px;
    margin-left: 4px;
    padding: 1px 8px;
    border-radius: 10px;
    font-size: 12px;
    color: #ad6800;
    background: #fffbe6;
    border: 1px solid #ffe58f;

    i {
      width: 6px;
      height: 6px;
      border-radius: 50%;
      background: #faad14;
    }
  }

  &__toggle {
    display: inline-flex;
    align-items: center;
    gap: 4px;
    margin-left: auto;
    padding-left: 10px;
    font-size: 12px;
    font-weight: 500;
    color: var(--brand);
    white-space: nowrap;
  }

  &__chevron {
    display: inline-block;
    font-size: 14px;
    line-height: 1;
    transition: transform 0.2s;

    &.is-up {
      transform: rotate(180deg);
    }
  }
}

.global-body {
  padding: 4px 18px 16px;
  border-top: 1px solid $border-color;
}

.warn-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 16px;
  padding-top: 14px;

  @media (max-width: 900px) {
    grid-template-columns: minmax(0, 1fr);
  }
}

.warn-card {
  min-width: 0;
  padding: 14px 16px 16px;
  border: 1px solid $border-color;
  border-radius: $card-radius-sm;
  background: $bg-panel;
}

.warn-card__head {
  display: flex;
  align-items: baseline;
  gap: 10px;
  margin-bottom: 14px;

  h4 {
    margin: 0;
    font-size: 14px;
    font-weight: 600;
    color: $text-primary;
  }

  span {
    font-size: 12px;
    color: $text-tertiary;
  }
}

.slider-wrap {
  padding: 0 6px;
}

.slider-bubbles {
  position: relative;
  height: 22px;
  margin: 0 6px;
}

.slider-bubble {
  position: absolute;
  bottom: 2px;
  transform: translateX(-50%);
  padding: 0 7px;
  border-radius: 10px;
  font-size: 11px;
  line-height: 17px;
  white-space: nowrap;
  color: var(--brand);
  background: var(--brand-weak);
  border: 1px solid var(--brand-border);
  font-variant-numeric: tabular-nums;
}

.slider-wrap .el-slider {
  margin-bottom: 22px;
}

.range-inputs {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 14px;

  label {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    font-size: 12px;
    color: $text-secondary;
  }

  .el-input-number {
    width: 92px;
  }

  &__dash {
    color: $text-tertiary;
  }

  &__unit {
    font-size: 12px;
    color: $text-tertiary;
  }
}

.tolerance-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;

  > label {
    font-size: 12px;
    color: $text-secondary;
  }

  &__hint {
    font-size: 12px;
    color: $text-tertiary;
  }
}

/* 波动容忍：- 输入框(+) + 单位内嵌 */
.stepper {
  display: inline-flex;
  align-items: stretch;
  height: 32px;
  border: 1px solid $border-strong;
  border-radius: 6px;
  overflow: hidden;

  &__btn {
    width: 30px;
    border: 0;
    padding: 0;
    font-size: 15px;
    line-height: 1;
    color: $text-secondary;
    background: $bg-panel-2;
    cursor: pointer;
    transition: background 0.15s, color 0.15s;

    &:hover:not(:disabled) {
      color: var(--brand);
      background: var(--brand-weak);
    }

    &:disabled {
      cursor: not-allowed;
      opacity: 0.5;
    }
  }

  &__field {
    position: relative;
    width: 116px;
    border-left: 1px solid $border-color;
    border-right: 1px solid $border-color;

    &--wide {
      width: 130px;
    }

    :deep(.el-input__wrapper) {
      box-shadow: none;
      background: transparent;
      padding: 0 42px 0 4px;
    }

    :deep(.el-input__inner) {
      text-align: center;
      font-variant-numeric: tabular-nums;
    }
  }

  &__unit {
    position: absolute;
    right: 9px;
    top: 50%;
    transform: translateY(-50%);
    font-size: 11px;
    color: $text-tertiary;
    pointer-events: none;
  }
}

.global-footer {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 10px;
  margin-top: 16px;

  &__hint {
    margin-right: auto;
    font-size: 12px;
    color: $text-tertiary;
  }

  &__save:not(.is-dirty) {
    opacity: 0.55;
  }

  &__save.is-dirty {
    box-shadow: 0 4px 12px rgba(22, 119, 255, 0.28);
  }
}

/* ==================== 模块二：管段逐段调控 ==================== */
.table-card {
  min-width: 0;
  padding: 16px 20px 18px;
}

.ledger-head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
  margin-bottom: 14px;

  &__title {
    display: flex;
    align-items: center;
    gap: 10px;
    min-width: 0;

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
        background: var(--brand);
      }
    }
  }

  &__tools {
    display: flex;
    align-items: center;
    gap: 8px;
    margin-left: auto;
  }
}

.ledger-count {
  padding: 2px 8px;
  border-radius: 10px;
  font-size: 12px;
  color: $text-secondary;
  background: var(--wn-bg-inset);
  white-space: nowrap;
}

.ledger-search {
  width: 220px;
}

.btn-reset-all {
  --el-button-text-color: #d4380d;
  --el-button-border-color: #ffbb96;
  --el-button-bg-color: #fff;
  --el-button-hover-text-color: #d4380d;
  --el-button-hover-border-color: #fa8c16;
  --el-button-hover-bg-color: #fff7e6;
  --el-button-disabled-text-color: #ffbb96;
  --el-button-disabled-border-color: #ffe0cc;
  --el-button-disabled-bg-color: #fff;
}

.ledger-table {
  width: 100%;
}

/* 单级表头里的批量填充入口 */
.th-batch {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  line-height: 1.2;

  em {
    margin-left: 2px;
    font-style: normal;
    font-weight: 400;
    font-size: 11px;
    color: $text-tertiary;
  }
}

.batch-btn {
  padding: 0 4px;
  border: 0;
  border-radius: 4px;
  font-size: 10px;
  line-height: 16px;
  color: var(--brand);
  background: transparent;
  cursor: pointer;
  white-space: nowrap;

  &:hover:not(:disabled) {
    background: var(--brand-weak);
  }

  &:disabled {
    color: $text-tertiary;
    cursor: not-allowed;
  }
}

.cell-pipe {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;

  &__bh {
    font-size: 13px;
    font-weight: 600;
    color: $text-primary;
    font-variant-numeric: tabular-nums;
  }

  &__road {
    font-size: 12px;
    color: $text-secondary;
    overflow: hidden;
    text-overflow: ellipsis;
    white-space: nowrap;
  }
}

/* 沿用全局的灰显数值：与输入框同尺寸，但不可编辑 */
.cell-ghost {
  display: inline-block;
  width: 100%;
  padding: 1px 6px;
  border-radius: 6px;
  font-size: 13px;
  line-height: 24px;
  text-align: center;
  color: $text-tertiary;
  background: $bg-panel-2;
  font-variant-numeric: tabular-nums;
}

/* 默认无边框文本，悬停 / 聚焦出现浅蓝描边 */
.ghost-number {
  width: 100%;

  :deep(.el-input__wrapper) {
    padding: 0 6px;
    background: transparent;
    box-shadow: none;
    border-radius: 6px;
    transition: box-shadow 0.15s, background 0.15s;
  }

  :deep(.el-input__inner) {
    text-align: center;
    font-variant-numeric: tabular-nums;
  }

  &:hover :deep(.el-input__wrapper) {
    background: #fff;
    box-shadow: inset 0 0 0 1px var(--brand-border);
  }

  :deep(.el-input__wrapper.is-focus) {
    background: #fff;
    box-shadow: inset 0 0 0 1px var(--brand);
  }

  :deep(.el-input.is-disabled .el-input__wrapper) {
    background: transparent;
    box-shadow: none;
  }

  &.is-error :deep(.el-input__wrapper) {
    background: #fff2f0;
    box-shadow: inset 0 0 0 1px #ff4d4f;
  }

  &.is-error :deep(.el-input__inner) {
    color: #cf1322;
  }
}

/* 阈值来源标签 */
.source-tag {
  display: inline-block;
  padding: 1px 8px;
  border-radius: 10px;
  font-size: 12px;
  line-height: 18px;
  cursor: pointer;
  user-select: none;
  border: 1px solid transparent;
  transition: filter 0.15s;

  &:hover {
    filter: brightness(0.97);
  }

  &--own {
    color: #d46b08;
    background: #fff7e6;
    border-color: #ffd591;
  }

  &--global {
    color: #8c8c8c;
    background: #f5f5f5;
    border-color: #e8e8e8;
  }
}

.cell-actions {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 10px;
  min-height: 24px;
}

.save-link {
  padding: 0;
  font-size: 12px;
}

.saved-mark {
  font-size: 12px;
  font-weight: 500;
  white-space: nowrap;
  color: $success;
}

.ledger-pager {
  justify-content: flex-end;
  margin-top: 14px;
}
</style>