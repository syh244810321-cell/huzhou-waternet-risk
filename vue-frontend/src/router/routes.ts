/**
 * 路由与后端菜单 routePath 的组件映射表。
 * 动态路由在登录后根据 RBAC 菜单树注入，未授权页面不可访问。
 */
export const ROUTE_COMPONENT_MAP: Record<string, () => Promise<unknown>> = {
  '/risk/overview': () => import('@/views/risk/RiskOverviewView.vue'),
  '/risk/rules': () => import('@/views/control/ControlCenterView.vue'),
  '/risk/kb': () => import('@/views/knowledge/KnowledgeCenterView.vue'),
  '/dashboard': () => import('@/views/dashboard/DashboardView.vue'),
  '/asset/device': () => import('@/views/asset/DeviceLedgerView.vue'),
  '/order/list': () => import('@/views/order/RepairOrderView.vue'),
  '/dma/stat': () => import('@/views/dma/DmaStatView.vue'),
  '/pressure/config': () => import('@/views/control/ControlCenterView.vue'),
  '/system/user': () => import('@/views/system/UserManageView.vue'),
  '/system/role': () => import('@/views/system/RoleManageView.vue'),
  '/system/login-log': () => import('@/views/system/LoginLogView.vue'),
  '/ai/chat': () => import('@/views/knowledge/KnowledgeCenterView.vue'),
}

/** 菜单图标映射（Element Plus Icons） */
export const MENU_ICON_MAP: Record<string, string> = {
  'menu:risk': 'Warning',
  'menu:risk-rules': 'Operation',
  'menu:risk-kb': 'Collection',
  'menu:dashboard': 'Odometer',
  'menu:device': 'SetUp',
  'menu:dma-stat': 'DataAnalysis',
  'menu:pressure-config': 'Operation',
  'menu:repair-order': 'Document',
  'menu:user': 'User',
  'menu:role': 'Key',
  'menu:login-log': 'List',
  'menu:agent-chat': 'Collection',
}

/**
 * 顶部导航不渲染的菜单码。
 * 后端权限表里仍保留这些记录（删除需要改库），只是前端不再出现在导航里。
 * menu:gis 的页面映射已从 ROUTE_COMPONENT_MAP 移除，直链会落到 404。
 * menu:risk-rules / menu:risk-kb 已并入「调控中心」「知识中心」，不再单独占位。
 */
export const HIDDEN_MENU_CODES: string[] = ['menu:gis', 'menu:risk-rules', 'menu:risk-kb']

/**
 * 菜单展示名覆盖：页面改名时不改动后端权限表的菜单名。
 * key = 菜单权限码，value = 侧边栏显示名。
 */
export const MENU_TITLE_OVERRIDE: Record<string, string> = {
  'menu:pressure-config': '调控中心',
  'menu:agent-chat': '知识中心',
}

/**
 * 导航高亮别名：并入中心页的子菜单路径，让直链进来时仍高亮所属中心入口。
 * key = 子页面路径，value = 导航项路径。
 */
export const MENU_PATH_ALIAS: Record<string, string> = {
  '/risk/rules': '/pressure/config',
  '/risk/kb': '/ai/chat',
}
