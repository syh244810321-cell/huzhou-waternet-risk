<script setup lang="ts">
import { ref, computed, onMounted, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Search } from '@element-plus/icons-vue'
import { useAuthStore } from '@/stores/auth'
import { fetchRoleList, fetchRolePermissionIds, assignRolePermissions, fetchPermissionTree } from '@/api/role'
import type { RoleResponse } from '@/api/role'
import type { PermissionTreeNode } from '@/types/auth'

/**
 * 角色权限 —— 左角色栏 + 右「模块卡片 · 分栏矩阵」。
 *
 * 权限树本身是一棵扁平大列表（API 权限 parentId 全为空），
 * 这里不再直接渲染原生 el-tree，而是按 code 前缀把权限点聚合成模块：
 *   menu:user / btn:user:* / api:user:*  →  「用户管理」卡片
 * 卡片内左侧是菜单（查看权，复选框），右侧是按钮/接口/数据（操作权，彩色标签）。
 */
const TYPE_MENU = 1
const TYPE_BUTTON = 2
const TYPE_API = 3
const TYPE_DATA = 4

const auth = useAuthStore()
const canAssign = computed(() => auth.hasPerm('api:role:assign-perm'))

const roles = ref<RoleResponse[]>([])
const roleCounts = ref<Record<number, number>>({})
const permTree = ref<PermissionTreeNode[]>([])
const selectedRoleId = ref<number | null>(null)
/** 服务端已保存的权限，用于计算「已修改 N 项」 */
const savedIds = ref<Set<number>>(new Set())
/** 当前编辑中的权限草稿 */
const draftIds = ref<Set<number>>(new Set())
const loading = ref(false)
const saving = ref(false)

const roleKeyword = ref('')
const permKeyword = ref('')
const collapsedKeys = ref<Set<string>>(new Set())
const openApiKeys = ref<Set<string>>(new Set())

/* ------------------------------------------------------------------ */
/* 模块聚合                                                            */
/* ------------------------------------------------------------------ */

interface PermModule {
  key: string
  name: string
  order: number
  menus: PermissionTreeNode[]
  buttons: PermissionTreeNode[]
  apis: PermissionTreeNode[]
  data: PermissionTreeNode[]
  ids: number[]
}

const MODULE_META: Record<string, { name: string; order: number }> = {
  dashboard: { name: '系统首页', order: 10 },
  device: { name: '设备台账', order: 20 },
  dma: { name: '漏损统计分析', order: 30 },
  pressure: { name: '压力调度配置', order: 40 },
  order: { name: '抢修工单', order: 50 },
  gis: { name: '管网GIS', order: 60 },
  risk: { name: '管网风险评估', order: 65 },
  iot: { name: '实时数据服务', order: 70 },
  zmq: { name: '消息推送', order: 80 },
  emergency: { name: '应急演练', order: 90 },
  user: { name: '用户管理', order: 100 },
  role: { name: '角色权限', order: 110 },
  perm: { name: '权限维护', order: 120 },
  'login-log': { name: '登录日志', order: 130 },
  'role-change-log': { name: '角色变更日志', order: 140 },
  other: { name: '其他权限', order: 999 },
}

/** 菜单 code 与业务模块 code 不同名时的别名 */
const MODULE_ALIAS: Record<string, string> = {
  'dma-stat': 'dma',
  'pressure-config': 'pressure',
  'repair-order': 'order',
}

function moduleKeyOf(node: PermissionTreeNode) {
  const raw = (node.code || '').split(':')[1] ?? 'other'
  return MODULE_ALIAS[raw] ?? raw
}

const modules = computed<PermModule[]>(() => {
  const map = new Map<string, PermModule>()

  const walk = (nodes: PermissionTreeNode[]) => {
    for (const node of nodes) {
      const key = moduleKeyOf(node)
      let mod = map.get(key)
      if (!mod) {
        const meta = MODULE_META[key]
        mod = {
          key,
          name: meta?.name ?? node.name,
          order: meta?.order ?? 500,
          menus: [],
          buttons: [],
          apis: [],
          data: [],
          ids: [],
        }
        map.set(key, mod)
      }
      if (node.type === TYPE_MENU) mod.menus.push(node)
      else if (node.type === TYPE_BUTTON) mod.buttons.push(node)
      else if (node.type === TYPE_API) mod.apis.push(node)
      else if (node.type === TYPE_DATA) mod.data.push(node)
      mod.ids.push(node.id)
      if (node.children?.length) walk(node.children)
    }
  }

  walk(permTree.value)
  return [...map.values()].sort((a, b) => a.order - b.order || a.name.localeCompare(b.name))
})

const totalPermCount = computed(() => modules.value.reduce((sum, m) => sum + m.ids.length, 0))
const selectedCount = computed(() => draftIds.value.size)

/** 草稿与已保存的差集（多选 + 漏选都算改动） */
const dirtyCount = computed(() => {
  let diff = 0
  for (const id of draftIds.value) if (!savedIds.value.has(id)) diff++
  for (const id of savedIds.value) if (!draftIds.value.has(id)) diff++
  return diff
})

/** 按权限类型统计概览（占比条用） */
const overview = computed(() => {
  const menus = modules.value.flatMap((m) => m.menus)
  const buttons = modules.value.flatMap((m) => m.buttons)
  const services = modules.value.flatMap((m) => [...m.apis, ...m.data])
  const pick = (list: PermissionTreeNode[]) => {
    const on = list.filter((p) => draftIds.value.has(p.id)).length
    return { total: list.length, on, percent: list.length ? Math.round((on / list.length) * 100) : 0 }
  }
  return {
    menus: pick(menus),
    buttons: pick(buttons),
    services: pick(services),
    overall: {
      total: totalPermCount.value,
      on: selectedCount.value,
      percent: totalPermCount.value ? Math.round((selectedCount.value / totalPermCount.value) * 100) : 0,
    },
  }
})

/* ------------------------------------------------------------------ */
/* 搜索过滤                                                            */
/* ------------------------------------------------------------------ */

const filteredRoles = computed(() => {
  const kw = roleKeyword.value.trim().toLowerCase()
  if (!kw) return roles.value
  return roles.value.filter(
    (r) =>
      r.roleName.toLowerCase().includes(kw) || (r.roleRemark ?? '').toLowerCase().includes(kw),
  )
})

const filteredModules = computed<PermModule[]>(() => {
  const kw = permKeyword.value.trim().toLowerCase()
  if (!kw) return modules.value

  return modules.value
    .map((mod) => {
      const hit = (p: PermissionTreeNode) =>
        p.name.toLowerCase().includes(kw) || p.code.toLowerCase().includes(kw)
      const menus = mod.menus.filter(hit)
      const buttons = mod.buttons.filter(hit)
      const apis = mod.apis.filter(hit)
      const data = mod.data.filter(hit)
      return {
        ...mod,
        menus,
        buttons,
        apis,
        data,
        ids: [...menus, ...buttons, ...apis, ...data].map((p) => p.id),
      }
    })
    .filter(
      (mod) =>
        mod.name.toLowerCase().includes(kw) ||
        mod.menus.length ||
        mod.buttons.length ||
        mod.apis.length ||
        mod.data.length,
    )
})

const selectedRole = computed(
  () => roles.value.find((r) => r.roleId === selectedRoleId.value) ?? null,
)
const selectedRolePermCount = computed(() =>
  selectedRoleId.value === null ? 0 : (roleCounts.value[selectedRoleId.value] ?? 0),
)

/* ------------------------------------------------------------------ */
/* 交互                                                                */
/* ------------------------------------------------------------------ */

function has(id: number) {
  return draftIds.value.has(id)
}

function selectedIn(ids: number[]) {
  let on = 0
  for (const id of ids) if (draftIds.value.has(id)) on++
  return on
}

function checkState(ids: number[]): 'on' | 'part' | 'off' {
  if (!ids.length) return 'off'
  const on = selectedIn(ids)
  if (on === 0) return 'off'
  return on === ids.length ? 'on' : 'part'
}

function applyDraft(mutate: (next: Set<number>) => void) {
  if (!canAssign.value) return
  const next = new Set(draftIds.value)
  mutate(next)
  draftIds.value = next
}

function togglePerm(id: number) {
  applyDraft((next) => {
    if (next.has(id)) next.delete(id)
    else next.add(id)
  })
}

function toggleModule(mod: PermModule) {
  const state = checkState(mod.ids)
  applyDraft((next) => {
    if (state === 'on') mod.ids.forEach((id) => next.delete(id))
    else mod.ids.forEach((id) => next.add(id))
  })
}

function resetDraft() {
  draftIds.value = new Set(savedIds.value)
}

function isCollapsed(key: string) {
  return collapsedKeys.value.has(key)
}

function toggleCollapse(key: string) {
  const next = new Set(collapsedKeys.value)
  if (next.has(key)) next.delete(key)
  else next.add(key)
  collapsedKeys.value = next
}

const allCollapsed = computed(
  () =>
    filteredModules.value.length > 0 &&
    filteredModules.value.every((m) => collapsedKeys.value.has(m.key)),
)

function toggleAllCollapse() {
  collapsedKeys.value = allCollapsed.value
    ? new Set()
    : new Set(filteredModules.value.map((m) => m.key))
}

function isApiOpen(key: string) {
  return openApiKeys.value.has(key)
}

function toggleApi(key: string) {
  const next = new Set(openApiKeys.value)
  if (next.has(key)) next.delete(key)
  else next.add(key)
  openApiKeys.value = next
}

/** 操作标签的语义色：新增绿 / 删除红 / 编辑蓝 / 其余中性 */
function actionKind(code: string) {
  const action = code.split(':').pop() ?? ''
  if (/(create|add|upload|reload|simulate)/.test(action)) return 'add'
  if (/(delete|remove)/.test(action)) return 'del'
  if (/(edit|update|assign|reset|config|status)/.test(action)) return 'edit'
  return 'plain'
}

function percentOf(ids: number[]) {
  if (!ids.length) return 0
  return Math.round((selectedIn(ids) / ids.length) * 100)
}

/* ------------------------------------------------------------------ */
/* 数据加载                                                            */
/* ------------------------------------------------------------------ */

async function loadRoleCounts() {
  const pairs = await Promise.all(
    roles.value.map(async (r) => {
      try {
        const ids = await fetchRolePermissionIds(r.roleId)
        return { id: r.roleId, count: ids.length }
      } catch {
        return { id: r.roleId, count: 0 }
      }
    }),
  )
  const next: Record<number, number> = {}
  for (const pair of pairs) next[pair.id] = pair.count
  roleCounts.value = next
}

async function loadRoles() {
  roles.value = await fetchRoleList()
  if (roles.value.length && selectedRoleId.value === null) {
    selectedRoleId.value = roles.value[0].roleId
    await loadRolePerms()
  }
  void loadRoleCounts()
}

async function loadPermTree() {
  permTree.value = await fetchPermissionTree()
}

async function loadRolePerms() {
  if (selectedRoleId.value === null) return
  loading.value = true
  try {
    const ids = await fetchRolePermissionIds(selectedRoleId.value)
    savedIds.value = new Set(ids)
    draftIds.value = new Set(ids)
    roleCounts.value = { ...roleCounts.value, [selectedRoleId.value]: ids.length }
  } finally {
    loading.value = false
  }
}

async function selectRole(roleId: number) {
  if (roleId === selectedRoleId.value) return
  if (dirtyCount.value) {
    try {
      await ElMessageBox.confirm(
        `当前角色有 ${dirtyCount.value} 项权限改动尚未保存，切换后将丢弃。`,
        '未保存的修改',
        { type: 'warning', confirmButtonText: '丢弃并切换', cancelButtonText: '继续编辑' },
      )
    } catch {
      return
    }
  }
  selectedRoleId.value = roleId
  permKeyword.value = ''
  collapsedKeys.value = new Set()
  openApiKeys.value = new Set()
  await loadRolePerms()
}

async function savePermissions() {
  if (selectedRoleId.value === null || !dirtyCount.value) return
  const ids = [...draftIds.value]
  saving.value = true
  try {
    await assignRolePermissions(selectedRoleId.value, ids)
    savedIds.value = new Set(ids)
    roleCounts.value = { ...roleCounts.value, [selectedRoleId.value]: ids.length }
    ElMessage.success('权限已保存')
  } finally {
    saving.value = false
  }
}

watch(permKeyword, (keyword) => {
  if (keyword.trim()) {
    // 搜索时自动展开命中的卡片与接口区，避免搜到了却看不见
    collapsedKeys.value = new Set()
    openApiKeys.value = new Set(modules.value.map((m) => m.key))
  } else {
    openApiKeys.value = new Set()
  }
})

onMounted(async () => {
  await loadPermTree()
  await loadRoles()
})
</script>

<template>
  <div class="page-container">
    <div class="page-header">
      <div>
        <h2>角色权限</h2>
        <p class="page-desc">按模块为角色配置菜单查看权与操作权限，保存后需重新登录生效</p>
      </div>
    </div>

    <div class="role-duo">
      <!-- 左：角色列表 -->
      <aside class="page-card role-list">
        <div class="role-list__head">
          <span>全部角色</span>
          <span class="role-list__num">{{ roles.length }}</span>
        </div>

        <el-input
          v-model="roleKeyword"
          size="small"
          placeholder="搜索角色"
          clearable
          :prefix-icon="Search"
          class="role-list__search"
        />

        <div class="role-list__items">
          <button
            v-for="r in filteredRoles"
            :key="r.roleId"
            class="role-item"
            :class="{ 'role-item--active': r.roleId === selectedRoleId }"
            @click="selectRole(r.roleId)"
          >
            <span class="role-item__avatar">{{ r.roleName.charAt(0) }}</span>
            <span class="role-item__body">
              <strong>{{ r.roleName }}</strong>
              <em>{{ roleCounts[r.roleId] ?? 0 }} 项权限</em>
            </span>
          </button>
          <p v-if="!filteredRoles.length" class="role-list__empty">未找到匹配角色</p>
        </div>
      </aside>

      <!-- 右：权限矩阵 -->
      <section class="perm-panel">
        <div class="page-card perm-head">
          <div class="perm-head__info">
            <h3>{{ selectedRole?.roleName ?? '请选择角色' }}</h3>
            <p class="perm-head__meta">
              已选中 <b>{{ selectedCount }}</b> 项权限 / 共 {{ totalPermCount }} 项
              <span v-if="selectedRole?.roleRemark">· {{ selectedRole.roleRemark }}</span>
            </p>
          </div>

          <div class="perm-head__tools">
            <el-input
              v-model="permKeyword"
              placeholder="搜索权限名称"
              clearable
              :prefix-icon="Search"
              class="perm-search"
            />
            <el-button text @click="toggleAllCollapse">
              {{ allCollapsed ? '展开全部' : '折叠全部' }}
            </el-button>
            <el-button :disabled="!dirtyCount" @click="resetDraft">重置</el-button>
          </div>
        </div>

        <!-- 权限概览 -->
        <div class="page-card perm-overview">
          <div class="ov-item">
            <div class="ov-item__label">
              菜单查看权 <b>{{ overview.menus.on }}/{{ overview.menus.total }}</b>
            </div>
            <div class="ov-bar">
              <span class="ov-bar__fill" :style="{ width: `${overview.menus.percent}%` }" />
            </div>
          </div>
          <div class="ov-item">
            <div class="ov-item__label">
              操作按钮权 <b>{{ overview.buttons.on }}/{{ overview.buttons.total }}</b>
            </div>
            <div class="ov-bar">
              <span class="ov-bar__fill ov-bar__fill--amber" :style="{ width: `${overview.buttons.percent}%` }" />
            </div>
          </div>
          <div class="ov-item">
            <div class="ov-item__label">
              接口 / 数据权 <b>{{ overview.services.on }}/{{ overview.services.total }}</b>
            </div>
            <div class="ov-bar">
              <span class="ov-bar__fill ov-bar__fill--teal" :style="{ width: `${overview.services.percent}%` }" />
            </div>
          </div>
          <div class="ov-item ov-item--total">
            <span class="ov-item__percent">{{ overview.overall.percent }}%</span>
            <span class="ov-item__desc">权限覆盖率</span>
          </div>
        </div>

        <!-- 模块卡片网格 -->
        <div v-loading="loading" class="perm-cards">
          <article v-for="mod in filteredModules" :key="mod.key" class="perm-card">
            <header class="perm-card__head">
              <div class="perm-card__title">
                <span class="perm-card__dot" />
                <h4>{{ mod.name }}</h4>
                <span class="perm-card__count">{{ selectedIn(mod.ids) }}/{{ mod.ids.length }}</span>
              </div>
              <div class="perm-card__tools">
                <span class="perm-card__state">
                  {{ checkState(mod.ids) === 'on' ? '已全选' : checkState(mod.ids) === 'part' ? '部分' : '未选' }}
                </span>
                <button
                  type="button"
                  class="pcheck pcheck--lg"
                  :class="{
                    'is-on': checkState(mod.ids) === 'on',
                    'is-part': checkState(mod.ids) === 'part',
                  }"
                  :disabled="!canAssign"
                  @click="toggleModule(mod)"
                >
                  <svg v-if="checkState(mod.ids) === 'on'" viewBox="0 0 24 24" class="pcheck__icon">
                    <path d="M5 12.5l4.5 4.5L19 7" />
                  </svg>
                  <span v-else-if="checkState(mod.ids) === 'part'" class="pcheck__dash" />
                </button>
                <button type="button" class="collapse-btn" @click="toggleCollapse(mod.key)">
                  <svg
                    viewBox="0 0 24 24"
                    :class="{ 'is-open': !isCollapsed(mod.key) }"
                    class="collapse-btn__icon"
                  >
                    <path d="M9 6l6 6-6 6" />
                  </svg>
                </button>
              </div>
            </header>

            <div v-show="!isCollapsed(mod.key)" class="perm-card__body">
              <!-- 菜单 / 页面 -->
              <div class="perm-col perm-col--menu">
                <div class="perm-col__head">菜单 / 页面</div>
                <button
                  v-for="p in mod.menus"
                  :key="p.id"
                  type="button"
                  class="perm-row"
                  :disabled="!canAssign"
                  @click="togglePerm(p.id)"
                >
                  <span class="pcheck" :class="{ 'is-on': has(p.id) }">
                    <svg v-if="has(p.id)" viewBox="0 0 24 24" class="pcheck__icon">
                      <path d="M5 12.5l4.5 4.5L19 7" />
                    </svg>
                  </span>
                  <span class="perm-row__name">{{ p.name }}</span>
                  <span class="perm-row__code">{{ p.routePath || p.code }}</span>
                </button>
                <p v-if="!mod.menus.length" class="perm-col__empty">无菜单节点</p>
              </div>

              <!-- 操作权限 -->
              <div class="perm-col">
                <div class="perm-col__head">操作权限</div>
                <div v-if="mod.buttons.length" class="perm-tags">
                  <button
                    v-for="p in mod.buttons"
                    :key="p.id"
                    type="button"
                    class="ptag"
                    :class="[`ptag--${actionKind(p.code)}`, { 'is-on': has(p.id) }]"
                    :disabled="!canAssign"
                    @click="togglePerm(p.id)"
                  >
                    {{ p.name }}
                  </button>
                </div>
                <p v-else class="perm-col__empty">无按钮权限</p>

                <div v-if="mod.apis.length || mod.data.length" class="perm-api">
                  <button type="button" class="perm-api__toggle" @click="toggleApi(mod.key)">
                    <span class="perm-api__label">
                      接口 / 数据权限
                      <b>{{ selectedIn([...mod.apis, ...mod.data].map((p) => p.id)) }}/{{ mod.apis.length + mod.data.length }}</b>
                    </span>
                    <span class="perm-api__bar">
                      <span
                        class="perm-api__bar-fill"
                        :style="{ width: `${percentOf([...mod.apis, ...mod.data].map((p) => p.id))}%` }"
                      />
                    </span>
                    <svg
                      viewBox="0 0 24 24"
                      class="perm-api__chevron"
                      :class="{ 'is-open': isApiOpen(mod.key) }"
                    >
                      <path d="M6 9l6 6 6-6" />
                    </svg>
                  </button>

                  <div v-show="isApiOpen(mod.key)" class="perm-api__list">
                    <button
                      v-for="p in mod.apis"
                      :key="p.id"
                      type="button"
                      class="ptag ptag--api"
                      :class="{ 'is-on': has(p.id) }"
                      :disabled="!canAssign"
                      @click="togglePerm(p.id)"
                    >
                      {{ p.name }}
                    </button>
                    <button
                      v-for="p in mod.data"
                      :key="p.id"
                      type="button"
                      class="ptag ptag--data"
                      :class="{ 'is-on': has(p.id) }"
                      :disabled="!canAssign"
                      @click="togglePerm(p.id)"
                    >
                      {{ p.name }}
                    </button>
                  </div>
                </div>
              </div>
            </div>
          </article>

          <p v-if="!loading && !filteredModules.length" class="perm-empty">
            没有匹配「{{ permKeyword }}」的权限点
          </p>
        </div>

        <!-- 吸底保存条 -->
        <div v-if="canAssign" class="save-bar">
          <div class="save-bar__text">
            <template v-if="dirtyCount">
              已修改 <b>{{ dirtyCount }}</b> 项权限
              <span class="save-bar__sub">当前角色共 {{ selectedCount }} 项</span>
            </template>
            <template v-else>
              权限已与当前角色同步
              <span class="save-bar__sub">共 {{ selectedRolePermCount }} 项</span>
            </template>
          </div>
          <div class="save-bar__actions">
            <el-button :disabled="!dirtyCount" @click="resetDraft">放弃修改</el-button>
            <el-button
              type="primary"
              :loading="saving"
              :disabled="!dirtyCount || selectedRoleId === null"
              @click="savePermissions"
            >
              保存修改
            </el-button>
          </div>
        </div>
      </section>
    </div>
  </div>
</template>

<style scoped lang="scss">
@use '@/styles/variables.scss' as *;

.role-duo {
  display: grid;
  grid-template-columns: 264px minmax(0, 1fr);
  gap: 16px;
  align-items: start;
}

@media (max-width: 1080px) {
  .role-duo {
    grid-template-columns: minmax(0, 1fr);
  }
}

/* ---------- 左：角色栏 ---------- */
.role-list {
  padding: 14px;
  box-shadow: 0 1px 2px rgba(15, 23, 42, 0.04), 0 6px 16px rgba(15, 23, 42, 0.05);
  position: sticky;
  top: 12px;

  &__head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    padding: 0 4px 10px;
    font-size: 13px;
    font-weight: 600;
    color: $text-primary;
  }

  &__num {
    font-size: 12px;
    font-weight: 500;
    color: $text-tertiary;
    background: $bg-panel-2;
    border-radius: 10px;
    padding: 1px 8px;
  }

  &__search {
    margin-bottom: 10px;
  }

  &__items {
    display: flex;
    flex-direction: column;
    gap: 6px;
  }

  &__empty {
    margin: 14px 0;
    text-align: center;
    font-size: 12px;
    color: $text-tertiary;
  }
}

.role-item {
  position: relative;
  display: flex;
  align-items: center;
  gap: 10px;
  width: 100%;
  padding: 9px 10px 9px 14px;
  border: 1px solid transparent;
  border-radius: 8px;
  background: transparent;
  cursor: pointer;
  text-align: left;
  font: inherit;
  transition: background 0.15s, border-color 0.15s;

  &::before {
    content: '';
    position: absolute;
    left: 0;
    top: 50%;
    width: 3px;
    height: 0;
    border-radius: 0 3px 3px 0;
    background: $primary-color;
    transform: translateY(-50%);
    transition: height 0.15s;
  }

  &:hover {
    background: $bg-panel-2;
  }

  &--active {
    background: $primary-bg;
    border-color: $primary-border;

    &::before {
      height: 22px;
    }

    .role-item__avatar {
      box-shadow: 0 2px 6px rgba(24, 95, 165, 0.28);
    }
  }

  &__avatar {
    flex: 0 0 auto;
    width: 30px;
    height: 30px;
    border-radius: 8px;
    display: flex;
    align-items: center;
    justify-content: center;
    font-size: 13px;
    font-weight: 600;
    color: #fff;
    background: linear-gradient(145deg, $primary-hover, $primary-color);
  }

  &__body {
    display: flex;
    flex-direction: column;
    gap: 2px;
    min-width: 0;

    strong {
      font-size: 13px;
      font-weight: 600;
      color: $text-primary;
    }

    em {
      font-size: 11px;
      font-style: normal;
      color: $text-tertiary;
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
    }
  }
}

/* ---------- 右：权限区 ---------- */
.perm-panel {
  display: flex;
  flex-direction: column;
  gap: 12px;
  min-width: 0;
}

.perm-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
  padding: 16px 20px;

  &__info h3 {
    margin: 0 0 4px;
    font-size: 16px;
    font-weight: 600;
    color: $text-primary;
  }

  &__meta {
    margin: 0;
    font-size: 12px;
    color: $text-tertiary;

    b {
      color: $primary-color;
      font-weight: 600;
      padding: 0 2px;
    }
  }

  &__tools {
    display: flex;
    align-items: center;
    gap: 8px;
    margin-left: auto;
  }
}

.perm-search {
  width: 200px;
}

/* 概览条 */
.perm-overview {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr)) 118px;
  gap: 18px;
  align-items: center;
  padding: 14px 20px;
}

@media (max-width: 860px) {
  .perm-overview {
    grid-template-columns: minmax(0, 1fr);
    gap: 12px;
  }
}

.ov-item {
  min-width: 0;

  &__label {
    display: flex;
    align-items: baseline;
    justify-content: space-between;
    gap: 8px;
    font-size: 12px;
    color: $text-secondary;
    margin-bottom: 6px;

    b {
      font-family: 'Cascadia Mono', Consolas, monospace;
      font-size: 12px;
      color: $text-primary;
      font-weight: 600;
    }
  }

  &--total {
    display: flex;
    flex-direction: column;
    align-items: flex-end;
    padding-left: 18px;
    border-left: 1px dashed $border-color;
  }

  &__percent {
    font-size: 22px;
    font-weight: 600;
    color: $primary-color;
    line-height: 1.1;
  }

  &__desc {
    font-size: 11px;
    color: $text-tertiary;
    margin-top: 2px;
  }
}

.ov-bar {
  height: 6px;
  border-radius: 3px;
  background: #eef2f7;
  overflow: hidden;

  &__fill {
    display: block;
    height: 100%;
    border-radius: 3px;
    background: linear-gradient(90deg, $primary-hover, $primary-color);
    transition: width 0.25s ease;

    &--amber {
      background: linear-gradient(90deg, #f0b45c, #d97706);
    }

    &--teal {
      background: linear-gradient(90deg, #47b39c, #0f6e56);
    }
  }
}

/* 模块卡片网格 */
.perm-cards {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(430px, 1fr));
  gap: 12px;
  min-height: 120px;
}

@media (max-width: 760px) {
  .perm-cards {
    grid-template-columns: minmax(0, 1fr);
  }
}

.perm-card {
  background: $bg-panel;
  border: 1px solid $border-color;
  border-radius: $card-radius;
  box-shadow: 0 1px 2px rgba(15, 23, 42, 0.04);
  overflow: hidden;
  transition: box-shadow 0.15s, border-color 0.15s;

  &:hover {
    border-color: $primary-border;
    box-shadow: 0 2px 4px rgba(15, 23, 42, 0.05), 0 8px 20px rgba(15, 23, 42, 0.06);
  }

  &__head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 10px;
    padding: 11px 14px;
    background: linear-gradient(180deg, #fbfcfe, #fff);
    border-bottom: 1px solid #eef2f7;
  }

  &__title {
    display: flex;
    align-items: center;
    gap: 8px;
    min-width: 0;

    h4 {
      margin: 0;
      font-size: 13px;
      font-weight: 600;
      color: $text-primary;
      white-space: nowrap;
    }
  }

  &__dot {
    flex: 0 0 auto;
    width: 6px;
    height: 6px;
    border-radius: 50%;
    background: $primary-color;
    box-shadow: 0 0 0 3px rgba(24, 95, 165, 0.1);
  }

  &__count {
    font-family: 'Cascadia Mono', Consolas, monospace;
    font-size: 11px;
    color: $text-tertiary;
    background: $bg-panel-2;
    border-radius: 9px;
    padding: 1px 7px;
  }

  &__tools {
    display: flex;
    align-items: center;
    gap: 8px;
  }

  &__state {
    font-size: 11px;
    color: $text-tertiary;
  }

  &__body {
    display: grid;
    grid-template-columns: minmax(0, 0.9fr) minmax(0, 1.1fr);
  }
}

@media (max-width: 560px) {
  .perm-card__body {
    grid-template-columns: minmax(0, 1fr);
  }
}

.perm-col {
  padding: 10px 14px 14px;
  min-width: 0;

  &--menu {
    border-right: 1px dashed #eef2f7;
    background: #fcfdfe;
  }

  &__head {
    font-size: 11px;
    font-weight: 600;
    letter-spacing: 0.4px;
    color: $text-tertiary;
    padding-bottom: 8px;
    margin-bottom: 6px;
    border-bottom: 1px solid #f1f5f9;
  }

  &__empty {
    margin: 6px 0;
    font-size: 12px;
    color: #cbd5e1;
  }
}

/* 自定义复选框 */
.pcheck {
  flex: 0 0 auto;
  width: 16px;
  height: 16px;
  padding: 0;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border: 1.5px solid #cbd5e1;
  border-radius: 4px;
  background: #fff;
  cursor: pointer;
  transition: all 0.15s;

  &:hover {
    border-color: $primary-hover;
  }

  &.is-on {
    background: $primary-color;
    border-color: $primary-color;
  }

  &.is-part {
    background: $primary-bg;
    border-color: $primary-color;
  }

  &--lg {
    width: 18px;
    height: 18px;
  }

  &:disabled {
    cursor: not-allowed;
    opacity: 0.6;
  }

  &__icon {
    width: 11px;
    height: 11px;
    fill: none;
    stroke: #fff;
    stroke-width: 3;
    stroke-linecap: round;
    stroke-linejoin: round;
  }

  &__dash {
    width: 8px;
    height: 2px;
    border-radius: 1px;
    background: $primary-color;
  }
}

/* 菜单行 */
.perm-row {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 6px 6px;
  border: 1px solid transparent;
  border-radius: 6px;
  background: transparent;
  font: inherit;
  text-align: left;
  cursor: pointer;
  transition: background 0.15s;

  &:hover {
    background: $primary-bg;
  }

  &:disabled {
    cursor: not-allowed;
  }

  &__name {
    font-size: 12.5px;
    color: $text-primary;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }

  &__code {
    margin-left: auto;
    font-family: 'Cascadia Mono', Consolas, monospace;
    font-size: 10.5px;
    color: #b6c2d1;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
    max-width: 46%;
  }
}

/* 操作标签 */
.perm-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.ptag {
  padding: 3px 9px;
  font-size: 11.5px;
  font-family: inherit;
  line-height: 1.5;
  border-radius: 5px;
  border: 1px solid $border-color;
  background: #f8fafc;
  color: $text-tertiary;
  cursor: pointer;
  transition: all 0.15s;

  &:hover {
    border-color: $primary-hover;
    color: $primary-color;
  }

  &:disabled {
    cursor: not-allowed;
    opacity: 0.7;
  }

  &.is-on {
    font-weight: 500;

    &.ptag--add {
      background: #eaf7ef;
      border-color: #bfe6cd;
      color: $success;
    }

    &.ptag--del {
      background: #fdeeee;
      border-color: #f6c9c9;
      color: $danger;
    }

    &.ptag--edit {
      background: $primary-bg;
      border-color: $primary-border;
      color: $primary-color;
    }

    &.ptag--plain,
    &.ptag--api,
    &.ptag--data {
      background: #eef2f7;
      border-color: #d8e2ec;
      color: #334155;
    }
  }
}

/* 接口 / 数据折叠区 */
.perm-api {
  margin-top: 10px;
  padding-top: 8px;
  border-top: 1px dashed #eef2f7;

  &__toggle {
    display: flex;
    align-items: center;
    gap: 8px;
    width: 100%;
    padding: 2px 0;
    border: none;
    background: transparent;
    font: inherit;
    cursor: pointer;
    color: $text-secondary;
  }

  &__label {
    flex: 0 0 auto;
    font-size: 11.5px;
    white-space: nowrap;

    b {
      font-family: 'Cascadia Mono', Consolas, monospace;
      font-size: 11px;
      color: $text-primary;
      font-weight: 600;
    }
  }

  &__bar {
    flex: 1 1 auto;
    height: 4px;
    border-radius: 2px;
    background: #eef2f7;
    overflow: hidden;
  }

  &__bar-fill {
    display: block;
    height: 100%;
    border-radius: 2px;
    background: #a8ccec;
    transition: width 0.25s ease;
  }

  &__chevron {
    flex: 0 0 auto;
    width: 13px;
    height: 13px;
    fill: none;
    stroke: $text-tertiary;
    stroke-width: 2;
    stroke-linecap: round;
    stroke-linejoin: round;
    transition: transform 0.15s;

    &.is-open {
      transform: rotate(180deg);
    }
  }

  &__list {
    display: flex;
    flex-wrap: wrap;
    gap: 6px;
    margin-top: 8px;
  }
}

.collapse-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 20px;
  height: 20px;
  padding: 0;
  border: none;
  border-radius: 4px;
  background: transparent;
  cursor: pointer;
  color: $text-tertiary;
  transition: background 0.15s;

  &:hover {
    background: $bg-panel-2;
    color: $text-secondary;
  }

  &__icon {
    width: 13px;
    height: 13px;
    fill: none;
    stroke: currentColor;
    stroke-width: 2;
    stroke-linecap: round;
    stroke-linejoin: round;
    transition: transform 0.15s;

    &.is-open {
      transform: rotate(90deg);
    }
  }
}

.perm-empty {
  grid-column: 1 / -1;
  margin: 22px 0;
  text-align: center;
  font-size: 12.5px;
  color: $text-tertiary;
}

/* 吸底保存条 */
.save-bar {
  position: sticky;
  bottom: 0;
  z-index: 5;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 12px 20px;
  background: rgba(255, 255, 255, 0.94);
  backdrop-filter: blur(6px);
  border: 1px solid $border-color;
  border-radius: $card-radius;
  box-shadow: 0 -2px 12px rgba(15, 23, 42, 0.07);

  &__text {
    font-size: 12.5px;
    color: $text-secondary;

    b {
      color: $primary-color;
      font-weight: 600;
      padding: 0 2px;
    }
  }

  &__sub {
    margin-left: 8px;
    font-size: 11.5px;
    color: $text-tertiary;
  }

  &__actions {
    display: flex;
    gap: 8px;
  }
}
</style>
