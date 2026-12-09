import { http, request } from '@/utils/request'

/** 问答上下文：由告警卡片 / 工单详情带入 */
export interface AgentContext {
  alarmId?: string
  orderId?: string
  deviceId?: string
  zoneId?: number
  pipeNo?: string
  year?: number
  zoneName?: string
}

export interface AgentMessage {
  role: 'user' | 'assistant'
  content: string
}

export interface AgentEvidence {
  label: string
  value: string
  source?: string
  asOf?: string | null
  dataSource?: string
}

export interface AgentCitation {
  chunkId: string
  title: string
  section: string
  sourceRef: string
  domain: string
  snippet: string
}

export interface AgentAction {
  label: string
  route: string
}

export interface AgentAnswer {
  answer: string
  intent: string
  skill: string
  refused: boolean
  degraded: boolean
  evidence: AgentEvidence[]
  citations: AgentCitation[]
  caveats: string[]
  actions: AgentAction[]
  suggestedQuestions: string[]
  latencyMs?: number
  meta?: {
    intent?: string
    skill?: string
    model?: string
    toolCalls?: Array<{ tool: string; ok: boolean; latencyMs: number; error?: string | null }>
    chunkIds?: string[]
    latencyMs?: number
  }
}

export interface AgentChatPayload {
  question: string
  context?: AgentContext
  history?: AgentMessage[]
  sessionId?: string
}

export function askAgent(payload: AgentChatPayload) {
  return request<AgentAnswer>(http.post('/api/agent/chat', payload))
}