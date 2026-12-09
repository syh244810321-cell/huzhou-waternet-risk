<script setup lang="ts">
import { computed } from 'vue'
import type { Decision } from '@/api/riskProduct'

const props = defineProps<{ decision: Decision; canDispatch: boolean }>()
defineEmits<{ draft: [decision: Decision] }>()

/** 规则证据里的统一免责声明：合并为一行，不再逐条重复 */
const REVIEW_HINT = '待业务复核'
const ruleItems = computed(() => (props.decision.ruleEvidence || []).slice(0, 4))
const hasReviewHint = computed(() =>
  ruleItems.value.some((e) => (e.note || '').includes(REVIEW_HINT)),
)
function noteOf(e: { note?: string | null }): string {
  const note = (e.note || '').trim()
  return note.includes(REVIEW_HINT) ? '' : note
}

const norm = (s: string | null | undefined) => (s || '').replace(/\s+/g, '')
/** 工程建议与「对应知识库建议」常为同一段原文，只保留一处 */
const altReason = computed(() => {
  const reason = (props.decision.alternatives?.decision_reason || '').trim()
  if (!reason) return ''
  const advice = norm(props.decision.engineeringAdvice)
  const r = norm(reason)
  return advice && (advice.includes(r) || r.includes(advice)) ? '' : reason
})

</script>
<template>
  <section class="decision-card">
    <header>
      <div class="lead">
        <small>辅助决策 · {{ decision.engine }}</small>
        <h3>
          <span class="level">{{ decision.level }}</span>
          · {{ decision.material }} DN{{ decision.diameter }} · {{ decision.age }} 年
        </h3>
        <p class="conclusion">
          {{ decision.recommendation }}
        </p>
      </div>
      <el-tag :type="decision.priority === 'P0' ? 'danger' : 'warning'" effect="dark">
        {{ decision.priority }}
      </el-tag>
    </header>

    <div class="decision-facts">
      <span>{{ decision.pipeNo }}</span>
      <span>{{ decision.road || '道路待核对' }}</span>
      <span>责任：{{ decision.ownerRole }}</span>
    </div>

    <h4>先做什么</h4>
    <ol class="steps">
      <li v-for="step in decision.steps" :key="step">{{ step }}</li>
    </ol>

    <details>
      <summary>为什么优先排查（经验规则{{ hasReviewHint ? '，待业务复核' : '' }}）</summary>
      <ul class="rules">
        <li v-for="e in ruleItems" :key="e.key" :title="`${e.ruleCode} · ${e.source}`">
          <b>{{ e.item }}</b>
          <span class="score">{{ e.score }}/{{ e.max }}</span>
          <span v-if="noteOf(e)" class="note">{{ noteOf(e) }}</span>
        </li>
        <li v-if="!ruleItems.length">暂无高贡献规则项；依据整体验证结果及计划巡检要求。</li>
      </ul>
      <p class="hint">规则编号与来源：悬停条目查看；经验规则系数非规范原文，供复核参考。</p>
      <div v-if="decision.mechanism?.length" class="mechanism">
        <h5>风险机理</h5>
        <ul>
          <li v-for="line in decision.mechanism" :key="line">{{ line }}</li>
        </ul>
      </div>
    </details>

    <details>
      <summary>工程备选与约束</summary>
      <p v-if="decision.engineeringAdvice" class="advice">{{ decision.engineeringAdvice }}</p>
      <p v-if="altReason" class="advice">{{ altReason }}</p>
      <div class="alternatives">
        <div v-for="option in decision.alternatives.options" :key="option.code">
          <b>
            {{ option.label }} ·
            {{ option.applicable ? (option.recommended ? '规则匹配候选' : '可选，待复核') : '不通过初筛' }}
          </b>
          <p>
            {{
              option.applicable
                ? option.tradeoff || option.note || '现场确认工法、停水窗口和报价'
                : (option.reject_reasons || []).join('；')
            }}
          </p>
        </div>
      </div>
    </details>

    <details>
      <summary>模型信息与数据边界</summary>
      <p>
        规则分 <b>{{ decision.ruleScore }}</b> · 模型排序分
        <b>{{ decision.modelRankScore?.toFixed(4) ?? '未加载' }}</b>（不是概率）
      </p>
      <p v-if="decision.calibratedProbability != null" class="hint">
        内部校准估计 {{ (decision.calibratedProbability * 100).toFixed(2) }}%，仅经 2024 构造样例内部校准，不代表未来年度实测概率。
      </p>
      <details class="nested">
        <summary>查看模型 A/B 的 SHAP 解释</summary>
        <p>规则贡献和模型 SHAP 分开展示。SHAP 是统计归因，不是因果结论。</p>
        <template v-if="decision.modelExplanation">
          <div v-for="m in decision.modelExplanation.explanations" :key="m.model">
            <b>模型 {{ m.model }} · 加和校验误差 {{ m.additivityError.toExponential(2) }}</b>
            <p>
              基线 {{ m.expectedLogOdds.toFixed(4) }} ＋ Top{{ m.shownTopFactors }} 项 ＋ 其余
              {{ m.otherContributionLogOdds.toFixed(4) }} ＝ {{ m.rawLogOdds.toFixed(4) }}（对数几率）
            </p>
            <ul>
              <li v-for="v in m.factors" :key="v.key">
                {{ v.label }} = {{ v.value ?? '缺失（按缺失值分支处理）' }}：{{
                  v.contributionLogOdds.toFixed(4)
                }}（{{ v.direction }}；对数几率）
              </li>
            </ul>
          </div>
          <p class="hint">{{ decision.modelExplanation.caveat }}</p>
        </template>
        <p v-else class="hint">
          {{ decision.explanationUnavailable || '批量计划省略 SHAP，打开单管 AI 决策可查看。' }}
        </p>
      </details>
      <ul class="constraints">
        <li v-for="line in decision.constraints" :key="line">{{ line }}</li>
      </ul>
      <p class="hint">
        {{ decision.year }} 年 · 批次 {{ decision.batchId }} · 规则 v{{ decision.ruleVersion }} ·
        知识 v{{ decision.knowledgeVersion }} · 属性版本 {{ decision.sourceRevision }}
      </p>
      <p class="hint">
        评估时点 {{ decision.evaluatedAt || '见批次' }} · 建议生成 {{ decision.generatedAt }}
      </p>
    </details>

    <h4>如何验收</h4>
    <ul class="acceptance">
      <li v-for="line in decision.acceptance" :key="line">{{ line }}</li>
    </ul>

    <footer>
      <el-button v-if="canDispatch" type="primary" @click="$emit('draft', decision)">
        采纳建议，填写工单草稿
      </el-button>
      <span>确认处理人与时限后才会创建工单</span>
    </footer>
  </section>
</template>
<style scoped>
.decision-card {
  padding: 20px;
  border: 1px solid #c8dfdf;
  border-radius: 12px;
  background: #f5fbfb;
  color: #17333a;
  line-height: 1.65;
  overflow-wrap: anywhere;
}
.decision-card header {
  display: flex;
  gap: 16px;
  justify-content: space-between;
  align-items: flex-start;
}
.decision-card h3 {
  margin: 6px 0 4px;
  font-size: 18px;
  line-height: 1.4;
}
.decision-card .level { color: #0b5c63; }
.decision-card .conclusion {
  margin: 0 0 6px;
  font-size: 14px;
  color: #1f4d55;
}
.decision-card small {
  display: block;
  color: #5a7177;
}
.decision-card h4 { margin: 18px 0 6px; }
.decision-facts {
  display: flex;
  gap: 8px 20px;
  flex-wrap: wrap;
  font-size: 13px;
  color: #45636a;
}
.steps { margin: 0; padding-left: 20px; }
.steps li { margin: 3px 0; }
.decision-card details { margin-top: 14px; }
.decision-card summary {
  cursor: pointer;
  color: #176d72;
  min-height: 28px;
  font-weight: 600;
}
.nested { margin-top: 8px; }
.nested summary { font-weight: 500; }
.rules { margin: 6px 0 0; padding-left: 20px; }
.rules li { margin: 4px 0; }
.rules .score { margin-left: 8px; font-variant-numeric: tabular-nums; color: #0b5c63; }
.rules .note { margin-left: 8px; color: #6b7f84; font-size: 12px; }
.hint { color: #6b7f84; font-size: 12px; }
.mechanism { margin-top: 10px; }
.mechanism h5 { margin: 0 0 4px; font-size: 13px; color: #1f4d55; }
.mechanism ul { margin: 0; padding-left: 20px; }
.mechanism li { margin: 3px 0; font-size: 13px; }
.advice { margin: 6px 0; }
.alternatives {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
  margin-top: 8px;
}
.alternatives > div {
  padding: 12px;
  background: white;
  border: 1px solid #dbe5e7;
  border-radius: 8px;
}
.alternatives p { margin: 4px 0; }
.constraints { margin: 6px 0 0; padding-left: 20px; }
.acceptance { margin: 0; padding-left: 20px; }
.decision-card footer {
  margin-top: 20px;
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  align-items: center;
}
.decision-card footer span { font-size: 12px; color: #5a7177; }
@media (max-width: 700px) {
  .alternatives { grid-template-columns: 1fr; }
  .decision-card { padding: 12px; }
}
</style>