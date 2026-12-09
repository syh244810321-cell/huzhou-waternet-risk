package com.waternet.backend.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import com.waternet.backend.common.mybatis.JsonbTypeHandler;
import com.waternet.backend.common.mybatis.UuidTypeHandler;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

@Data
@TableName(value = "repair_order", autoResultMap = true)
public class RepairOrder {

    @TableId("order_id")
    @TableField(typeHandler = UuidTypeHandler.class)
    private UUID orderId;

    private String deviceId;

    private Short leakLevel;

    private String leakLocation;

    private Short orderStatus;

    private Integer assignUserId;

    private LocalDateTime createTime;

    private LocalDateTime finishTime;

    /** DMA 分区 ID。告警按分区抑制重复，GIS 按分区取未结工单图层 */
    private Integer zoneId;

    /** 算法事件类型：GRADUAL / BURST / UNKNOWN */
    private String eventType;

    /** AI 研判置信度 0~1 */
    private BigDecimal confidence;

    /** 证据类型：LEVEL_SHIFT / TREND / PRESSURE / COMBINED 等 */
    private String evidenceType;

    /** 算法版本 */
    private String modelVersion;

    /** AI 候选管段 Top-K 的 JSON 文本。jsonb 列必须走专用 TypeHandler */
    @TableField(value = "candidate_pipes", typeHandler = JsonbTypeHandler.class)
    private String candidatePipes;

    /** 关联管段业务主键（与 risk_pipe.pipe_no 对齐），统计与复发判定按此列 */
    private String pipeNo;

    /** pipe_no 来源：alarm_candidate / backfill_candidate / history_event / manual */
    private String pipeNoSource;

    /** 工单类型：emergency 应急抢修 / planned 计划维修 */
    private String orderType;

    /** 完工时填写的实际故障原因 */
    private String actualCause;

    /** 完工时填写的实际处置措施 */
    private String actionTaken;

    /** 抢修运维成本（元），未知为空 */
    private BigDecimal repairCost;

    /** 停水时长（小时），未知为空 */
    private BigDecimal downtimeHours;

    /** 处置结论：已修复 / 临时处置 / 观察中 等 */
    private String outcome;

    /** 建单/派单时生成的决策建议快照（JSONB，含 kb_version / rule_ids / actions / evidence） */
    @TableField(value = "advice_snapshot", typeHandler = JsonbTypeHandler.class)
    private String adviceSnapshot;

    /** 生成快照时的知识库版本 */
    private Integer adviceKbVersion;

    /** 建议快照生成时间 */
    private LocalDateTime adviceGeneratedAt;

    @TableLogic
    private Boolean isDelete;
}
