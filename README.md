# 湖州水务｜大口径供水管网风险评估与巡检决策

本项目获得 **2026 年浙江省大学生人工智能竞赛一等奖**。

面向水务运维人员的竞赛原型，从管段台账和历史样例出发，形成有据可查的风险清单。工作人员可在地图上定位管段，查看单管上榜依据，审阅巡检草案，再通过工单记录现场核查与验收结果。

比赛演示以 2024 年 **7,288 条管段、43 列台账属性和 262 条构造样例事件**为背景。本文截图采自比赛演示环境，账号、批次标识和部分样例字段已遮盖。仓库附带 **24 条独立合成管段**，用于在本机查看规则分级、基本地图和历史问题排行。

## 界面预览

### 管网风险评估

按年度和发布批次查看风险分布。管段数量、地图分级、排序清单及导出范围共用筛选口径。

![风险总览与管网四档着色](docs/images/risk-overview.webp)

### 逐管依据与检查建议

解释抽屉分别展示规则计分与模型 A/B 特征贡献。检查建议把依据落实到建议时限、责任角色、行动顺序和留证要求。

<table>
<tr><th>逐管上榜依据</th><th>辅助决策建议</th></tr>
<tr>
<td><img src="docs/images/pipe-evidence.webp" width="380" alt="逐管上榜依据抽屉，展示规则项和两个模型的特征贡献"></td>
<td><img src="docs/images/inspection-advice.webp" width="630" alt="辅助决策弹窗，展示检查时限、行动建议与验收要求"></td>
</tr>
</table>

### 优先巡检计划

在当前范围内设置名额 K，系统按优先级生成草案，跳过在办派单。调度人员核对管段、责任与时限后采纳，工单记录当时的依据。

![五条优先巡检草案与人工审阅入口](docs/images/inspection-plan.webp)

## 功能与业务流程

| 功能 | 用法 |
| --- | --- |
| 数据与地图 | 以管段编号关联属性、几何和历史事件，按风险等级、管材、管龄或道路筛选，点选查看单管属性。 |
| 规则评分 | 基础属性 30 分、水力运行 25 分、运维管理 25 分、周边环境 20 分。使用 45、60、75 分三个阈值划分四档，各项得分可逐条核对。 |
| 模型排序 | CatBoost A/B 分别接收 13 项和 16 项静态输入，按批内百分位等权融合，服务于固定名额下的优先核查。 |
| 解释与建议 | 单列 A/B 的 SHAP 贡献、规则项与管段事实，结合已发布的知识规则给出检查重点、建议时限、责任角色和验收条件。 |
| 巡检与工单 | 设置名额、生成草案、审阅采纳、保存决策快照。工单用到场照、完工照、实际原因、措施和核验结论支持验收。 |
| 批次追溯 | 记录模型与规则版本、完整输入及其哈希。管段属性或规则更新后按新批次发布，已采纳工单保留历史依据。 |
| 知识问答 | 根据授权工具返回组织回答，同时给出来源、单位、年度或批次。对现场数据和工程处置需由业务人员核验。 |

## 技术架构

~~~mermaid
flowchart LR
    U[Vue 风险工作台] --> A[Spring Boot API]
    A --> D[(PostgreSQL + PostGIS)]
    A --> M[Python 模型服务]
    A --> Q[Python 知识问答服务]
    M --> F[CatBoost 模型与校准]
    A --> W[巡检草案与工单]
    W --> D
~~~

- **前端**使用 Vue 3、TypeScript、Vite、Element Plus、Pinia 与 Vue Router。地图和大屏使用 OpenLayers、AntV L7、Cesium 与 ECharts。
- **后端**使用 Java 17、Spring Boot、MyBatis-Plus、JWT 和基于角色的权限控制，负责规则、快照、派单与验收。
- **算法服务**使用 Python、CatBoost、pandas 与 scikit-learn。推理、SHAP、校准和外部年度评价保留独立入口。
- **数据层**使用 PostgreSQL 与 PostGIS。TimescaleDB 用于可选的时序场景，规则演示只需 PostgreSQL + PostGIS。MQTT、Modbus 相关代码用于模拟和接入准备。

## 模型与历史内部验证

规则分用于风险分级。模型排序分表达该批次内的巡检优先顺序。内部校准估计是在 2024 同源构造样例上的发生率估计。SHAP 分别解释 A、B 模型的对数几率输出，因果判断需要现场证据。

| 赛期验证 | 结果及限制 |
| --- | --- |
| 一次探索性五折验证 | 同名额对照命中 35 条，融合排序命中 48 条。逐折向上取整共报出 255 条，全量部署名额为 251 条。 |
| 其他内部验证 | 道路分组为 31 → 41，嵌套验证外层为 35 → 43。不同划分下的命中数存在波动。 |
| 道路分组 5×3 嵌套校准 | Brier 约 0.03136，固定发生率基线约 0.03325，原始 A 模型约 0.03117。当前校准低于固定基线，原始 A 模型的 Brier 略低于校准结果。 |

这些数字来自比赛阶段记录。仓库里的 24 条合成管段用于界面与流程演示。2025 年的展示按静态属性延续并折算管龄，现场外部验证还需要独立年度完整标签。地图几何属于脱敏或合成示意，现场定位需要坐标配准。真实 SCADA 接入和现场处置效果有待验收。

## 在本机运行

### 1. 初始化独立演示库

准备 **Java 17、Maven、Node.js 22.12+ 或 24 LTS、PostgreSQL 及 PostGIS**。在已安装 PostGIS 的本地实例上创建名为 `waternet_demo` 的空库，使用能安装本库扩展的本地账号运行以下命令。

~~~bash
createdb -h 127.0.0.1 -U postgres -E UTF8 waternet_demo
psql -h 127.0.0.1 -U postgres -d waternet_demo -f db/init_demo.psql
~~~

初始化脚本限定空的 `waternet_demo` 库，执行建表、迁移并插入 24 条合成管段和 4 条虚构历史事件。已有演示库可继续使用，无需重复初始化。

### 2. 启动 Java API

在项目根目录运行。以下示例从终端读取密码和随机密钥，请为本机设置自己的值。

~~~bash
export SPRING_PROFILES_ACTIVE=product
export SPRING_DATASOURCE_URL=jdbc:postgresql://127.0.0.1:5432/waternet_demo
export SPRING_DATASOURCE_USERNAME=postgres
read -rsp '本地数据库密码: ' SPRING_DATASOURCE_PASSWORD; echo
read -rsp '首次启动管理员密码: ' WATERNET_BOOTSTRAP_ADMIN_PASSWORD; echo
export SPRING_DATASOURCE_PASSWORD WATERNET_BOOTSTRAP_ADMIN_PASSWORD
export WATERNET_JWT_SECRET="$(python -c 'import secrets; print(secrets.token_hex(48))')"
export WATERNET_PRODUCT_MODEL_TOKEN="$(python -c 'import secrets; print(secrets.token_hex(32))')"
mvn -f java-backend/pom.xml spring-boot:run
~~~

管理员用户名为 `admin`，首次启动密码由 `WATERNET_BOOTSTRAP_ADMIN_PASSWORD` 提供，要求 8–32 位并含字母、数字及特殊字符。Bash 命令中的密钥生成需要 Python 3。PowerShell 可用 `$env:变量名 = ...` 设置相同的一组环境变量。API 默认监听 `127.0.0.1:18081`。

### 3. 启动 Vue 工作台

另开终端，在项目根目录运行。

~~~bash
cd vue-frontend
npm ci
WATER_BACKEND_URL=http://127.0.0.1:18081 npm run dev
~~~

PowerShell 用 `$env:WATER_BACKEND_URL = 'http://127.0.0.1:18081'` 设置代理目标，然后运行 `npm run dev`。打开 [本地风险工作台](http://127.0.0.1:5173/risk/overview)，可从「管网风险评估」和「漏损统计分析」查看合成样例。带模型的批次发布、逐管 SHAP 和完整巡检演示还需启动下一节的模型服务。完整三维资产需单独提供。

### 4. 可选模型与知识问答服务

用有授权的工作簿按现有字段格式准备属性与事件。训练和推理所用的数据形态可在 `tools/annual_pipe_features.py` 与 `tools/pipe_burst_forecast.py` 中核对。

~~~bash
python -m pip install -r requirements-product.lock.txt
python tools/pipe_burst_forecast_v2.py train --pipes data/授权管段属性.xlsx --events data/授权历史事件.xlsx --output models/annual-v2
~~~

校准脚本默认从 `data/DemoPipes属性数据.xlsx`、`data/历史爆管记录_2024.xlsx` 读取，请为经授权的输入使用对应文件名，再运行 `python tools/product_calibration.py`。原始数据、生产配置、赛期模型包与离线运行时由各自持有方管理。本地模型包须包含训练生成的模型和清单，校准记录可另行生成。

在模型进程中将 `WATER_PRODUCT_MODEL_TOKEN` 设为与 Java 的 `WATERNET_PRODUCT_MODEL_TOKEN` 相同，然后运行 `python tools/product_model_service.py`。默认端口为 `18090`。知识问答可运行 `python tools/run_product_agent.py`，按 `ai-python/waternet_ai/config.py` 配置数据库、本地及 Java 地址，并按需安装 `ai-python/requirements.txt`。核心规则和排序代码可在本地运行。外部问答和底图服务按需配置。

## 源码导览

~~~text
vue-frontend/   风险工作台、GIS、统计、知识中心与工单页面
java-backend/   风险评分、批次存证、权限、巡检与工单
ai-python/      知识问答、模拟研判和可选照片辅助检查
tools/          年度模型训练、冻结推理、校准与独立评价
db/             建表、增量迁移和独立合成数据初始化
IOT-Simulate/   设备数据模拟
docs/images/    已遮盖部分字段的比赛网页截图
~~~

前端回归检查可运行 `cd vue-frontend && npm ci && npm run build`。后端回归检查可运行 `mvn -f java-backend/pom.xml test`。

本仓库用于记录竞赛项目及技术实现。软件许可证尚未声明。接入实际场景前，需确认数据及相关素材的使用授权。

觉得我的项目不错，可以点点 **Star**。
