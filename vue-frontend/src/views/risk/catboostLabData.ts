/**
 * CatBoost 年度预测实验台：静态实验配置与已冻结结果。
 *
 * 数据全部来自 2024 年同源构造标签的内部验证，不是 2025 年真实命中率。
 * 数值出处：docs/annual-forecast-v2.md、项目总结文档/CatBoost年度预测详解.md。
 */

export interface TrainStage {
  name: string
  detail: string
  duration: number
}

export interface ScenarioRow {
  name: string
  seed: string
  baseline: number
  catA: number | null
  catB: number | null
  blend: number
  note: string
}

export interface ScriptRow {
  role: '训练' | '测试' | '预测' | '评估' | '数据/特征'
  path: string
  desc: string
}

export const MODEL = {
  version: 'a05-2024-catboost-rank-blend-v2',
  catboostVersion: '1.2.10',
  trainedYear: 2024,
  pipes: 7288,
  events: 262,
  burstPipes: 251,
  prevalence: 0.03444,
  fractionLabel: '3.444%',
  fixedQuota: 251,
  foldRows: 1458,
  foldQuota: 51,
  baseWeight: 1.0,
  staticWeight: 5.295,
  hyper: [
    ['iterations', '180', '最多 180 棵浅树'],
    ['depth', '4', '每棵树最多 16 个叶子'],
    ['learning_rate', '0.04', '每棵树只走一小步'],
    ['l2_leaf_reg', '10', '叶子分数 L2 正则'],
    ['loss_function', 'Logloss', '二分类交叉熵'],
    ['boosting_type', 'Ordered', '有序提升，减少小样本标签泄露'],
    ['class_weights', '[1.0, w]', 'A: w=1.0；B: w≈5.295'],
    ['random_seed', '20260927', '固定种子，结果可复现'],
  ],
}

export const FEATURES_A = [
  'GJ 管径', 'PIPEAGE 管龄', 'BURDEP 埋深', 'GWLEV 地下水位',
  'CZ 管材', 'INSTYPE 敷设方式', 'JOINTT 接口', 'GEO 地质',
  'RDTYPE 道路类型', 'TRAF 交通负荷', 'BLDENS 建筑密度',
  'FAC 周边设施', 'LMX 路面类型',
]

export const FEATURES_B_EXTRA = ['QDMS 起点埋深', 'ZDMS 终点埋深', 'ISSUB 是否支管']

export const FORBIDDEN = [
  ['ACCID', '2024 事件清单由它派生，等于答案'],
  ['RISK', '原风险分含历史事故成分'],
  ['REPCNT / REPCO2', '维修次数，可能是事后记录'],
  ['LSTINSP / RENYR', '巡检、改造年份，可能是事后信息'],
  ['PRESS / FLOW / VELOC', '压力流量快照，采集时点无法证明在预测之前'],
  ['BURST* / RISKLEVEL', 'shapefile 中的爆管结果字段'],
  ['ID / BH', '管道身份，不是风险成因'],
]

export const TRAIN_STAGES: TrainStage[] = [
  { name: '读取 2024 管段属性', detail: 'data/DemoPipes属性数据.xlsx · 7288 条管段 · 43 列', duration: 700 },
  { name: '统计 2024 爆管事件', detail: 'data/历史爆管记录_2024.xlsx · 262 条事件 → 251 条独立管段', duration: 600 },
  { name: '生成二分类标签 y', detail: '该管段 2024 年是否至少爆管一次（0/1），阳性率 3.444%', duration: 500 },
  { name: '防泄漏溯源校验', detail: '逐管事故次数必须与 ACCID 完全一致，否则拒绝训练', duration: 600 },
  { name: '训练模型 A', detail: '13 个静态属性 · class_weights=[1.0, 1.0]', duration: 1100 },
  { name: '训练模型 B', detail: '16 个属性 · class_weights=[1.0, 5.295] · Ordered 提升', duration: 1500 },
  { name: '冻结模型与清单', detail: 'joblib + SHA-256 清单，声明 2025LabelsUsed=false', duration: 700 },
]

export const SCENARIOS: ScenarioRow[] = [
  { name: '5 折分层交叉验证', seed: '20260928（探索）', baseline: 35, catA: 40, catB: 44, blend: 48, note: '融合权重在看到逐折结果后确定，偏乐观' },
  { name: '5 折重复', seed: '101（固定权重）', baseline: 31, catA: 42, catB: 43, blend: 44, note: '固定权重后的重复划分' },
  { name: '5 折重复', seed: '20260929（固定权重）', baseline: 36, catA: 38, catB: 41, blend: 43, note: '固定权重后的重复划分' },
  { name: '按道路分组 5 折', seed: '164 个道路组', baseline: 31, catA: 40, catB: 38, blend: 41, note: '同一道路只出现在训练或验证一侧' },
]

export const NESTED = { baseline: 35, catA: 40, catB: 44, selected: 43 }

export const OUTPUT_FILES = [
  'local-runtime/burst-forecast-v2/burst-model-2024-v2.joblib',
  'local-runtime/burst-forecast-v2/model-manifest.json',
  'local-runtime/burst-forecast-v2/2025-predictions.csv',
  'local-runtime/burst-forecast-v2/2025-predictions-predicted-burst-pipes.csv',
  'local-runtime/annual-accuracy-experiment/*.json / *-oof.csv',
]

export const SCRIPTS: ScriptRow[] = [
  { role: '训练', path: 'tools/pipe_burst_forecast_v2.py', desc: '双 CatBoost 训练、冻结、预测、carry-forward、评估（入口 train）' },
  { role: '训练', path: 'tools/pipe_burst_forecast.py', desc: 'v1 逻辑回归基线；提供特征白名单、canonical_pipes、event_counts、评估函数' },
  { role: '测试', path: 'scripts/ml/benchmark_annual_catboost.py', desc: '5 折主比较与 base/static/geometry 特征消融，输出 outer5-report.json' },
  { role: '测试', path: 'scripts/ml/nested_annual_validation.py', desc: '外层 5 折 + 内层 3 折，模拟“先选模型再评估”' },
  { role: '测试', path: 'scripts/ml/repeat_annual_catboost.py', desc: '固定候选换种子重复 5 折（101、20260929）' },
  { role: '测试', path: 'scripts/ml/grouped_annual_validation.py', desc: '按道路分组的压力测试，检查空间记忆' },
  { role: '测试', path: 'scripts/ml/summarize_annual_blend.py', desc: '从折外分数重算等权排名融合与命中明细' },
  { role: '测试', path: 'scripts/ml/benchmark_annual_tabpfn.py', desc: 'TabPFN v2 独立对照（CPU、1000 条训练规模）' },
  { role: '预测', path: 'scripts/forecast/predict-2025-v2.bat', desc: '包装命令：predict --pipes ... --year 2025' },
  { role: '评估', path: 'scripts/forecast/evaluate-2025-v2.bat', desc: '包装命令：evaluate --events ...，输出命中/误报/漏报' },
  { role: '数据/特征', path: 'tools/annual_pipe_features.py', desc: '几何与连接特征（实验用，未进入最终模型）' },
]

export const CHECKLIST = [
  'docs/annual-forecast-v2.md · v2 交接、结果与时间边界',
  'docs/annual-forecast-field-audit-20260927.md · 字段可用性审计',
  '项目总结文档/CatBoost年度预测详解.md · 原理、代码逐段与答辩口径',
]