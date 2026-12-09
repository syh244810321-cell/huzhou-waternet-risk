<script setup lang="ts">
import { computed, ref, watch, type Component } from 'vue'
import { useRoute } from 'vue-router'
import { Operation, Warning } from '@element-plus/icons-vue'
import CenterShell from '@/components/common/CenterShell.vue'
import PressureConfigView from '@/views/pressure/PressureConfigView.vue'
import RiskRuleConfigView from '@/views/risk/RiskRuleConfigView.vue'
import { useAuthStore } from '@/stores/auth'

/**
 * 调控中心：把原来的「预警系统」（/pressure/config）与「风险规则配置」（/risk/rules）
 * 收进同一个菜单入口，用顶部开关切换，两个子页面的实现保持不变。
 */
const route = useRoute()
const auth = useAuthStore()

/** 没有风险规则菜单权限的账号（如普通用户）只看到预警系统 */
const canRules = computed(() => auth.hasPerm('menu:risk-rules') || route.path === '/risk/rules')

const tabs = computed(() => {
  const list = [{ key: 'alert', label: '管网预警系统', icon: Warning as Component }]
  if (canRules.value) list.push({ key: 'rules', label: '风险规则配置', icon: Operation as Component })
  return list
})

const active = ref(route.path === '/risk/rules' && canRules.value ? 'rules' : 'alert')

/** /risk/rules 直链进来时落在规则页，其余路径默认预警系统 */
watch(
  () => route.path,
  (path) => {
    active.value = path === '/risk/rules' && canRules.value ? 'rules' : 'alert'
  },
)

const currentView = computed(() =>
  active.value === 'rules' ? RiskRuleConfigView : PressureConfigView,
)
</script>

<template>
  <CenterShell
    v-model="active"
    title="调控中心"
    desc="预警阈值与风险规则统一调度"
    :icon="Operation"
    :tabs="tabs"
  >
    <KeepAlive>
      <component :is="currentView" />
    </KeepAlive>
  </CenterShell>
</template>