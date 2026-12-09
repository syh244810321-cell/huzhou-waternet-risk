<script setup lang="ts">
/**
 * CatBoost 工作原理流程图（纯 SVG，无外部依赖）。
 * 用于风险评估页 CatBoost 实验台的「原理展示」弹窗。
 */
const mechanisms = [
  {
    title: '有序目标统计',
    body: '类别列（管材、接口、地质）不再手工独热编码，而是统计“该类别历史样本的爆管比例”。统计只使用排在当前样本前面的训练样本，避免把自身标签算进去。',
    color: '#2563eb',
  },
  {
    title: 'Ordered Boosting',
    body: '随机排列样本，每条样本的残差只用排在它前面的样本估计，减少小样本下的预测偏移；代价是训练更慢，本数据量可以承受。',
    color: '#059669',
  },
  {
    title: '对称树 + 浅树',
    body: '同一层所有节点共用分裂条件，深度固定为 4（最多 16 个叶子）。树更“规矩”，不容易长出一条只服务个别管段的偏僻分支。',
    color: '#d97706',
  },
  {
    title: '类别权重',
    body: '阳性只占 3.444%。模型 B 给阳性损失乘 w≈5.295，做温和倾斜；模型 A 不加权。两个模型一个保守、一个敏感。',
    color: '#7c3aed',
  },
]
</script>

<template>
  <div class="flow-wrap">
    <svg class="flow-svg" viewBox="0 0 1120 690" role="img" aria-label="CatBoost 年度预测工作原理流程图">
      <defs>
        <marker id="arrow" markerWidth="10" markerHeight="8" refX="9" refY="4" orient="auto">
          <path d="M0,0 L10,4 L0,8 z" fill="#94a3b8" />
        </marker>
        <linearGradient id="bandBlue" x1="0" y1="0" x2="1" y2="0">
          <stop offset="0%" stop-color="#eff6ff" />
          <stop offset="100%" stop-color="#f8fbff" />
        </linearGradient>
        <linearGradient id="bandGreen" x1="0" y1="0" x2="1" y2="0">
          <stop offset="0%" stop-color="#ecfdf5" />
          <stop offset="100%" stop-color="#f8fffc" />
        </linearGradient>
      </defs>

      <!-- 分区标题 -->
      <text x="24" y="26" class="sec-title">① 训练：2024 数据 → 两个小模型</text>
      <text x="24" y="286" class="sec-title">② 预测：两个分数 → 一份巡检名单</text>
      <text x="24" y="512" class="sec-title">③ 单次提升：180 棵浅树接力纠错</text>

      <!-- 训练分区底色 -->
      <rect x="16" y="36" width="1088" height="226" rx="12" fill="url(#bandBlue)" stroke="#dbeafe" />
      <rect x="16" y="296" width="1088" height="188" rx="12" fill="url(#bandGreen)" stroke="#d1fae5" />
      <rect x="16" y="522" width="1088" height="152" rx="12" fill="#f8fafc" stroke="#e2e8f0" />

      <!-- ① 训练 -->
      <rect x="40" y="62" width="168" height="78" rx="9" class="box box-blue" />
      <text x="124" y="90" text-anchor="middle" class="t-main">2024 管段属性</text>
      <text x="124" y="111" text-anchor="middle" class="t-sub">7,288 条 · 43 列</text>
      <text x="124" y="129" text-anchor="middle" class="t-mini">DemoPipes属性数据.xlsx</text>

      <rect x="40" y="168" width="168" height="72" rx="9" class="box box-blue" />
      <text x="124" y="194" text-anchor="middle" class="t-main">2024 爆管记录</text>
      <text x="124" y="215" text-anchor="middle" class="t-sub">262 条事件 · 251 条管段</text>
      <text x="124" y="231" text-anchor="middle" class="t-mini">历史爆管记录_2024</text>

      <rect x="254" y="168" width="118" height="72" rx="9" class="box box-green" />
      <text x="313" y="194" text-anchor="middle" class="t-main">标签 y</text>
      <text x="313" y="215" text-anchor="middle" class="t-sub">0 / 1</text>
      <text x="313" y="231" text-anchor="middle" class="t-mini">是否至少爆一次</text>

      <rect x="418" y="62" width="176" height="78" rx="9" class="box box-blue" />
      <text x="506" y="88" text-anchor="middle" class="t-main">特征 A · 13 项</text>
      <text x="506" y="109" text-anchor="middle" class="t-sub">4 数值 + 9 类别</text>
      <text x="506" y="127" text-anchor="middle" class="t-mini">原逻辑回归同款字段</text>

      <rect x="418" y="162" width="176" height="84" rx="9" class="box box-blue" />
      <text x="506" y="188" text-anchor="middle" class="t-main">特征 B · 16 项</text>
      <text x="506" y="209" text-anchor="middle" class="t-sub">A + QDMS / ZDMS / ISSUB</text>
      <text x="506" y="227" text-anchor="middle" class="t-mini">两端埋深 + 是否支管</text>

      <rect x="640" y="56" width="204" height="90" rx="10" class="box box-purple" />
      <text x="742" y="82" text-anchor="middle" class="t-main">CatBoost A</text>
      <text x="742" y="103" text-anchor="middle" class="t-sub">weight = 1.0（自然分布）</text>
      <text x="742" y="122" text-anchor="middle" class="t-mini">180 棵 · depth 4 · lr 0.04</text>
      <text x="742" y="138" text-anchor="middle" class="t-mini">Ordered · L2 = 10</text>

      <rect x="640" y="158" width="204" height="92" rx="10" class="box box-purple" />
      <text x="742" y="184" text-anchor="middle" class="t-main">CatBoost B</text>
      <text x="742" y="205" text-anchor="middle" class="t-sub">weight ≈ 5.295（温和倾斜）</text>
      <text x="742" y="224" text-anchor="middle" class="t-mini">180 棵 · depth 4 · lr 0.04</text>
      <text x="742" y="240" text-anchor="middle" class="t-mini">Ordered · L2 = 10</text>

      <rect x="892" y="106" width="188" height="94" rx="10" class="box box-amber" />
      <text x="986" y="132" text-anchor="middle" class="t-main">训练前两道闸门</text>
      <text x="986" y="153" text-anchor="middle" class="t-sub">① 溯源校验</text>
      <text x="986" y="171" text-anchor="middle" class="t-mini">事故次数必须逐管等于 ACCID</text>
      <text x="986" y="189" text-anchor="middle" class="t-mini">② 字段白名单断言</text>

      <!-- 训练箭头 -->
      <path d="M208 101 H418" class="arrow" marker-end="url(#arrow)" />
      <path d="M208 204 H254" class="arrow" marker-end="url(#arrow)" />
      <path d="M372 204 H418" class="arrow" marker-end="url(#arrow)" />
      <path d="M594 101 H640" class="arrow" marker-end="url(#arrow)" />
      <path d="M594 204 H640" class="arrow" marker-end="url(#arrow)" />
      <path d="M844 101 C870 101 868 120 892 128" class="arrow" marker-end="url(#arrow)" />
      <path d="M844 204 C870 204 868 188 892 178" class="arrow" marker-end="url(#arrow)" />

      <!-- ② 预测 -->
      <rect x="40" y="322" width="150" height="66" rx="9" class="box box-purple" />
      <text x="115" y="348" text-anchor="middle" class="t-main">模型 A 分数</text>
      <text x="115" y="369" text-anchor="middle" class="t-mini">predict_proba[:, 1]</text>

      <rect x="40" y="404" width="150" height="66" rx="9" class="box box-purple" />
      <text x="115" y="430" text-anchor="middle" class="t-main">模型 B 分数</text>
      <text x="115" y="451" text-anchor="middle" class="t-mini">predict_proba[:, 1]</text>

      <rect x="238" y="362" width="176" height="70" rx="9" class="box box-green" />
      <text x="326" y="388" text-anchor="middle" class="t-main">批内百分位排名</text>
      <text x="326" y="409" text-anchor="middle" class="t-mini">rank / N → 0 ~ 1</text>
      <text x="326" y="425" text-anchor="middle" class="t-mini">只看“排得多靠前”</text>

      <rect x="462" y="362" width="176" height="70" rx="9" class="box box-green" />
      <text x="550" y="388" text-anchor="middle" class="t-main">等权平均融合</text>
      <text x="550" y="409" text-anchor="middle" class="t-mini">(rankA + rankB) / 2N</text>
      <text x="550" y="425" text-anchor="middle" class="t-mini">两个模型各占一半票</text>

      <rect x="686" y="362" width="176" height="70" rx="9" class="box box-amber" />
      <text x="774" y="388" text-anchor="middle" class="t-main">固定巡检名额</text>
      <text x="774" y="409" text-anchor="middle" class="t-mini">K = ceil(N × 3.444%)</text>
      <text x="774" y="425" text-anchor="middle" class="t-mini">7,288 → 251 条</text>

      <rect x="910" y="362" width="170" height="70" rx="9" class="box box-amber" />
      <text x="995" y="388" text-anchor="middle" class="t-main">输出名单 CSV</text>
      <text x="995" y="409" text-anchor="middle" class="t-mini">rank + 排序分</text>
      <text x="995" y="425" text-anchor="middle" class="t-mini">predicted_burst = true</text>

      <path d="M190 355 C214 355 214 385 238 390" class="arrow" marker-end="url(#arrow)" />
      <path d="M190 437 C214 437 214 412 238 407" class="arrow" marker-end="url(#arrow)" />
      <path d="M414 397 H462" class="arrow" marker-end="url(#arrow)" />
      <path d="M638 397 H686" class="arrow" marker-end="url(#arrow)" />
      <path d="M862 397 H910" class="arrow" marker-end="url(#arrow)" />
      <text x="115" y="489" class="t-mini" text-anchor="middle">分数不是爆管概率</text>
      <text x="326" y="452" class="t-mini" text-anchor="middle">整批输入必须完整</text>

      <!-- ③ 梯度提升循环 -->
      <rect x="40" y="554" width="132" height="62" rx="9" class="box box-slate" />
      <text x="106" y="580" text-anchor="middle" class="t-main">初始分数 F₀</text>
      <text x="106" y="600" text-anchor="middle" class="t-mini">全部样本的起点</text>

      <rect x="220" y="554" width="150" height="62" rx="9" class="box box-slate" />
      <text x="295" y="580" text-anchor="middle" class="t-main">计算残差 / 梯度</text>
      <text x="295" y="600" text-anchor="middle" class="t-mini">Logloss 还差多少</text>

      <rect x="418" y="554" width="160" height="62" rx="9" class="box box-purple" />
      <text x="498" y="580" text-anchor="middle" class="t-main">拟合第 m 棵浅树</text>
      <text x="498" y="600" text-anchor="middle" class="t-mini">对称树 · 最多 16 叶</text>

      <rect x="626" y="554" width="160" height="62" rx="9" class="box box-slate" />
      <text x="706" y="580" text-anchor="middle" class="t-main">Fₘ = Fₘ₋₁ + η·树</text>
      <text x="706" y="600" text-anchor="middle" class="t-mini">学习率 η = 0.04</text>

      <rect x="834" y="554" width="150" height="62" rx="9" class="box box-green" />
      <text x="909" y="580" text-anchor="middle" class="t-main">累计 180 棵</text>
      <text x="909" y="600" text-anchor="middle" class="t-mini">输出阳性分数</text>

      <path d="M172 585 H220" class="arrow" marker-end="url(#arrow)" />
      <path d="M370 585 H418" class="arrow" marker-end="url(#arrow)" />
      <path d="M578 585 H626" class="arrow" marker-end="url(#arrow)" />
      <path d="M786 585 H834" class="arrow" marker-end="url(#arrow)" />
      <path d="M909 616 C909 648 295 652 295 616" class="arrow arrow-dash" marker-end="url(#arrow)" />
      <text x="640" y="654" class="t-mini" text-anchor="middle">回到残差，继续下一棵树（最多 180 次）</text>

      <!-- 数字徽标 -->
      <circle cx="106" cy="671" r="3" fill="#cbd5e1" />
      <text x="120" y="676" class="t-mini">示例：阳性率 3.444%，7,288 条 → 251 条；每折 1,458 条 → 51 条</text>
    </svg>

    <div class="mech-grid">
      <div v-for="m in mechanisms" :key="m.title" class="mech-card" :style="{ borderTopColor: m.color }">
        <h4 :style="{ color: m.color }">{{ m.title }}</h4>
        <p>{{ m.body }}</p>
      </div>
    </div>

    <div class="flow-note">
      <b>一句话：</b>CatBoost 在这里做的是“给下一年管段排队”，不是“算爆管概率”。两个小模型各排一次，名次取平均，按巡检名额取前
      <code>ceil(N × 3.444%)</code> 条。流程图中的结果均来自 2024 年同源构造标签的内部验证，2025 年数据只用于最终检验。
    </div>
  </div>
</template>

<style scoped>
.flow-wrap { color: #1f2937; max-height: 72vh; overflow: auto; }
.flow-svg { width: 100%; min-width: 900px; height: auto; display: block; }
.sec-title { font-size: 15px; font-weight: 700; fill: #0f172a; }
.box { stroke-width: 1; }
.box-blue { fill: #fff; stroke: #bfdbfe; }
.box-green { fill: #fff; stroke: #a7f3d0; }
.box-purple { fill: #fff; stroke: #ddd6fe; }
.box-amber { fill: #fff; stroke: #fde68a; }
.box-slate { fill: #fff; stroke: #cbd5e1; }
.t-main { font-size: 13px; font-weight: 700; fill: #0f172a; }
.t-sub { font-size: 11.5px; fill: #334155; }
.t-mini { font-size: 10.5px; fill: #64748b; }
.arrow { fill: none; stroke: #94a3b8; stroke-width: 1.6; }
.arrow-dash { stroke-dasharray: 5 4; }

.mech-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 10px;
  margin-top: 14px;
}
.mech-card {
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  border-top: 3px solid;
  border-radius: 8px;
  padding: 10px 12px;
}
.mech-card h4 { margin: 0 0 6px; font-size: 13px; }
.mech-card p { margin: 0; font-size: 12px; line-height: 1.6; color: #475569; }
.flow-note {
  margin-top: 12px;
  padding: 10px 12px;
  background: #eff6ff;
  border: 1px solid #bfdbfe;
  border-radius: 8px;
  font-size: 12px;
  line-height: 1.65;
  color: #1e3a8a;
}
.flow-note code { background: #dbeafe; padding: 1px 4px; border-radius: 3px; }
@media (max-width: 900px) {
  .mech-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
</style>