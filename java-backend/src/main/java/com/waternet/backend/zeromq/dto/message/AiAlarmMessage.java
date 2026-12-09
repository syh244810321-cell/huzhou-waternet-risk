package com.waternet.backend.zeromq.dto.message;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * Python {@code AI_ALARM} 主题消息体（改进版跨语言约定 v1.0）。
 *
 * <p>字段与 {@code repair_order} 工单表及 DMA 分区模型对齐，补充置信度与证据类型，
 * 便于前端展示与工单自动生成。</p>
 *
 * <pre>{@code
 * {
 *   "version": "1.0",
 *   "msgId": "660e8400-e29b-41d4-a716-446655440001",
 *   "source": "PYTHON",
 *   "zoneId": 1,
 *   "deviceId": "设备UUID",
 *   "leakLevel": 2,
 *   "leakLocation": "DMA-01 东侧主干道",
 *   "alarmTime": "2026-06-10 09:30:00",
 *   "alarmDesc": "夜间流量超标，疑似暗漏",
 *   "confidence": 0.87,
 *   "evidenceType": "NIGHT_FLOW",
 *   "suggestAction": "建议现场复核并缩小测漏范围"
 * }
 * }</pre>
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class AiAlarmMessage {

    /** 协议版本，当前固定 1.0 */
    private String version;

    /** 消息唯一 ID，用于去重 */
    private String msgId;

    /** 消息来源，Python 固定为 PYTHON */
    private String source;

    /** DMA 分区 ID */
    private Integer zoneId;

    /** 关联设备 ID，对应 pipe_device.device_id */
    private String deviceId;

    /** 漏损等级 1~3，对应 repair_order.leak_level */
    private Short leakLevel;

    /** 漏损位置描述，对应 repair_order.leak_location */
    private String leakLocation;

    /** 预警发生时间 */
    @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
    private LocalDateTime alarmTime;

    /** 预警描述 */
    private String alarmDesc;

    /** AI 研判置信度 0.00~1.00 */
    private BigDecimal confidence;

    /** 证据类型：NIGHT_FLOW / NOISE / COMBINED */
    private String evidenceType;

    /** 建议处置措施（可选，供前端展示） */
    private String suggestAction;

    /** 算法事件类型：GRADUAL / BURST / UNKNOWN */
    private String eventType;

    /** 算法输出的候选管段 Top-K（当前为 DMA 级候选，不等价于米级定位） */
    private List<Map<String, Object>> candidatePipes;

    /** 算法版本，用于演示与复盘时追溯 */
    private String modelVersion;
}
