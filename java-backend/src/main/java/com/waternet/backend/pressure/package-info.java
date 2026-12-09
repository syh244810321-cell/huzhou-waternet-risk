/**
 * 管网压力调度参数配置模块（第一阶段4）。
 *
 * <h2>功能范围</h2>
 * <ol>
 *   <li>全局压力参数查询与修改（上限、下限、波动容忍值）</li>
 *   <li>DMA 分区独立压力参数查询、修改与启用/禁用状态管理</li>
 *   <li>双 YAML 文件持久化：{@code default-config.yml}（只读默认）+ {@code config.yml}（用户配置）</li>
 *   <li>一键重置：全局或指定分区恢复出厂默认参数</li>
 * </ol>
 *
 * <h2>开发边界</h2>
 * <p>本模块仅负责参数配置与持久化，不实现硬件指令下发、实时调压、告警与审批流程；
 * 压力运算与设备调压由 IoT 模块实现。</p>
 *
 * <h2>包结构</h2>
 * <pre>
 * pressure/
 * ├── controller/   REST 接口层
 * ├── service/      业务逻辑与内存缓存
 * ├── config/       文件路径配置
 * ├── model/        YAML 绑定数据模型
 * ├── util/         SnakeYAML 读写工具
 * └── dto/
 *     ├── request/  请求 DTO
 *     └── response/ 响应 DTO
 * </pre>
 */
package com.waternet.backend.pressure;
