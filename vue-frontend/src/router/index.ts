import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { flattenMenuPaths } from '@/utils/permission'
import { ROUTE_COMPONENT_MAP } from './routes'

/** 静态路由：登录页 + 主布局壳 + 错误页 */
const staticRoutes: RouteRecordRaw[] = [
  {
    path: '/login',
    name: 'Login',
    component: () => import('@/views/login/LoginView.vue'),
    meta: { public: true, title: '登录' },
  },
  {
    path: '/',
    name: 'Layout',
    component: () => import('@/layouts/MainLayout.vue'),
    redirect: '/dashboard',
    children: [],
  },
  {
    path: '/403',
    name: 'Forbidden',
    component: () => import('@/views/error/ForbiddenView.vue'),
    meta: { public: true, title: '无权限' },
  },
  {
    // 数字孪生大屏：全屏独立页面，不进侧边栏。
    // 仍需登录态（要带 token 调 /api/*），但不参与 RBAC 菜单校验 —— 它不在后端菜单树里。
    path: '/screen',
    name: 'DigitalScreen',
    component: () => import('@/views/screen/DigitalScreenView.vue'),
    meta: { title: '数字孪生大屏', fullscreen: true },
  },
  {
    path: '/:pathMatch(.*)*',
    name: 'NotFound',
    component: () => import('@/views/error/NotFoundView.vue'),
    meta: { title: '页面不存在' },
  },
]

const router = createRouter({
  history: createWebHistory(),
  routes: staticRoutes,
})

/** 是否已根据用户菜单注入动态子路由 */
let dynamicRoutesReady = false

/** 已注入的动态路由 name，登出/切换账号时移除 */
const addedRouteNames: string[] = []

/**
 * 根据 RBAC 菜单树向主布局注入子路由。
 * 每个 menu 节点的 routePath 对应一个懒加载页面组件。
 */
export function setupDynamicRoutes(menuPaths: string[]) {
  if (dynamicRoutesReady) return

  const children: RouteRecordRaw[] = menuPaths
    .filter((path) => ROUTE_COMPONENT_MAP[path])
    .map((path) => ({
      path: path.replace(/^\//, ''),
      name: path,
      component: ROUTE_COMPONENT_MAP[path],
      meta: { title: path, requiresAuth: true },
    }))

  children.forEach((route) => {
    router.addRoute('Layout', route)
    if (route.name) {
      addedRouteNames.push(route.name as string)
    }
  })

  dynamicRoutesReady = true
}

/** 登出或切换账号时移除动态路由并重置标记 */
export function resetDynamicRoutesFlag() {
  addedRouteNames.forEach((name) => router.removeRoute(name))
  addedRouteNames.length = 0
  dynamicRoutesReady = false
}

function resolveTargetPath(toPath: string, menuPaths: string[]): string {
  if (toPath === '/' || toPath === '') {
    return menuPaths[0] ?? '/dashboard'
  }
  return toPath
}

router.beforeEach(async (to, _from, next) => {
  const auth = useAuthStore()

  if (to.meta.public) {
    if (to.path === '/login' && auth.isLoggedIn) {
      next('/dashboard')
      return
    }
    next()
    return
  }

  if (!auth.isLoggedIn) {
    const token = localStorage.getItem('waternet_access_token')
    if (token && !auth.initialized) {
      await auth.init()
    }
  }

  if (!auth.isLoggedIn) {
    next({ path: '/login', query: { redirect: to.fullPath } })
    return
  }

  const menuPaths = flattenMenuPaths(auth.menus)

  if (!dynamicRoutesReady) {
    setupDynamicRoutes(menuPaths)
    // 勿 spread to：首次导航可能已命中 404 通配路由，会携带 NotFound 名称
    // 注意必须带上 query/hash：只写 path 会把 ?ground=0 这类参数丢掉（大屏靠它做演示预设）
    next({
      path: resolveTargetPath(to.path, menuPaths),
      query: to.query,
      hash: to.hash,
      replace: true,
    })
    return
  }

  // 全屏大屏是独立入口，不在 RBAC 菜单树里，跳过菜单可见性校验
  if (to.meta.fullscreen) {
    next()
    return
  }

  if (to.path !== '/' && !menuPaths.includes(to.path) && to.name !== 'NotFound') {
    next('/403')
    return
  }

  next()
})

export default router
