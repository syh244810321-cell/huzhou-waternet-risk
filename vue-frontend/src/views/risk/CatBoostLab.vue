<script setup lang="ts">
/**
 * CatBoost 实验台：风险评估页悬浮窗。
 *
 * 浏览器不直接执行 Python。本界面回放已冻结的 2024 训练流水线与内部验证结果，
 * 真实训练/测试命令见 docs/catboost-usage-and-scripts.md。
 */
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import {http,request} from '@/utils/request'
const validation=ref<any>(null),validationError=ref('')
onMounted(async()=>{try{validation.value=await request(http.get('/api/risk/product/validation'))}catch{validationError.value='本机模型验证报告暂不可用'}})
import CatBoostFlow from './CatBoostFlow.vue'
import {
  FEATURES_A, FEATURES_B_EXTRA, FORBIDDEN, MODEL, NESTED, OUTPUT_FILES,
  SCENARIOS, SCRIPTS, TRAIN_STAGES,
} from './catboostLabData'

type TabKey = 'train' | 'test' | 'result'

const activeTab = ref<TabKey>('train')
const principleVisible = ref(false)
const tabs: { key: TabKey; label: string }[] = [
  { key: 'train', label: '① 训练回放' },
  { key: 'test', label: '② 验证回放' },
  { key: 'result', label: '③ 历史结果' },
]

// ============== 训练回放 ==============
const trainStage = ref(-1)
const trainProgress = ref(0)
const trainRunning = ref(false)
const trainDone = ref(false)
const trainLogs = ref<string[]>([])
let token = 0

const currentTime = () => new Date().toLocaleTimeString('zh-CN', { hour12: false })
const wait = (ms: number) => new Promise((resolve) => window.setTimeout(resolve, ms))
const addLog = (line: string, bucket: { value: string[] }) => {
  bucket.value.push(line)
  if (bucket.value.length > 200) bucket.value.shift()
}

async function startTraining() {
  if (trainRunning.value) return
  const run = ++token
  trainRunning.value = true
  trainDone.value = false
  trainStage.value = 0
  trainProgress.value = 0
  trainLogs.value = []
  addLog(`[${currentTime()}] 启动训练 · ${MODEL.version}`, trainLogs)
  for (let i = 0; i < TRAIN_STAGES.length; i++) {
    if (run !== token) return
    trainStage.value = i
    const stage = TRAIN_STAGES[i]
    addLog(`[${currentTime()}] ${stage.name} …`, trainLogs)
    await wait(stage.duration)
    if (run !== token) return
    addLog(`[${currentTime()}] ✓ ${stage.detail}`, trainLogs)
    trainProgress.value = Math.round(((i + 1) / TRAIN_STAGES.length) * 100)
  }
  addLog(`[${currentTime()}] ✓ 模型已冻结：model-manifest.json（2025LabelsUsed=false）`, trainLogs)
  addLog(`[${currentTime()}] 完成 · 训练管段 ${MODEL.pipes}，阳性 ${MODEL.burstPipes}，阳性率 ${MODEL.fractionLabel}`, trainLogs)
  trainStage.value = TRAIN_STAGES.length
  trainDone.value = true
  trainRunning.value = false
}

function resetTraining() {
  token++
  trainRunning.value = false
  trainDone.value = false
  trainStage.value = -1
  trainProgress.value = 0
  trainLogs.value = []
}

// ============== 测试回放 ==============
const testRunning = ref(false)
const testDone = ref(false)
const testScenario = ref(-1)
const testProgress = ref(0)
const testLogs = ref<string[]>([])
let testToken = 0

const blendPrecision = computed(() => ((SCENARIOS[0].blend / 255) * 100).toFixed(1))
const blendRecall = computed(() => ((SCENARIOS[0].blend / MODEL.burstPipes) * 100).toFixed(1))
const lift = computed(() => Math.round((SCENARIOS[0].blend / SCENARIOS[0].baseline - 1) * 100))

async function startTesting() {
  if (testRunning.value) return
  const run = ++testToken
  testRunning.value = true
  testDone.value = false
  testScenario.value = 0
  testProgress.value = 0
  testLogs.value = []
  addLog(`[${currentTime()}] 启动内部验证 · 固定名额 K = ceil(1458 × 3.444%) = 51 条/折`, testLogs)
  for (let i = 0; i < SCENARIOS.length; i++) {
    if (run !== testToken) return
    testScenario.value = i
    const row = SCENARIOS[i]
    addLog(`[${currentTime()}] ${row.name} · ${row.seed} · 5 折训练/验证拆分 …`, testLogs)
    await wait(1100 + i * 250)
    if (run !== testToken) return
    addLog(
      `[${currentTime()}] ✓ 融合命中 ${row.blend} 条 · 逻辑回归 ${row.baseline} 条 · CatBoost A ${row.catA} · B ${row.catB}`,
      testLogs,
    )
    testProgress.value = Math.round(((i + 1) / SCENARIOS.length) * 100)
  }
  addLog(`[${currentTime()}] 汇总：报出 ${255} 条，融合命中 ${SCENARIOS[0].blend} 条，精确率 ${blendPrecision.value}%`, testLogs)
  addLog(`[${currentTime()}] 注意：这是 2024 同源构造标签的内部验证，不是 2025 年真实准确率`, testLogs)
  testScenario.value = SCENARIOS.length
  testDone.value = true
  testRunning.value = false
}

function resetTesting() {
  testToken++
  testRunning.value = false
  testDone.value = false
  testScenario.value = -1
  testProgress.value = 0
  testLogs.value = []
}

onBeforeUnmount(() => {
  token++
  testToken++
})

const barWidth = (value: number | null, max = 50) => `${Math.min(100, ((value ?? 0) / max) * 100)}%`
</script>

<template>
 <section class="actual-validation"><h3>当前冻结模型 · 实际验证报告</h3><template v-if="validation"><p>道路分组：5折外层＋3折内层；仅使用2024构造样例。阳性 {{ validation.calibration.positive }} / {{ validation.calibration.rows }}。</p><p>Brier {{ validation.calibration.calibrated.brier.toFixed(5) }}（固定发生率基线 {{ validation.calibration.constantPrevalenceBaseline.brier.toFixed(5) }}） · ROC AUC {{ validation.calibration.calibrated.rocAuc.toFixed(3) }} · AP {{ validation.calibration.calibrated.averagePrecision.toFixed(3) }}</p><p>内部校准{{ validation.calibration.enabled?'已通过基线门槛':'未通过，禁用概率展示' }}。独立年度验证：{{ validation.externalValidation.reason }}。</p><details><summary>校准可靠性分箱</summary><table><thead><tr><th>样本</th><th>平均估计</th><th>观测发生率</th></tr></thead><tbody><tr v-for="(b,i) in validation.calibration.reliability" :key="i"><td>{{ b.n }}</td><td>{{ (100*b.meanEstimate).toFixed(2) }}%</td><td>{{ (100*b.observedRate).toFixed(2) }}%</td></tr></tbody></table></details></template><p v-else>{{ validationError || '正在读取本机验证报告…' }}</p></section>

  <div class="lab">
    <header class="lab-head">
      <div>
        <div class="lab-tag">离线实验台 · 2024-only · 实验回放</div>
        <h3>CatBoost 历史实验回放</h3>
        <p>本页播放已有实验记录，不会执行训练、预测或写入模型。排序分不是爆管概率。</p>
      </div>
      <button class="btn-principle" @click="principleVisible = true">🧭 原理展示</button>
    </header>

    <div class="kpis">
      <div class="kpi"><span>训练管段</span><b>{{ MODEL.pipes.toLocaleString('zh-CN') }}</b><small>2024 属性表</small></div>
      <div class="kpi"><span>爆管管段</span><b>{{ MODEL.burstPipes }}</b><small>{{ MODEL.events }} 条事件</small></div>
      <div class="kpi"><span>阳性率</span><b>{{ MODEL.fractionLabel }}</b><small>类别极不平衡</small></div>
      <div class="kpi"><span>固定巡检名额</span><b>{{ MODEL.fixedQuota }}</b><small>ceil(N × 3.444%)</small></div>
    </div>

    <div class="tabs">
      <button
        v-for="t in tabs"
        :key="t.key"
        class="tab"
        :class="{ active: activeTab === t.key }"
        @click="activeTab = t.key"
      >
        {{ t.label }}
      </button>
    </div>

    <!-- ================= 训练 ================= -->
    <section v-if="activeTab === 'train'" class="pane train-pane">
      <div class="card config-card">
        <h4>训练配置</h4>
        <dl class="kv">
          <div><dt>模型版本</dt><dd><code>{{ MODEL.version }}</code></dd></div>
          <div><dt>训练数据</dt><dd>7,288 条管段 + 262 条 2024 事件</dd></div>
          <div><dt>标签</dt><dd>该管段 2024 年是否至少爆管一次（0/1）</dd></div>
          <div><dt>模型 A</dt><dd>13 个静态属性 · weight = {{ MODEL.baseWeight }}</dd></div>
          <div><dt>模型 B</dt><dd>16 个属性 · weight ≈ {{ MODEL.staticWeight }}</dd></div>
          <div><dt>冻结机制</dt><dd>模型/脚本/输入 SHA-256，2025LabelsUsed=false</dd></div>
        </dl>

        <h5>模型 A 输入（13）</h5>
        <div class="chips">
          <span v-for="f in FEATURES_A" :key="f">{{ f }}</span>
        </div>
        <h5>模型 B 额外输入（+3）</h5>
        <div class="chips">
          <span v-for="f in FEATURES_B_EXTRA" :key="f" class="chip-extra">{{ f }}</span>
        </div>

        <h5>超参数</h5>
        <table class="mini-table">
          <thead><tr><th>参数</th><th>取值</th><th>作用</th></tr></thead>
          <tbody>
            <tr v-for="row in MODEL.hyper" :key="row[0]">
              <td><code>{{ row[0] }}</code></td><td>{{ row[1] }}</td><td>{{ row[2] }}</td>
            </tr>
          </tbody>
        </table>
        <p class="hint">此界面回放训练流水线与冻结参数；真实训练请执行 <code>python tools/pipe_burst_forecast_v2.py train</code>。</p>
      </div>

      <div class="card run-card">
        <div class="card-head">
          <h4>训练过程</h4>
          <span class="pct">{{ trainProgress }}%</span>
        </div>
        <div class="progress"><i :style="{ width: trainProgress + '%' }" /></div>
        <ul class="stages">
          <li
            v-for="(s, i) in TRAIN_STAGES"
            :key="s.name"
            :class="{ done: i < trainStage || trainDone, running: i === trainStage && trainRunning }"
          >
            <span class="stage-icon">{{ i < trainStage || trainDone ? '✓' : i === trainStage && trainRunning ? '…' : '○' }}</span>
            <div><b>{{ s.name }}</b><small>{{ s.detail }}</small></div>
          </li>
        </ul>
        <div class="actions">
          <button class="btn-primary" :disabled="trainRunning" @click="startTraining">
            {{ trainRunning ? '回放中…' : trainDone ? '再次回放' : '▶ 回放训练过程' }}
          </button>
          <button class="btn-ghost" :disabled="trainRunning" @click="resetTraining">重置</button>
        </div>
        <pre class="log">{{ trainLogs.length ? trainLogs.join('\n') : '等待开始训练…' }}</pre>
        <div v-if="trainDone" class="result-strip">
          <span>✓ 训练流程回放完成</span><span>7288 条</span><span>阳性 251</span><span>历史冻结记录</span>
        </div>
      </div>
    </section>

    <!-- ================= 测试 ================= -->
    <section v-if="activeTab === 'test'" class="pane test-pane">
      <div class="card config-card">
        <h4>测试设置</h4>
        <dl class="kv">
          <div><dt>验证方式</dt><dd>5 折分层交叉验证 / 重复种子 / 按道路分组</dd></div>
          <div><dt>每折验证集</dt><dd>{{ MODEL.foldRows }} 条，报出 {{ MODEL.foldQuota }} 条</dd></div>
          <div><dt>主指标</dt><dd>固定名额命中数 hits@K</dd></div>
          <div><dt>辅助指标</dt><dd>精确率、召回率、前 10% 命中、AP</dd></div>
          <div><dt>对照</dt><dd>逻辑回归基线（同名额）</dd></div>
          <div><dt>数据边界</dt><dd>只用 2024 标签，2025 标签不参与</dd></div>
        </dl>
        <h5>本轮场景</h5>
        <table class="mini-table">
          <thead><tr><th>场景</th><th>划分</th><th>基线</th><th>融合</th></tr></thead>
          <tbody>
            <tr v-for="row in SCENARIOS" :key="row.name + row.seed">
              <td>{{ row.name }}</td><td>{{ row.seed }}</td><td>{{ row.baseline }}</td><td><b>{{ row.blend }}</b></td>
            </tr>
          </tbody>
        </table>
        <p class="hint">主指标不使用总体准确率：全部判“不爆管”也有 96.56%，但找不到任何爆管管段。</p>
      </div>

      <div class="card run-card">
        <div class="card-head">
          <h4>测试过程</h4>
          <span class="pct">{{ testProgress }}%</span>
        </div>
        <div class="progress progress-green"><i :style="{ width: testProgress + '%' }" /></div>
        <ul class="stages">
          <li
            v-for="(s, i) in SCENARIOS"
            :key="s.name + s.seed"
            :class="{ done: i < testScenario || testDone, running: i === testScenario && testRunning }"
          >
            <span class="stage-icon">{{ i < testScenario || testDone ? '✓' : i === testScenario && testRunning ? '…' : '○' }}</span>
            <div><b>{{ s.name }} · {{ s.seed }}</b><small>融合命中 {{ s.blend }} · 基线 {{ s.baseline }}</small></div>
          </li>
        </ul>
        <div class="actions">
          <button class="btn-primary btn-green" :disabled="testRunning" @click="startTesting">
            {{ testRunning ? '回放中…' : testDone ? '再次回放' : '▶ 回放验证过程' }}
          </button>
          <button class="btn-ghost" :disabled="testRunning" @click="resetTesting">重置</button>
          <button class="btn-link" v-if="testDone" @click="activeTab = 'result'">查看测试结果 →</button>
        </div>
        <pre class="log">{{ testLogs.length ? testLogs.join('\n') : '等待开始测试…' }}</pre>
      </div>
    </section>

    <!-- ================= 测试结果 ================= -->
    <section v-if="activeTab === 'result'" class="pane result-pane">
      <div class="kpis kpis-small">
        <div class="kpi"><span>融合命中</span><b>{{ SCENARIOS[0].blend }}</b><small>五折合计</small></div>
        <div class="kpi"><span>报出条数</span><b>255</b><small>51 × 5 折</small></div>
        <div class="kpi"><span>精确率</span><b>{{ blendPrecision }}%</b><small>48 ÷ 255</small></div>
        <div class="kpi"><span>召回率</span><b>{{ blendRecall }}%</b><small>48 ÷ 251</small></div>
        <div class="kpi"><span>对比基线</span><b class="up">+{{ lift }}%</b><small>35 → 48</small></div>
      </div>

      <div class="card">
        <div class="card-head"><h4>多次内部验证 · 固定名额命中</h4><span class="badge">已冻结结果</span></div>
        <table class="result-table">
          <thead>
            <tr><th>验证方式</th><th>划分</th><th>逻辑回归</th><th>CatBoost A</th><th>CatBoost B</th><th>等权融合</th><th>融合命中条</th></tr>
          </thead>
          <tbody>
            <tr v-for="row in SCENARIOS" :key="row.name + row.seed">
              <td>{{ row.name }}<small class="cell-note">{{ row.note }}</small></td>
              <td>{{ row.seed }}</td>
              <td>{{ row.baseline }}</td>
              <td>{{ row.catA ?? '—' }}</td>
              <td>{{ row.catB ?? '—' }}</td>
              <td><b>{{ row.blend }}</b></td>
              <td class="bar-cell">
                <div class="bar"><i :style="{ width: barWidth(row.blend) }" /><em :style="{ width: barWidth(row.baseline) }" /></div>
              </td>
            </tr>
            <tr class="nested-row">
              <td>嵌套 5×3 外层评估<small class="cell-note">内层选模型，外层只评估</small></td>
              <td>20260928</td>
              <td>{{ NESTED.baseline }}</td>
              <td>{{ NESTED.catA }}</td>
              <td>{{ NESTED.catB }}</td>
              <td><b>{{ NESTED.selected }}</b></td>
              <td class="bar-cell"><div class="bar"><i :style="{ width: barWidth(NESTED.selected) }" /><em :style="{ width: barWidth(NESTED.baseline) }" /></div></td>
            </tr>
          </tbody>
        </table>
        <div class="legend-line"><i class="lg-blend" />融合命中 <i class="lg-base" />逻辑回归基线</div>
      </div>

      <div class="result-grid">
        <div class="card">
          <h4>怎么正确读结果</h4>
          <ul class="notes">
            <li>这是 2024 同源构造标签的<strong>内部验证</strong>，不是 2025 年真实准确率。</li>
            <li>48 / 44 / 43 / 41 是<strong>五折合计命中条数</strong>，不是百分比；报出总数约 255 条。</li>
            <li>48 那组是探索性结果：融合权重在看到逐折结果后确定，偏乐观；44 / 43 / 41 更接近稳定性证据。</li>
            <li>按道路分组仍为 41 对 31，说明提升不完全来自记住某些道路。</li>
            <li>分数未做概率校准，输出列名为 <code>model_score_not_calibrated_probability</code>。</li>
          </ul>
        </div>
        <div class="card">
          <h4>产物与脚本</h4>
          <ul class="files">
            <li v-for="f in OUTPUT_FILES" :key="f"><code>{{ f }}</code></li>
          </ul>
          <h5>对应脚本</h5>
          <ul class="scripts">
            <li v-for="s in SCRIPTS.filter((x) => x.role !== '数据/特征')" :key="s.path">
              <span class="role" :class="'role-' + s.role">{{ s.role }}</span><code>{{ s.path }}</code>
            </li>
          </ul>
          <p class="hint">完整清单见 <code>docs/catboost-usage-and-scripts.md</code>。</p>
        </div>
      </div>

      <div class="card">
        <h4>禁止进入模型的字段（防止答案泄漏）</h4>
        <div class="forbidden">
          <div v-for="f in FORBIDDEN" :key="f[0]"><code>{{ f[0] }}</code><span>{{ f[1] }}</span></div>
        </div>
      </div>
    </section>

    <!-- ================= 原理展示 ================= -->
    <el-dialog
      v-model="principleVisible"
      title="CatBoost 工作原理"
      width="min(1180px, 96vw)"
      top="4vh"
      append-to-body
      destroy-on-close
      class="principle-dialog"
    >
      <CatBoostFlow />
    </el-dialog>
  </div>
</template>

<style scoped>
.lab { color: #1f2937; font-size: 13px; }
.lab-head {
  display: flex; align-items: flex-start; justify-content: space-between; gap: 16px;
  padding: 14px 18px; border-radius: 10px;
  background: linear-gradient(115deg, #0f172a 0%, #1e3a8a 58%, #1d4ed8 100%);
  color: #fff;
}
.lab-tag {
  display: inline-block; padding: 2px 8px; border-radius: 999px;
  background: rgba(255, 255, 255, 0.16); font-size: 11px; letter-spacing: 0.4px;
}
.lab-head h3 { margin: 7px 0 3px; font-size: 19px; }
.lab-head p { margin: 0; font-size: 12px; color: #dbeafe; }
.btn-principle {
  flex: none; padding: 8px 16px; border-radius: 8px; cursor: pointer;
  border: 1px solid rgba(255, 255, 255, 0.55); background: rgba(255, 255, 255, 0.12);
  color: #fff; font-size: 13px; font-weight: 600;
}
.btn-principle:hover { background: rgba(255, 255, 255, 0.24); }

.kpis { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 10px; margin: 12px 0; }
.kpis-small { grid-template-columns: repeat(5, minmax(0, 1fr)); }
.kpi {
  background: #f8fafc; border: 1px solid #e2e8f0; border-radius: 9px;
  padding: 10px 12px; display: flex; flex-direction: column; gap: 2px;
}
.kpi span { font-size: 11.5px; color: #64748b; }
.kpi b { font-size: 21px; color: #0f172a; line-height: 1.2; }
.kpi small { font-size: 11px; color: #94a3b8; }
.kpi b.up { color: #059669; }

.tabs { display: flex; gap: 6px; border-bottom: 1px solid #e2e8f0; margin-bottom: 12px; }
.tab {
  border: none; background: none; cursor: pointer; padding: 9px 16px;
  font-size: 13px; color: #64748b; border-bottom: 2px solid transparent; font-weight: 600;
}
.tab:hover { color: #2563eb; }
.tab.active { color: #2563eb; border-bottom-color: #2563eb; background: #eff6ff; border-radius: 8px 8px 0 0; }

.pane { animation: fade 0.2s ease; }
@keyframes fade { from { opacity: 0; transform: translateY(4px); } to { opacity: 1; transform: none; } }
.train-pane, .test-pane { display: grid; grid-template-columns: minmax(0, 1.08fr) minmax(0, 1fr); gap: 12px; align-items: start; }
.result-pane { display: flex; flex-direction: column; gap: 12px; }
.result-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; }

.card { background: #fff; border: 1px solid #e2e8f0; border-radius: 10px; padding: 14px; }
.card h4 { margin: 0 0 10px; font-size: 14px; color: #0f172a; }
.card h5 { margin: 14px 0 7px; font-size: 12.5px; color: #334155; }
.card-head { display: flex; align-items: center; justify-content: space-between; margin-bottom: 10px; }
.card-head h4 { margin: 0; }
.pct { font-size: 12px; color: #2563eb; font-weight: 700; }
.badge { font-size: 11px; color: #1d4ed8; background: #dbeafe; padding: 2px 8px; border-radius: 999px; }

.kv { margin: 0; display: flex; flex-direction: column; gap: 6px; }
.kv div { display: flex; gap: 10px; }
.kv dt { flex: none; width: 74px; color: #64748b; }
.kv dd { margin: 0; color: #1f2937; }

.chips { display: flex; flex-wrap: wrap; gap: 5px; }
.chips span { font-size: 11.5px; padding: 2px 7px; border-radius: 5px; background: #eff6ff; color: #1d4ed8; }
.chips .chip-extra { background: #ecfdf5; color: #047857; }

.mini-table, .result-table { width: 100%; border-collapse: collapse; font-size: 12px; }
.mini-table th, .mini-table td, .result-table th, .result-table td {
  padding: 6px 8px; border-bottom: 1px solid #eef2f7; text-align: left; vertical-align: top;
}
.mini-table th, .result-table th { color: #64748b; font-weight: 600; background: #f8fafc; }
.mini-table code { font-size: 11.5px; color: #1e40af; }
.result-table tbody tr:hover { background: #f8fbff; }
.result-table .nested-row { background: #f8fafc; }
.cell-note { display: block; color: #94a3b8; font-size: 10.5px; margin-top: 2px; }

.progress { height: 7px; border-radius: 999px; background: #e2e8f0; overflow: hidden; margin-bottom: 12px; }
.progress i { display: block; height: 100%; background: linear-gradient(90deg, #2563eb, #60a5fa); transition: width 0.35s ease; }
.progress-green i { background: linear-gradient(90deg, #059669, #34d399); }

.stages { list-style: none; margin: 0 0 12px; padding: 0; display: flex; flex-direction: column; gap: 7px; }
.stages li {
  display: flex; gap: 9px; padding: 7px 9px; border-radius: 7px;
  background: #f8fafc; border: 1px solid transparent; color: #94a3b8; transition: all 0.2s;
}
.stages li b { display: block; font-size: 12.5px; font-weight: 600; }
.stages li small { display: block; font-size: 11px; margin-top: 1px; }
.stage-icon { flex: none; width: 16px; text-align: center; font-weight: 700; }
.stages li.running { background: #eff6ff; border-color: #bfdbfe; color: #1d4ed8; }
.stages li.done { background: #f0fdf4; border-color: #bbf7d0; color: #047857; }
.stages li.done b { color: #065f46; }
.stages li.done small { color: #059669; }

.actions { display: flex; align-items: center; gap: 10px; margin-bottom: 10px; }
.btn-primary {
  padding: 8px 18px; border-radius: 8px; border: none; cursor: pointer;
  background: #2563eb; color: #fff; font-size: 13px; font-weight: 600;
}
.btn-primary:hover:not(:disabled) { background: #1d4ed8; }
.btn-primary:disabled { opacity: 0.6; cursor: not-allowed; }
.btn-primary.btn-green { background: #059669; }
.btn-primary.btn-green:hover:not(:disabled) { background: #047857; }
.btn-ghost {
  padding: 7px 14px; border-radius: 8px; cursor: pointer;
  border: 1px solid #cbd5e1; background: #fff; color: #475569; font-size: 12.5px;
}
.btn-ghost:disabled { opacity: 0.5; cursor: not-allowed; }
.btn-link { background: none; border: none; color: #2563eb; cursor: pointer; font-size: 12.5px; padding: 0; }
.btn-link:hover { text-decoration: underline; }

.log {
  margin: 0; padding: 10px 12px; border-radius: 8px; background: #0b1220;
  color: #cbd5e1; font-family: Consolas, 'Courier New', monospace; font-size: 11.5px;
  line-height: 1.7; max-height: 190px; overflow: auto; white-space: pre-wrap;
}
.result-strip {
  display: flex; flex-wrap: wrap; gap: 8px; margin-top: 10px;
  padding-top: 10px; border-top: 1px dashed #e2e8f0;
}
.result-strip span {
  font-size: 11.5px; padding: 3px 9px; border-radius: 999px;
  background: #ecfdf5; color: #047857; border: 1px solid #bbf7d0;
}

.bar-cell { width: 180px; }
.bar { display: flex; flex-direction: column; gap: 2px; }
.bar i { display: block; height: 5px; border-radius: 999px; background: #2563eb; }
.bar em { display: block; height: 5px; border-radius: 999px; background: #f59e0b; }
.legend-line { display: flex; align-items: center; gap: 5px; margin-top: 10px; font-size: 11px; color: #64748b; }
.legend-line i { display: inline-block; width: 14px; height: 6px; border-radius: 3px; }
.legend-line .lg-blend { background: #2563eb; }
.legend-line .lg-base { background: #f59e0b; margin-left: 10px; }

.notes, .files, .scripts { margin: 0; padding-left: 16px; font-size: 12px; line-height: 1.75; color: #475569; }
.files { padding-left: 14px; }
.files code { font-size: 11px; color: #1e40af; word-break: break-all; }
.scripts { list-style: none; padding: 0; display: flex; flex-direction: column; gap: 6px; }
.scripts li { display: flex; align-items: center; gap: 7px; }
.scripts code { font-size: 11px; color: #1e40af; word-break: break-all; }
.role { flex: none; font-size: 10px; padding: 1px 6px; border-radius: 4px; background: #e0e7ff; color: #3730a3; }
.role-测试 { background: #dcfce7; color: #166534; }
.role-预测 { background: #fef3c7; color: #92400e; }
.role-评估 { background: #fee2e2; color: #991b1b; }

.forbidden { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 6px 16px; }
.forbidden div { display: flex; gap: 8px; font-size: 11.5px; }
.forbidden code { flex: none; color: #b91c1c; background: #fef2f2; padding: 1px 5px; border-radius: 4px; }
.forbidden span { color: #64748b; }
.hint { margin: 10px 0 0; font-size: 11.5px; color: #64748b; line-height: 1.6; }
.hint code { color: #1e40af; background: #eff6ff; padding: 1px 4px; border-radius: 3px; word-break: break-all; }

@media (max-width: 1080px) {
  .train-pane, .test-pane { grid-template-columns: 1fr; }
  .kpis-small { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .result-grid { grid-template-columns: 1fr; }
  .forbidden { grid-template-columns: 1fr; }
}
</style>
<style scoped>.actual-validation{padding:16px;background:#eff8f7;border:1px solid #cce3e0;border-radius:10px;margin-bottom:16px}.actual-validation th,.actual-validation td{padding:5px 16px;text-align:right}</style>
