/**
 * 抢修工单模块：AI 预警自动创建 + 查询与处置。
 *
 * <p>工单由 ZeroMQ {@code AI_ALARM} 消息自动创建；
 * 本模块提供分页查询、指派处理人、状态流转及 {@code data:order:own} 数据权限过滤。</p>
 *
 * <pre>
 * order/
 * ├── controller/RepairOrderController.java
 * ├── service/RepairOrderQueryService.java
 * ├── service/RepairOrderManageService.java
 * ├── config/OrderPermissionSeeder.java
 * ├── enums/OrderStatus.java
 * └── dto/request|response/
 * </pre>
 */
package com.waternet.backend.order;
