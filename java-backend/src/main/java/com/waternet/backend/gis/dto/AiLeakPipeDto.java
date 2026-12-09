package com.waternet.backend.gis.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * AI 疑似漏损管段（管网一张图图层要素）。
 *
 * <p>来源是当前未结的抢修工单里持久化的 {@code candidate_pipes}，不是前端编造的：
 * 工单关闭后该要素自然从图层消失，因此地图上的红色管段与值班人员手上的工单一一对应。</p>
 *
 * <p>注意这是 DMA 级拓扑匹配给出的候选排序，得分只用于区分相对可能性，
 * 不等价于经过现场标定的漏损概率，也不是米级定位。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AiLeakPipeDto {

    /** 管段编号，与 {@code pipe_topology.pipe_no}、GisPipeSegmentDto.pipeId 对齐 */
    private String pipeNo;

    /** 关联工单 ID，点击可跳到工单详情 */
    private String orderId;

    private Integer zoneId;

    /** 该管段在本工单候选列表中的相对得分 0~1 */
    private Double score;

    /** 工单整体置信度 0~1 */
    private BigDecimal confidence;

    /** GRADUAL 渐进渗漏 / BURST 突发爆管 */
    private String eventType;

    private String eventTypeName;

    /** 漏损等级 1~3 */
    private Short leakLevel;

    /** 定位依据说明，例如「压力残差拓扑匹配」 */
    private String evidence;

    private String fromNode;

    private String toNode;

    /** 该候选排第几位，1 为最可能 */
    private Integer rank;

    private Double fromLng;
    private Double fromLat;
    private Double toLng;
    private Double toLat;

    /** 工单创建（即算法命中）时间 */
    private LocalDateTime detectedAt;
}
