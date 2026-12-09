package com.waternet.backend.order.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 抢修工单详情响应（联查设备与分区信息，便于前端/联调展示）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RepairOrderResponse {

    private UUID orderId;

    private String deviceId;

    /** 关联设备类型 1~4，设备不存在时为 null */
    private Short deviceType;

    private String deviceTypeName;

    /** 所属 DMA 分区 ID：优先取工单落库值（算法研判口径），旧工单回退到设备归属分区 */
    private Integer zoneId;

    private String zoneName;

    private Short leakLevel;

    private String leakLevelName;

    private String leakLocation;

    private Short orderStatus;

    private String orderStatusName;

    /** 指派处理人 ID，未指派时为 null */
    private Integer assignUserId;

    /** 指派处理人用户名 */
    private String assignUserName;

    private LocalDateTime createTime;

    private LocalDateTime finishTime;

    // ── AI 研判证据，建单时由 Python 告警落库，旧工单为 null ─────────────

    /** 算法事件类型：GRADUAL / BURST / UNKNOWN */
    private String eventType;

    private String eventTypeName;

    /** AI 研判置信度 0~1 */
    private BigDecimal confidence;

    /** 证据类型：LEVEL_SHIFT / TREND / PRESSURE / COMBINED 等 */
    private String evidenceType;

    private String modelVersion;

    /** 候选管段 Top-K，pipeId 与 pipe_topology.pipe_no 对齐 */
    private List<Map<String, Object>> candidatePipes;

    /** 关联管段业务主键，工单与风险台账、复发统计的关联依据 */
    private String pipeNo;

    /** pipe_no 来源：alarm_candidate / backfill_candidate / history_event / manual */
    private String pipeNoSource;

    // ── 闭环信息：完工时填写，旧工单为空 ─────────────────────────

    /** 工单类型：emergency 应急抢修 / planned 计划维修 */
    private String orderType;

    private String orderTypeName;

    /** 实际故障原因 */
    private String actualCause;

    /** 实际处置措施 */
    private String actionTaken;

    /** 抢修运维成本（元） */
    private BigDecimal repairCost;

    /** 停水时长（小时） */
    private BigDecimal downtimeHours;

    /** 处置结论 */
    private String outcome;

    // ── 建议快照（P1-9）：建单/派单时落库，含 kbVersion / ruleIds / actionItems / evidence ──

    /** 生成快照时的知识库版本（kb_rule.version 最大值） */
    private Integer adviceKbVersion;

    /** 建议快照生成时间 */
    private LocalDateTime adviceGeneratedAt;

    /** 决策建议快照；旧工单或未生成时为 null */
    private Map<String, Object> adviceSnapshot;
}
