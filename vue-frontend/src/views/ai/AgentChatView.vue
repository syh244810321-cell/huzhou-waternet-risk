<script setup lang="ts">
import { computed, nextTick, onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import {
  ChatDotRound,
  CircleCheck,
  CopyDocument,
  Delete,
  Promotion,
  Warning,
} from '@element-plus/icons-vue'
import { askAgent } from '@/api/agent'
import type { AgentAnswer, AgentContext, AgentMessage } from '@/api/agent'

/**
 * 智能问答（管网哨兵）。
 *
 * 只读助手：回答基于 Java 只读工具事实 + kb_chunk 知识库引用；
 * 不执行关阀/改单/删单，也不输出米级定位与无样本量的准确率。
 */
interface UiMessage {
  id: number
  role: 'user' | 'assistant'
  content: string
  result?: AgentAnswer
  error?: string
}

const route = useRoute()
const router = useRouter()

const context = reactive<AgentContext>({})
const messages = ref<UiMessage[]>([
  {
    id: 1,
    role: 'assistant',
    content:
      '我是管网哨兵。可以问我管段处置建议和优先巡检计划。我会给出依据、行动顺序、责任角色、时限与验收条件，并链接到工单草稿。\n我会区分「工具事实」与「知识库引用」，并标注模拟数据与定位边界。',
  },
])
const input = ref('')
const sending = ref(false)
const scrollRef = ref<HTMLElement | null>(null)
let messageId = 2
let sessionId = `web-${Date.now()}-${Math.random().toString(16).slice(2, 8)}`

const quickQuestions = [
  '给出2024年前5条优先巡检计划',
  'SGD01533306的处置建议是什么？',
  '2024 年哪个月的爆管记录最多？',
  '灰口铸铁管用了 25 年该换吗？',
]

const hasContext = computed(() =>
  Boolean(context.pipeNo || context.deviceId || context.orderId || context.alarmId || context.zoneId),
)

const contextTitle = computed(() => {
  const parts: string[] = []
  if (context.deviceId) parts.push(`设备 ${context.deviceId}`)
  if (context.zoneName || context.zoneId) parts.push(context.zoneName || `分区 ${context.zoneId}`)
  if (context.orderId) parts.push('已关联工单')
  if (!context.orderId && context.alarmId) parts.push('已关联告警')
  return parts.join(' · ')
})

function qString(value: unknown): string | undefined {
  if (Array.isArray(value)) return value[0] ? String(value[0]) : undefined
  return value === null || value === undefined ? undefined : String(value)
}

onMounted(() => {
  const pipeNo=qString(route.query.pipeNo);if(pipeNo)context.pipeNo=pipeNo
  const year=Number(route.query.year);if(Number.isInteger(year)&&year>=2024&&year<=2100)context.year=year
  const deviceId = qString(route.query.deviceId)
  const orderId = qString(route.query.orderId)
  const alarmId = qString(route.query.alarmId)
  const zoneId = qString(route.query.zoneId)
  const zoneName = qString(route.query.zoneName)
  if (deviceId) context.deviceId = deviceId
  if (orderId) context.orderId = orderId
  if (alarmId) context.alarmId = alarmId
  if (zoneId) context.zoneId = Number(zoneId)
  if (zoneName) context.zoneName = zoneName

  const question = qString(route.query.question)
  if (question) {
    input.value = question
    void send()
  }
})

function clearContext() {
  delete context.pipeNo
  delete context.year
  delete context.deviceId
  delete context.orderId
  delete context.alarmId
  delete context.zoneId
  delete context.zoneName
  router.replace({ path: '/ai/chat' })
}

function history(): AgentMessage[] {
  return messages.value
    .filter((item) => item.role === 'user' || Boolean(item.result))
    .slice(-6)
    .map((item) => ({ role: item.role, content: item.content || item.result?.answer || '' }))
    .filter((item) => item.content)
}

async function send(question?: string) {
  const text = (question ?? input.value).trim()
  if (!text || sending.value) return
  sending.value = true
  input.value = ''
  messages.value.push({ id: messageId++, role: 'user', content: text })
  await scrollToBottom()

  try {
    const answer = await askAgent({
      question: text,
      context: hasContext.value ? { ...context } : undefined,
      history: history(),
      sessionId,
    })
    messages.value.push({
      id: messageId++,
      role: 'assistant',
      content: answer.answer,
      result: answer,
    })
  } catch (err) {
    const message = err instanceof Error ? err.message : '问答服务暂不可用，请稍后重试'
    messages.value.push({
      id: messageId++,
      role: 'assistant',
      content: '这次没有拿到回答。',
      error: message,
    })
  } finally {
    sending.value = false
    await scrollToBottom()
  }
}

function resetChat() {
  messages.value = messages.value.slice(0, 1)
  input.value = ''
  sessionId = `web-${Date.now()}-${Math.random().toString(16).slice(2, 8)}`
}

async function scrollToBottom() {
  await nextTick()
  if (scrollRef.value) {
    scrollRef.value.scrollTop = scrollRef.value.scrollHeight
  }
}

async function copyAnswer(content: string) {
  try {
    await navigator.clipboard.writeText(content)
    ElMessage.success('已复制')
  } catch {
    ElMessage.warning('浏览器不允许复制，请手动选择文本')
  }
}

/** 复制整段对话：用户提问与助手回答按时间顺序导出为纯文本。 */
async function copyConversation() {
  if (messages.value.length <= 1) {
    ElMessage.warning('当前还没有对话内容')
    return
  }
  const text = messages.value
    .map((item) => {
      const role = item.role === 'user' ? '用户' : '助手'
      const error = item.error ? `\n（错误：${item.error}）` : ''
      return `${role}：${item.content}${error}`
    })
    .join('\n\n')
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success(`已复制 ${messages.value.length} 条对话`)
  } catch {
    ElMessage.warning('浏览器不允许复制，请手动选择文本')
  }
}

function openAction(routePath: string) {
  router.push(routePath)
}

function onKeydown(event: KeyboardEvent) {
  if (event.key === 'Enter' && !event.shiftKey) {
    event.preventDefault()
    void send()
  }
}
</script>

<template>
  <div class="page-container agent-page">
    <div class="page-header">
      <div>
        <h2 class="page-title">
          <el-icon class="title-icon"><ChatDotRound /></el-icon>
          智能问答 · 管网哨兵
        </h2>
        <p class="page-desc">
          只读助手：基于管段台账、历史记录与运维知识回答；台账快照非实时数据；不执行关阀、改单、删单。
        </p>
      </div>
      <div class="header-actions">
        <el-button :icon="CopyDocument" text @click="copyConversation">复制对话</el-button>
        <el-button :icon="Delete" text @click="resetChat">清空对话</el-button>
      </div>
    </div>

    <div v-if="hasContext" class="page-card context-bar">
      <div class="context-left">
        <el-tag type="primary" effect="plain" size="small">当前上下文</el-tag>
        <span class="context-text">{{ contextTitle }}</span>
        <span class="context-tip">提问会自动带上这台设备/这条工单的数据</span>
      </div>
      <el-button text size="small" @click="clearContext">清除</el-button>
    </div>

    <div ref="scrollRef" class="chat-panel page-card">
      <div v-for="message in messages" :key="message.id" class="message-row" :class="message.role">
        <div v-if="message.role === 'assistant'" class="avatar assistant-avatar">
          <el-icon><ChatDotRound /></el-icon>
        </div>
        <div class="bubble-wrap">
          <div class="bubble" :class="{ 'bubble-error': message.error }">
            <p class="answer-text">{{ message.content }}</p>

            <template v-if="message.result">
              <div class="badge-row">
                <el-tag v-if="message.result.refused" type="warning" size="small" effect="plain">
                  只读边界
                </el-tag>
                <el-tag v-if="message.result.degraded" type="info" size="small" effect="plain">
                  降级回答
                </el-tag>
                <el-tag size="small" effect="plain">{{ message.result.skill }}</el-tag>
                <span v-if="message.result.latencyMs" class="latency">
                  {{ message.result.latencyMs }} ms
                </span>
              </div>

              <div v-if="message.result.evidence.length" class="section-block">
                <div class="section-title">证据卡</div>
                <div class="evidence-grid">
                  <div
                    v-for="(item, index) in message.result.evidence"
                    :key="`${item.label}-${index}`"
                    class="evidence-card"
                  >
                    <div class="evidence-label">
                      {{ item.label }}
                      <el-tag v-if="item.dataSource" size="small" type="warning" effect="plain">
                        {{ item.dataSource }}
                      </el-tag>
                    </div>
                    <div class="evidence-value">{{ item.value }}</div>
                    <div class="evidence-source">
                      {{ item.source }}
                      <span v-if="item.asOf"> · {{ item.asOf }}</span>
                    </div>
                  </div>
                </div>
              </div>

              <div v-if="message.result.citations.length" class="section-block">
                <div class="section-title">知识库引用</div>
                <div
                  v-for="citation in message.result.citations"
                  :key="citation.chunkId"
                  class="citation-item"
                >
                  <div class="citation-head">
                    <span class="citation-title">{{ citation.title }}</span>
                    <span class="citation-ref">{{ citation.sourceRef }}</span>
                  </div>
                  <div class="citation-snippet">{{ citation.snippet }}</div>
                </div>
              </div>

              <div v-if="message.result.caveats.length" class="section-block caveat-block">
                <div class="section-title">
                  <el-icon><Warning /></el-icon>
                  口径与限制
                </div>
                <ul class="caveat-list">
                  <li v-for="(item, index) in message.result.caveats" :key="index">{{ item }}</li>
                </ul>
              </div>

              <div v-if="message.result.actions.length" class="action-row">
                <el-button
                  v-for="action in message.result.actions"
                  :key="action.route"
                  size="small"
                  type="primary"
                  plain
                  @click="openAction(action.route)"
                >
                  {{ action.label }}
                </el-button>
              </div>

              <div v-if="message.result.suggestedQuestions.length" class="suggest-row">
                <span class="suggest-label">继续问：</span>
                <el-button
                  v-for="question in message.result.suggestedQuestions"
                  :key="question"
                  size="small"
                  round
                  @click="send(question)"
                >
                  {{ question }}
                </el-button>
              </div>

              <div class="toolbar">
                <el-button
                  text
                  size="small"
                  :icon="CopyDocument"
                  @click="copyAnswer(message.result.answer)"
                >
                  复制
                </el-button>
                <span v-if="message.result.meta?.model" class="model-name">
                  {{ message.result.meta.model }}
                </span>
              </div>
            </template>

            <div v-else-if="message.error" class="error-text">{{ message.error }}</div>
          </div>
        </div>
      </div>

      <div v-if="sending" class="message-row assistant">
        <div class="avatar assistant-avatar"><el-icon><ChatDotRound /></el-icon></div>
        <div class="bubble typing">
          <span class="dot" /><span class="dot" /><span class="dot" />
        </div>
      </div>

      <div v-if="messages.length === 1" class="quick-grid">
        <button
          v-for="question in quickQuestions"
          :key="question"
          type="button"
          class="quick-card"
          @click="send(question)"
        >
          {{ question }}
        </button>
      </div>
    </div>

    <div class="composer page-card">
      <el-input
        v-model="input"
        type="textarea"
        :rows="2"
        resize="none"
        maxlength="500"
        show-word-limit
        placeholder="例如：SGD01533306 的风险等级和规则分是多少？"
        @keydown="onKeydown"
      />
      <div class="composer-side">
        <div class="composer-tip">
          <el-icon><CircleCheck /></el-icon>
          Enter 发送 / Shift+Enter 换行
        </div>
        <el-button
          type="primary"
          :icon="Promotion"
          :loading="sending"
          :disabled="!input.trim()"
          @click="send()"
        >
          发送
        </el-button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.agent-page {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.page-title {
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 0;
}
.title-icon {
  color: var(--el-color-primary);
}
.header-actions {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-shrink: 0;
}
.context-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 10px 16px;
}
.context-left {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.context-text {
  font-weight: 600;
}
.context-tip {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.chat-panel {
  height: calc(100vh - 310px);
  min-height: 420px;
  overflow-y: auto;
  padding: 20px 20px 12px;
  display: flex;
  flex-direction: column;
  gap: 18px;
}
.message-row {
  display: flex;
  gap: 10px;
  align-items: flex-start;
}
.message-row.user {
  flex-direction: row-reverse;
}
.avatar {
  width: 34px;
  height: 34px;
  border-radius: 10px;
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}
.assistant-avatar {
  background: var(--el-color-primary-light-9);
  color: var(--el-color-primary);
}
.bubble-wrap {
  max-width: 86%;
}
.bubble {
  padding: 12px 14px;
  border-radius: 12px;
  background: var(--el-fill-color-lighter);
  line-height: 1.65;
}
.message-row.user .bubble {
  background: var(--el-color-primary);
  color: #fff;
}
.answer-text {
  margin: 0;
  white-space: pre-wrap;
  word-break: break-word;
}
.badge-row {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-top: 10px;
}
.latency {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.section-block {
  margin-top: 14px;
}
.section-title {
  display: flex;
  align-items: center;
  gap: 4px;
  font-size: 12px;
  font-weight: 600;
  color: var(--el-text-color-secondary);
  margin-bottom: 8px;
}
.evidence-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(200px, 1fr));
  gap: 8px;
}
.evidence-card {
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 8px;
  padding: 8px 10px;
  background: var(--el-bg-color);
}
.evidence-label {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12px;
  color: var(--el-text-color-secondary);
  margin-bottom: 4px;
}
.evidence-value {
  font-size: 13px;
  font-weight: 600;
  word-break: break-word;
}
.evidence-source {
  margin-top: 4px;
  font-size: 11px;
  color: var(--el-text-color-placeholder);
}
.citation-item {
  border-left: 3px solid var(--el-color-primary-light-5);
  padding: 4px 10px;
  margin-bottom: 8px;
  background: var(--el-bg-color);
  border-radius: 0 6px 6px 0;
}
.citation-head {
  display: flex;
  justify-content: space-between;
  gap: 8px;
  font-size: 12px;
}
.citation-title {
  font-weight: 600;
}
.citation-ref {
  color: var(--el-text-color-placeholder);
  white-space: nowrap;
}
.citation-snippet {
  margin-top: 4px;
  font-size: 12px;
  color: var(--el-text-color-regular);
  line-height: 1.55;
}
.caveat-block {
  border-radius: 8px;
  padding: 8px 10px;
  background: var(--el-color-warning-light-9);
}
.caveat-list {
  margin: 0;
  padding-left: 18px;
  font-size: 12px;
  color: var(--el-text-color-regular);
  line-height: 1.7;
}
.action-row,
.suggest-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin-top: 12px;
}
.suggest-label {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
.toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-top: 8px;
}
.model-name {
  font-size: 11px;
  color: var(--el-text-color-placeholder);
}
.error-text {
  margin-top: 6px;
  color: var(--el-color-danger);
  font-size: 12px;
}
.typing {
  display: flex;
  gap: 5px;
  align-items: center;
}
.dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--el-color-primary);
  animation: blink 1.2s infinite ease-in-out;
}
.dot:nth-child(2) {
  animation-delay: 0.15s;
}
.dot:nth-child(3) {
  animation-delay: 0.3s;
}
@keyframes blink {
  0%,
  80%,
  100% {
    opacity: 0.25;
  }
  40% {
    opacity: 1;
  }
}
.quick-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(220px, 1fr));
  gap: 10px;
  margin-left: 44px;
}
.quick-card {
  text-align: left;
  border: 1px dashed var(--el-border-color);
  border-radius: 10px;
  padding: 12px 14px;
  background: var(--el-bg-color);
  cursor: pointer;
  color: var(--el-text-color-regular);
  transition: all 0.15s ease;
}
.quick-card:hover {
  border-color: var(--el-color-primary);
  color: var(--el-color-primary);
}
.composer {
  display: flex;
  gap: 12px;
  padding: 12px;
  align-items: stretch;
}
.composer :deep(.el-textarea) {
  flex: 1;
}
.composer-side {
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  gap: 8px;
  min-width: 132px;
}
.composer-tip {
  display: flex;
  align-items: center;
  gap: 4px;
  font-size: 11px;
  color: var(--el-text-color-secondary);
}
@media (max-width: 900px) {
  .chat-panel {
    height: calc(100vh - 360px);
  }
  .composer {
    flex-direction: column;
  }
  .composer-side {
    flex-direction: row;
    align-items: center;
    justify-content: space-between;
  }
  .bubble-wrap {
    max-width: 100%;
  }
}
</style>