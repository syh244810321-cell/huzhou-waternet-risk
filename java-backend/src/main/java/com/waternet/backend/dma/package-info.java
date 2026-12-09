/**
 * DMA 分区基础查询模块。
 *
 * <h2>功能范围</h2>
 * <ol>
 *   <li>分区列表查询：供前端下拉选择使用</li>
 * </ol>
 *
 * <h2>开发边界</h2>
 * <p>本模块仅做数据查询，不涉及声波解析、硬件采集与 AI 研判。</p>
 *
 * <h2>包结构</h2>
 * <pre>
 * dma/
 * ├── controller/   REST 接口层
 * ├── service/      业务逻辑层
 * ├── enums/        模块枚举类型
 * └── dto/
 *     └── response/ 响应 DTO
 * </pre>
 */
package com.waternet.backend.dma;