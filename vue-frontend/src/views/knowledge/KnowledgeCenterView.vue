<script setup lang="ts">
import { computed, ref, watch, type Component } from 'vue'
import { useRoute } from 'vue-router'
import { ChatDotRound, Collection, DataAnalysis } from '@element-plus/icons-vue'
import CenterShell from '@/components/common/CenterShell.vue'
import KbRuleView from '@/views/risk/KbRuleView.vue'
import KbInsightView from '@/views/knowledge/KbInsightView.vue'
import AgentChatView from '@/views/ai/AgentChatView.vue'
import { useAuthStore } from '@/stores/auth'

/**
 * 知识中心：把原来的「风险知识库」（/risk/kb）与「智能问答」（/ai/chat）
 * 收进同一个菜单入口，用顶部开关切换。
 * 知识库标签按菜单权限显示，普通用户只保留智能问答。
 */
const route = useRoute()
const auth = useAuthStore()

const canKb = computed(() => auth.hasPerm('menu:risk-kb') || route.path === '/risk/kb')

const tabs = computed(() => {
  const list = [{ key: 'chat', label: '智能问答', icon: ChatDotRound as Component }]
  if (canKb.value) {
    list.unshift(
      { key: 'kb', label: '风险知识库', icon: Collection as Component },
      { key: 'insight', label: '属性洞察', icon: DataAnalysis as Component },
    )
  }
  return list
})

const active = ref<'chat' | 'kb' | 'insight'>(route.path === '/risk/kb' && canKb.value ? 'kb' : 'chat')

/** /risk/kb 直链进来时落在知识库，其余路径（含 /ai/chat 带问句跳转）默认智能问答 */
watch(
  () => route.path,
  (path) => {
    active.value = path === '/risk/kb' && canKb.value ? 'kb' : 'chat'
  },
)

const views = { kb: KbRuleView, insight: KbInsightView, chat: AgentChatView }
const currentView = computed(() => views[active.value] ?? AgentChatView)
</script>

<template>
  <CenterShell
    v-model="active"
    title="知识中心"
    desc="风险知识库、属性洞察与智能问答统一入口"
    :icon="Collection"
    :tabs="tabs"
  >
    <KeepAlive>
      <component :is="currentView" />
    </KeepAlive>
  </CenterShell>
</template>

<style scoped>
/* 问答页原本按整屏高度算对话区，中心页多了一条切换栏，需要扣掉这部分高度 */
:deep(.chat-panel) {
  height: max(240px, calc(100vh - 450px));
  min-height: 240px;
}
:deep(.agent-page) { padding-top: 8px; }
@media (max-width: 760px) {
  :deep(.agent-page .page-header) { flex-direction: column; align-items: stretch; gap: 12px; }
  :deep(.header-actions) { flex-wrap: wrap; }
}
</style>