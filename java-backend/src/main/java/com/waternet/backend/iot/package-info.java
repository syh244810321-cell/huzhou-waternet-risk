/**
 * 第三阶段：物联网数据接入模块。
 *
 * <h2>职责</h2>
 * <ul>
 *   <li>MQTT 无线设备（压力计、噪声记录仪）订阅与 JSON 解析</li>
 *   <li>Modbus TCP 有线设备（电磁流量计）周期性寄存器读取</li>
 *   <li>异构数据标准化写入 {@code device_flow_press} / {@code device_noise_data}</li>
 *   <li>经 {@link com.waternet.backend.zeromq.service.RealtimeDashboardService} 推送 WebSocket 看板</li>
 * </ul>
 *
 * <h2>与跨语言模块边界</h2>
 * <ul>
 *   <li><strong>本模块</strong>：负责 IoT 原始采集层入库与前端实时展示</li>
 *   <li><strong>Python</strong>：读取时序表做 AI 漏损研判，推送 {@code AI_ALARM}</li>
 *   <li><strong>ZeroMQ 看板</strong>：Python AI 预警与本模块 IoT 读数共存于同一 WebSocket 快照</li>
 * </ul>
 *
 * <h2>联调</h2>
 * <ol>
 *   <li>启动 {@code IOT-Simulate/iot_sim_demo.py}（内置 MQTT Broker + Modbus TCP 模拟）</li>
 *   <li>启动 Java 后端（本模块自动连接 1883 / 5020）</li>
 *   <li>启动 Vue 前端，访问系统首页实时看板</li>
 * </ol>
 */
package com.waternet.backend.iot;
